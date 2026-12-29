package expo.modules.lantransport

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.content.ContentValues
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import android.os.Handler
import android.os.Looper

/** Android system open/share actions for app-owned chat files. */
object LanFileIntents {
  private val worker = ThreadPoolExecutor(
    1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(8),
    { task -> Thread(task, "LanFileActions") }, ThreadPoolExecutor.AbortPolicy(),
  )
  private val main = Handler(Looper.getMainLooper())

  private fun submit(onError: (Throwable) -> Unit, action: () -> Unit) {
    try {
      worker.execute {
        try { action() } catch (error: Throwable) { main.post { onError(error) } }
      }
    } catch (error: Throwable) {
      main.post { onError(error) }
    }
  }

  fun open(context: Context, rawUri: String, mimeType: String?, displayName: String) {
    val uri = grantableUri(context, rawUri, displayName)
    val type = mimeType?.trim()?.takeIf { it.isNotEmpty() } ?: mimeFromName(displayName).takeUnless { it == "application/octet-stream" } ?: "*/*"
    val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK
    val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, type).apply {
      addFlags(flags)
      clipData = ClipData.newUri(context.contentResolver, displayName, uri)
    }
    context.startActivity(Intent.createChooser(view, "Open ${displayName.ifBlank { "file" }}").apply {
      addFlags(flags)
      clipData = view.clipData
    })
  }

  fun share(context: Context, rawUri: String, mimeType: String?, displayName: String,
    onOpened: () -> Unit = {}, onError: (Throwable) -> Unit = {}) {
    submit(onError) { shareNow(context.applicationContext, rawUri, mimeType, displayName, onOpened, onError) }
  }

  fun save(context: Context, rawUri: String, mimeType: String?, displayName: String,
    onSaved: (Uri) -> Unit, onError: (Throwable) -> Unit = {}) {
    submit(onError) {
        require(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) { "Saving to public storage requires Android 10 or newer" }
        val safeName = displayName.trim().ifBlank { "saved-file" }
          .replace(Regex("[^\\w.\\- ()\\[\\]]+"), "_").take(120).ifBlank { "saved-file" }
        val mime = mimeType?.trim()?.takeIf { it.isNotEmpty() } ?: mimeFromName(safeName)
        val resolver = context.contentResolver
        val image = mime.startsWith("image/")
        val video = mime.startsWith("video/")
        val audio = mime.startsWith("audio/")
        val collection = when {
          image -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
          video -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
          audio -> MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
          else -> MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        val values = ContentValues().apply {
          put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
          put(MediaStore.MediaColumns.MIME_TYPE, mime)
          put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val target = resolver.insert(collection, values) ?: error("Could not create saved file")
        try {
          val output = resolver.openOutputStream(target) ?: error("Could not open saved file")
          val input = inputStream(context, rawUri) ?: error("Source file is not readable")
          output.use { out -> input.use { source -> source.copyTo(out) } }
          values.clear()
          values.put(MediaStore.MediaColumns.IS_PENDING, 0)
          resolver.update(target, values, null, null)
        } catch (error: Throwable) {
          resolver.delete(target, null, null)
          throw error
        }
        main.post { onSaved(target) }
    }
  }

  private fun shareNow(context: Context, rawUri: String, mimeType: String?, displayName: String,
    onOpened: () -> Unit, onError: (Throwable) -> Unit) {
    val safeName = displayName.trim().ifBlank { "shared-file" }
      .replace(Regex("[^\\w.\\- ()\\[\\]]+"), "_").take(120).ifBlank { "shared-file" }
    val sourceUri = Uri.parse(rawUri)
    val shareDir = File(context.cacheDir, "share").apply { mkdirs() }
    val staged = File(shareDir, "chat-${System.currentTimeMillis()}-$safeName")
    val input = inputStream(context, rawUri)
    input.use { stream ->
      requireNotNull(stream) { "File is not readable" }
      staged.outputStream().use { output -> stream.copyTo(output) }
    }
    check(staged.isFile && staged.length() > 0L) { "Share staging copy failed" }
    val uri = providerUri(context, staged)
    val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK
    val clip = ClipData.newUri(context.contentResolver, safeName, uri)
    val resolvedMime = mimeType?.trim()?.takeIf { it.isNotEmpty() } ?: mimeFromName(safeName)
    val send = Intent(Intent.ACTION_SEND).apply {
      type = resolvedMime
      putExtra(Intent.EXTRA_STREAM, uri)
      putExtra(Intent.EXTRA_SUBJECT, safeName)
      putExtra(Intent.EXTRA_TITLE, safeName)
      addFlags(flags)
      clipData = clip
    }
    main.post {
      try {
        context.startActivity(Intent.createChooser(send, "Share").apply {
          addFlags(flags)
          clipData = clip
        })
          onOpened()
      } catch (error: Throwable) {
        onError(error)
      }
    }
  }

  private fun grantableUri(context: Context, rawUri: String, displayName: String): Uri {
    val uri = Uri.parse(rawUri)
    if (uri.scheme == "content") return uri
    val path = when (uri.scheme) {
      "file" -> uri.path
      null, "" -> rawUri
      else -> error("Unsupported file URI")
    } ?: error("Invalid file URI")
    val file = File(path)
    require(file.isFile && file.canRead()) { "File is not readable" }
    return providerUri(context, file)
  }

  private fun providerUri(context: Context, file: File): Uri = FileProvider.getUriForFile(
    context,
    "${context.packageName}.lantransport.share",
    file,
  )

  private fun FileInputStreamForUri(rawUri: String) =
    File(Uri.parse(rawUri).path ?: rawUri.removePrefix("file://")).inputStream()

  private fun inputStream(context: Context, rawUri: String) =
    if (Uri.parse(rawUri).scheme == "content") context.contentResolver.openInputStream(Uri.parse(rawUri))
    else FileInputStreamForUri(rawUri)

  private fun mimeFromName(name: String): String =
    android.webkit.MimeTypeMap.getSingleton()
      .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
      ?: "application/octet-stream"
}
