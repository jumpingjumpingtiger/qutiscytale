package expo.modules.chatthread

import android.content.Context
import android.net.Uri
import java.io.File
import expo.modules.lantransport.NativeLanTransportDispatch
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque

/** Process-scoped Android dispatcher for durable incoming file-transfer rows. */
internal object NativeChatFilePullQueue {
  private const val MAX_ACTIVE = 3
  private const val MAX_QUEUED = 512
  private val queue = ArrayDeque<String>()
  private val queuedIds = mutableSetOf<String>()
  private val activeIds = mutableSetOf<String>()
  private var ownerIdentityId: String? = null

  /** Drop work queued by the previous local identity before it can be drained by a new session. */
  @Synchronized fun setOwner(identityIdRaw: String): String {
    val nextOwner = identityIdRaw.trim().ifBlank { null }
    if (ownerIdentityId != nextOwner) {
      queue.clear()
      queuedIds.clear()
      ownerIdentityId = nextOwner
    }
    return "{}"
  }

  @Synchronized fun enqueue(raw: String): String {
    enqueueValidated(JSONObject(raw))
    return drainReady()
  }

  /** Android hot path: native queue, QUIC receive, file verification and receipt commit. */
  fun enqueueAndRun(context: Context, raw: String): String = runReady(context.applicationContext, enqueue(raw))
  fun enqueueBatchAndRun(context: Context, raw: String): String = runReady(context.applicationContext, enqueueBatch(raw))

  private fun runReady(context: Context, raw: String): String {
    if (!NativeLanTransportDispatch.hasChatFilePuller()) return raw
    val ready = JSONArray(raw)
    for (index in 0 until ready.length()) runJob(context, ready.getJSONObject(index))
    return "[]"
  }

  private fun runJob(context: Context, job: JSONObject) {
    val desc = job.optJSONObject("desc") ?: run { finishAndContinue(context, job.optString("fileId")); return }
    val fileId = job.optString("fileId").trim()
    val messageId = job.optString("messageId").trim()
    val selfId = job.optString("selfIdentityId").trim()
    val peerId = job.optString("peerIdentityId").trim()
    val expectedSize = desc.optLong("fileSize", -1L)
    if (!fileId.matches(Regex("[0-9a-fA-F]{32}")) || messageId.isBlank() || selfId.isBlank() || peerId.isBlank() || expectedSize < 0L) {
      finishAndContinue(context, fileId); return
    }
    val safeName = desc.optString("fileName").replace(Regex("[^\\w.\\-]+"), "_").take(80).ifBlank { "file.bin" }
    val directory = File(context.filesDir, "LanLocalChat/chat-files")
    if (!directory.exists() && !directory.mkdirs()) {
      failAndContinue(context, fileId, messageId, 0L); return
    }
    val destination = File(directory, "$fileId-$safeName")
    if (destination.exists() && destination.length() > expectedSize) destination.delete()
    val offset = destination.length().coerceAtMost(expectedSize)
    val uri = Uri.fromFile(destination).toString()
    val prepare = JSONObject().put("fileId", fileId).put("messageId", messageId)
      .put("selfIdentityId", selfId).put("peerIdentityId", peerId)
      .put("localUri", uri).put("fileSize", expectedSize)
    NativeChatMutations.prepareIncomingChatFilePull(context, prepare.toString()) { preparedOffset, prepareError ->
      if (prepareError != null || preparedOffset == null) {
        failAndContinue(context, fileId, messageId, offset); return@prepareIncomingChatFilePull
      }
      val options = mapOf<String, Any?>(
        "fileId" to fileId,
        "messageId" to messageId,
        "peerIdentityId" to peerId,
        "destinationUri" to uri,
        "offset" to preparedOffset,
      )
      val dispatched = NativeLanTransportDispatch.pullChatFile(options) { result, pullError ->
        if (pullError != null || result == null) {
          failAndContinue(context, fileId, messageId, destination.length()); return@pullChatFile
        }
        val verify = JSONObject().put("fileId", fileId).put("messageId", messageId)
          .put("selfIdentityId", selfId).put("peerIdentityId", peerId)
          .put("localUri", result["localUri"] as? String ?: uri)
          .put("fileSize", expectedSize)
          .put("fileHash", desc.optString("fileHash").takeIf { desc.optString("hashAlg") == "sha256" }.orEmpty())
          .put("updatedAt", System.currentTimeMillis())
        NativeChatMutations.verifyAndCommitIncomingChatFile(context, verify.toString()) { _, verifyError ->
          if (verifyError != null) failAndContinue(context, fileId, messageId, destination.length())
          else finishAndContinue(context, fileId)
        }
      }
      if (!dispatched) returnToQueue(job)
    }
  }

  private fun failAndContinue(context: Context, fileId: String, messageId: String, bytes: Long) {
    NativeChatMutations.failIncomingChatFilePull(context, fileId, messageId, bytes) {
      finishAndContinue(context, fileId)
    }
  }

  private fun finishAndContinue(context: Context, fileId: String) {
    val next = complete(fileId)
    if (!NativeLanTransportDispatch.hasChatFilePuller()) {
      val ready = JSONArray(next)
      for (index in ready.length() - 1 downTo 0) returnToQueue(ready.getJSONObject(index))
    } else {
      runReady(context, next)
    }
  }

  @Synchronized private fun returnToQueue(job: JSONObject) {
    val fileId = job.optString("fileId").trim()
    if (fileId.isBlank()) return
    activeIds.remove(fileId)
    if (fileId in queuedIds) return
    if (queue.size >= MAX_QUEUED) return
    queue.addFirst(job.toString())
    queuedIds.add(fileId)
  }

  @Synchronized fun enqueueBatch(raw: String): String {
    val jobs = JSONArray(raw)
    require(jobs.length() <= MAX_QUEUED) { "Incoming file batch is too large" }
    val validated = ArrayList<JSONObject>(jobs.length())
    val batchIds = mutableSetOf<String>()
    for (index in 0 until jobs.length()) {
      val job = jobs.getJSONObject(index)
      val fileId = job.optString("fileId").trim()
      require(fileId.isNotBlank()) { "fileId required" }
      if (fileId in activeIds || fileId in queuedIds || !batchIds.add(fileId)) continue
      validated.add(job)
    }
    require(queue.size + validated.size <= MAX_QUEUED) { "Incoming file queue is full" }
    validated.forEach(::enqueueValidated)
    return drainReady()
  }

  private fun enqueueValidated(job: JSONObject) {
    val fileId = job.optString("fileId").trim()
    require(fileId.isNotBlank()) { "fileId required" }
    val jobOwner = job.optString("selfIdentityId").trim()
    require(jobOwner.isNotBlank() && jobOwner == ownerIdentityId) {
      "Incoming file pull owner does not match the active identity"
    }
    if (fileId in activeIds || fileId in queuedIds) return
    require(queue.size < MAX_QUEUED) { "Incoming file queue is full" }
    queue.addLast(job.toString())
    queuedIds.add(fileId)
  }

  @Synchronized fun complete(fileIdRaw: String): String {
    val fileId = fileIdRaw.trim()
    if (fileId.isNotBlank()) activeIds.remove(fileId)
    return drainReady()
  }

  private fun drainReady(): String {
    val ready = JSONArray()
    while (activeIds.size < MAX_ACTIVE && queue.isNotEmpty()) {
      val raw = queue.removeFirst()
      val job = JSONObject(raw)
      val fileId = job.optString("fileId").trim()
      queuedIds.remove(fileId)
      if (fileId.isBlank() || !activeIds.add(fileId)) continue
      ready.put(job)
    }
    return ready.toString()
  }
}
