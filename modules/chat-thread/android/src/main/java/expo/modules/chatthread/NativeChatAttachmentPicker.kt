package expo.modules.chatthread

import android.app.Activity
import android.content.Context
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import expo.modules.kotlin.activityresult.AppContextActivityResultContract
import expo.modules.kotlin.activityresult.AppContextActivityResultLauncher
import expo.modules.kotlin.functions.Coroutine
import expo.modules.kotlin.modules.ModuleDefinitionBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.Serializable
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal data class ChatAttachmentPickerInput(val action: String, val outputUri: String? = null) : Serializable

/** Android's system photo/document pickers; selected content stays in provider URI form. */
internal class ChatAttachmentPickerContract : AppContextActivityResultContract<ChatAttachmentPickerInput, List<Uri>> {
  override fun createIntent(context: Context, input: ChatAttachmentPickerInput): Intent {
    return when (input.action) {
      "gallery", "video_gallery" -> {
        val mediaType = if (input.action == "video_gallery") PickVisualMedia.VideoOnly else PickVisualMedia.ImageOnly
        val request = PickVisualMediaRequest.Builder().setMediaType(mediaType).build()
        // The legacy Expo picker allowed selecting the full system-supported
        // batch. AndroidX defaults this contract to only five items, which
        // silently regresses large multi-select sends after the native move.
        PickMultipleVisualMedia(150).createIntent(context, request)
      }
      "audio", "file" -> Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = if (input.action == "audio") "audio/*" else "*/*"
      }
      "camera" -> {
        val uri = Uri.parse(requireNotNull(input.outputUri))
        Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
          putExtra(MediaStore.EXTRA_OUTPUT, uri)
          addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
          clipData = ClipData.newRawUri("chat-camera-output", uri)
        }
      }
      else -> throw IllegalArgumentException("Unsupported attachment picker action")
    }
  }

  override fun parseResult(input: ChatAttachmentPickerInput, resultCode: Int, intent: Intent?): List<Uri> {
    if (resultCode != Activity.RESULT_OK) return emptyList()
    if (input.action == "camera") return listOfNotNull(input.outputUri?.let(Uri::parse))
    if (intent == null) return emptyList()
    val selected = buildList {
      intent.data?.let(::add)
      intent.clipData?.let { clip ->
        for (index in 0 until clip.itemCount) clip.getItemAt(index).uri?.let(::add)
      }
    }.distinct()
    // The module copies selected content into app storage immediately after
    // this activity result, while Android's URI grant is still active.
    return selected
  }
}

