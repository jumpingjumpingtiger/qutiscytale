package expo.modules.chatthread

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Process-owned file preparation lane, independent of Expo and media decode workers. */
internal object NativeAttachmentTasks {
  private val executor = ThreadPoolExecutor(2, 2, 30L, TimeUnit.SECONDS, ArrayBlockingQueue<Runnable>(64),
    { task -> Thread(task, "NativeAttachmentCopy") }).apply { allowCoreThreadTimeOut(true) }
  private val active = mutableSetOf<String>()

  fun enqueue(context: Context, source: String, destination: String, id: String,
    progress: (Map<String, Any>) -> Unit, complete: (Result<Map<String, Any>>) -> Unit) {
    val target = runCatching {
      val uri = Uri.parse(destination)
      require(uri.scheme == "file") { "Invalid chat-file destination" }
      File(uri.path ?: error("Invalid destination URI")).canonicalFile.also {
        require(it.path.startsWith(context.filesDir.canonicalPath + File.separator)) { "Invalid chat-file destination" }
      }
    }.getOrElse { complete(Result.failure(it)); return }
    val taskKey = target.path
    synchronized(active) {
      if (!active.add(taskKey)) { complete(Result.failure(IllegalStateException("Chat file preparation is already running"))); return }
    }
    try {
      executor.execute {
        val result = runCatching { prepare(context, source, target, id, progress) }
        synchronized(active) { active.remove(taskKey) }
        complete(result)
      }
    } catch (error: Exception) {
      synchronized(active) { active.remove(taskKey) }
      complete(Result.failure(error))
    }
  }

  private fun prepare(context: Context, source: String, target: File, id: String,
    progress: (Map<String, Any>) -> Unit): Map<String, Any> {
    val uri = Uri.parse(source)
    require(uri.scheme == "content" || uri.scheme == "file") { "Unsupported selected media URI" }
    check(target.parentFile?.let { it.isDirectory || it.mkdirs() } == true) { "Could not create chat file directory" }
    val total = runCatching {
      context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length }?.takeIf { it > 0 }
        ?: context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
          if (it.moveToFirst()) it.getLong(0).coerceAtLeast(0) else 0L
        } ?: 0L
    }.getOrDefault(0L)
    progress(mapOf("fileId" to id, "bytes" to 0L, "total" to total))
    var reportedAt = 0L
    val input = context.contentResolver.openInputStream(uri) ?: error("Could not open selected media")
    val result = NativeAttachmentCopyIO.copy(input, target) { copied ->
      val now = android.os.SystemClock.uptimeMillis()
      if (now - reportedAt >= 200) { reportedAt = now; progress(mapOf("fileId" to id, "bytes" to copied, "total" to if (total > 0) total else copied + 1)) }
    }
    progress(mapOf("fileId" to id, "bytes" to result.bytes, "total" to result.bytes))
    return mapOf("localUri" to Uri.fromFile(target).toString(), "fileSize" to result.bytes, "fileHash" to result.hash)
  }
}