internal fun ModuleDefinitionBuilder.registerNativeChatAttachmentPickerFunctions(
  contextForCall: () -> Context,
  emit: (String, Map<String, Any?>) -> Unit = { _, _ -> },
) {
  lateinit var picker: AppContextActivityResultLauncher<ChatAttachmentPickerInput, List<Uri>>
  val pickerMutex = Mutex()
  RegisterActivityContracts {
    picker = registerForActivityResult(ChatAttachmentPickerContract())
  }

  AsyncFunction("pickChatAttachments") Coroutine { action: String ->
    require(action in setOf("gallery", "video_gallery", "audio", "file", "camera"))
    val context = contextForCall()
    val cameraFile = if (action == "camera") {
      val directory = File(context.cacheDir, "chat-camera")
      directory.mkdirs()
      directory.listFiles()?.filter { it.isFile && it.lastModified() < System.currentTimeMillis() - 86_400_000L }?.forEach { it.delete() }
      File.createTempFile("chat-photo-", ".jpg", directory)
    } else null
    val outputUri = cameraFile?.let { FileProvider.getUriForFile(context, "${context.packageName}.lantransport.share", it) }
    val uris = pickerMutex.withLock {
      val pickedUris = picker.launch(ChatAttachmentPickerInput(action, outputUri?.toString()))
      // Camera apps may return RESULT_OK without writing the requested output.
      // Do not turn an empty/cancelled capture into a zero-byte chat attachment.
      if (action == "camera" && (cameraFile?.isFile != true || cameraFile.length() <= 0L)) {
        emptyList()
      } else {
        pickedUris
      }
    }
    withContext(Dispatchers.IO) {
      val result = JSONArray()
      for (uri in uris) {
        val item = JSONObject().put("uri", uri.toString())
        val mime = if (action == "camera") "image/jpeg" else context.contentResolver.getType(uri)
        if (mime != null) item.put("mimeType", mime)
        var name: String? = null
        var size: Long? = null
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
          if (cursor.moveToFirst()) {
            val nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (nameColumn >= 0 && !cursor.isNull(nameColumn)) name = cursor.getString(nameColumn)
            if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) size = cursor.getLong(sizeColumn)
          }
        }
        item.put("name", name?.takeIf { it.isNotBlank() } ?: cameraFile?.name ?: uri.lastPathSegment ?: "attachment")
        val actualSize = size ?: cameraFile?.length()
        if (actualSize != null && actualSize >= 0L) item.put("size", actualSize)
        result.put(item)
      }
      result.toString()
    }
  }

  AsyncFunction("pickAndAnnounceMeFileNative") Coroutine { ownerIdentityId: String ->
    val context = contextForCall()
    val uris = pickerMutex.withLock { picker.launch(ChatAttachmentPickerInput("file")) }
    val uri = uris.firstOrNull() ?: return@Coroutine JSONObject().put("canceled", true).toString()
    val metadata = withContext(Dispatchers.IO) {
      val item = JSONObject()
      val mime = context.contentResolver.getType(uri)
      if (mime != null) item.put("mimeType", mime)
      context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) {
          val nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
          val sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE)
          if (nameColumn >= 0 && !cursor.isNull(nameColumn)) item.put("name", cursor.getString(nameColumn))
          if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) item.put("size", cursor.getLong(sizeColumn))
        }
      }
      if (!item.has("name") || item.optString("name").isBlank()) {
        item.put("name", uri.lastPathSegment ?: "file.bin")
      }
      item
    }
    val request = JSONObject()
      .put("ownerIdentityId", ownerIdentityId)
      .put("sourceUri", uri.toString())
      .put("fileName", metadata.optString("name"))
      .put("expectedSize", metadata.optLong("size", -1L))
    kotlinx.coroutines.suspendCancellableCoroutine<String> { continuation ->
      NativeChatMutations.announcePickedFile(context, request.toString()) { result, error ->
        if (continuation.isActive) {
          if (error != null) continuation.resumeWithException(error)
          else continuation.resume(result ?: JSONObject().put("canceled", false).toString())
        }
      }
    }
  }

  AsyncFunction("pickAndSendChatAttachments") Coroutine { action: String, conversationId: String, replyToJson: String? ->
    require(action in setOf("gallery", "video_gallery", "audio", "file", "camera"))
    val context = contextForCall()
    val cameraFile = if (action == "camera") {
      val directory = File(context.cacheDir, "chat-camera")
      directory.mkdirs()
      directory.listFiles()?.filter { it.isFile && it.lastModified() < System.currentTimeMillis() - 86_400_000L }?.forEach { it.delete() }
      File.createTempFile("chat-photo-", ".jpg", directory)
    } else null
    val outputUri = cameraFile?.let { FileProvider.getUriForFile(context, "${context.packageName}.lantransport.share", it) }
    val uris = pickerMutex.withLock {
      val selected = picker.launch(ChatAttachmentPickerInput(action, outputUri?.toString()))
      if (action == "camera" && (cameraFile?.isFile != true || cameraFile.length() <= 0L)) emptyList() else selected
    }
    val requests = withContext(Dispatchers.IO) {
      uris.map { uri ->
        val mime = if (action == "camera") "image/jpeg" else context.contentResolver.getType(uri)
        var name: String? = null
        var size: Long? = null
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
          if (cursor.moveToFirst()) {
            val nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (nameColumn >= 0 && !cursor.isNull(nameColumn)) name = cursor.getString(nameColumn)
            if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) size = cursor.getLong(sizeColumn)
          }
        }
        JSONObject()
          .put("conversationId", conversationId)
          .put("sourceUri", uri.toString())
          .put("fileName", name?.takeIf { it.isNotBlank() } ?: cameraFile?.name ?: uri.lastPathSegment ?: "attachment")
          .put("mime", mime?.takeIf { it.isNotBlank() } ?: "application/octet-stream")
          .put("fileSize", size ?: cameraFile?.length() ?: 0L)
          .put("replyTo", replyToJson?.takeIf { it.isNotBlank() }?.let(::JSONObject) ?: JSONObject.NULL)
      }
    }
    var createdDrafts = 0
    for (request in requests) {
      suspendCancellableCoroutine<Unit> { continuation ->
        val draftCreated = AtomicBoolean(false)
        NativeChatAttachmentSender.start(context.applicationContext, request.toString(), emit = { name, payload ->
          runCatching { emit(name, payload) }
        }, onDraftCreated = {
          draftCreated.set(true)
          if (continuation.isActive) continuation.resume(Unit)
        }) { _, error ->
          // Once the preview draft exists, copy/hash/send continues in the
          // bounded native workers and its durable row carries any failure.
          // Only draft-creation failure should keep the picker operation open.
          if (error != null && !draftCreated.get() && continuation.isActive) {
            continuation.resumeWithException(error)
          }
        }
      }
      createdDrafts++
    }
    createdDrafts
  }
}

