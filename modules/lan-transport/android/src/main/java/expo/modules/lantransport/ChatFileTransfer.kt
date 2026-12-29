package expo.modules.lantransport

import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * agent.31 — chat file bulk on a dedicated QUIC stream.
 * Ephemeral FK per session; offset resume; memory-only keys.
 */
object ChatFileTransfer {
  const val TYPE_OPEN = "file_session_open"
  const val TYPE_READY = "file_session_ready"
  const val TYPE_META = "file_session_meta"
  const val TYPE_END = "file_session_end"

  fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

  /** Puller side — opens stream, negotiates FK, receives chunks with resume. */
  fun pull(
    input: InputStream,
    output: OutputStream,
    fileId: String,
    messageId: String,
    offset: Long,
    destinationPath: String,
    onProgress: (transferred: Long, total: Long) -> Unit,
  ): JSONObject {
    val clientEph = ChatFileCrypto.generateEphKeyPair()
    try {
      writeClearJsonFrame(
        output,
        LanProtocol.envelope(
          TYPE_OPEN,
          JSONObject()
            .put("fileId", fileId)
            .put("messageId", messageId)
            .put("offset", offset)
            .put("clientEphPub", hex(clientEph.publicKey)),
        ),
      )

      val readyFrame =
        readClearJsonFrame(input)
          ?: throw IllegalStateException("No file_session_ready")
      if (readyFrame.optString("type") != TYPE_READY) {
        throw IllegalStateException("Unexpected frame: ${readyFrame.optString("type")}")
      }
      val ready = readyFrame.optJSONObject("payload") ?: JSONObject()
      if (!ready.optBoolean("ok", false)) {
        throw IllegalStateException(ready.optString("error", "file_session_rejected"))
      }
      val serverPubHex = ready.optString("serverEphPub")
      if (serverPubHex.isBlank()) throw IllegalStateException("missing serverEphPub")
      val serverPub = ChatFileCrypto.hexToBytes(serverPubHex)
      val shared = ChatFileCrypto.sharedSecret(clientEph.privateKey, serverPub)
      val fk =
        ChatFileCrypto.deriveFk(shared, fileId, messageId, offset, clientEph.publicKey, serverPub)

      val metaFrame =
        readClearJsonFrame(input)
          ?: throw IllegalStateException("No file_session_meta")
      if (metaFrame.optString("type") != TYPE_META) {
        throw IllegalStateException("Unexpected meta: ${metaFrame.optString("type")}")
      }
      val meta = metaFrame.optJSONObject("payload") ?: JSONObject()
      if (!meta.optBoolean("ok", false)) {
        throw IllegalStateException(meta.optString("error", "file_meta_failed"))
      }
      val total = meta.optLong("fileSize", -1L)
      if (total < 0 || total > LanProtocol.MAX_CHAT_FILE_BYTES) {
        throw IllegalStateException("Invalid file size")
      }
      val chunkSize = meta.optInt("chunkSize", LanProtocol.FILE_CHUNK_BYTES)

      val dest = File(destinationPath)
      dest.parentFile?.mkdirs()
      val append = offset > 0 && dest.exists()
      var sessionTransferred = 0L
      BufferedOutputStream(FileOutputStream(dest, append)).use { fos ->
        while (true) {
          val chunk = LanProtocol.readBinaryChunk(input) ?: throw IllegalStateException("truncated")
          if (chunk.isEmpty()) break
          val plain = FileChunkAead.open(fk, chunk)
          fos.write(plain)
          sessionTransferred += plain.size
          onProgress(offset + sessionTransferred, total)
          if (offset + sessionTransferred > LanProtocol.MAX_CHAT_FILE_BYTES) {
            throw IllegalStateException("file too large")
          }
        }
        fos.flush()
      }

      val endFrame = readClearJsonFrame(input)
      if (endFrame?.optString("type") == TYPE_END) {
        val end = endFrame.optJSONObject("payload") ?: JSONObject()
        if (!end.optBoolean("ok", true)) {
          throw IllegalStateException(end.optString("error", "file_session_end_failed"))
        }
      }

      if (offset == 0L && sessionTransferred != total) {
        dest.delete()
        throw IllegalStateException("size mismatch: got $sessionTransferred expected $total")
      }

      return meta
        .put("fileId", fileId)
        .put("bytesReceived", offset + sessionTransferred)
        .put("chunkSize", chunkSize)
    } finally {
      ChatFileCrypto.zeroize(clientEph.privateKey)
    }
  }

  /** Server side — serves announced chat file on inbound stream. */
  fun serve(
    input: InputStream,
    output: OutputStream,
    store: LanFileStore,
  ) {
    val openFrame =
      readClearJsonFrame(input)
        ?: return
    if (openFrame.optString("type") != TYPE_OPEN) return
    val open = openFrame.optJSONObject("payload") ?: JSONObject()
    val fileId = open.optString("fileId")
    val messageId = open.optString("messageId")
    val offset = open.optLong("offset", 0L)
    val clientPubHex = open.optString("clientEphPub")
    if (fileId.isBlank() || messageId.isBlank() || clientPubHex.isBlank()) {
      writeError(output, TYPE_READY, "bad_open")
      return
    }

    val announced = store.getByFileId(fileId)
    if (announced == null) {
      writeError(output, TYPE_READY, "file_unavailable")
      return
    }
    val file = File(announced.localPath)
    if (!file.exists() || file.length() > LanProtocol.MAX_CHAT_FILE_BYTES) {
      writeError(output, TYPE_READY, "file_unavailable")
      return
    }
    if (offset < 0 || offset > file.length()) {
      writeError(output, TYPE_READY, "bad_offset")
      return
    }

    val serverEph = ChatFileCrypto.generateEphKeyPair()
    try {
      val clientPub = ChatFileCrypto.hexToBytes(clientPubHex)
      val shared = ChatFileCrypto.sharedSecret(serverEph.privateKey, clientPub)
      val fk =
        ChatFileCrypto.deriveFk(shared, fileId, messageId, offset, clientPub, serverEph.publicKey)

      writeClearJsonFrame(
        output,
        LanProtocol.envelope(
          TYPE_READY,
          JSONObject()
            .put("ok", true)
            .put("serverEphPub", hex(serverEph.publicKey)),
        ),
      )

      val total = file.length()
      writeClearJsonFrame(
        output,
        LanProtocol.envelope(
          TYPE_META,
          JSONObject()
            .put("ok", true)
            .put("fileId", announced.fileId)
            .put("fileName", announced.fileName)
            .put("fileSize", total)
            .put("fileHash", announced.fileHash)
            .put("offset", offset)
            .put("chunkSize", LanProtocol.FILE_CHUNK_BYTES)
            .put("contentEnc", true),
        ),
      )

      var sent = 0L
      BufferedInputStream(FileInputStream(file)).use { fis ->
        if (offset > 0) fis.skip(offset)
        val buffer = ByteArray(LanProtocol.FILE_CHUNK_BYTES)
        while (true) {
          val read = fis.read(buffer)
          if (read <= 0) break
          val plain = if (read == buffer.size) buffer else buffer.copyOf(read)
          val wire = FileChunkAead.seal(fk, plain)
          LanProtocol.writeBinaryChunk(output, wire)
          sent += read
        }
        LanProtocol.writeBinaryChunk(output, ByteArray(0))
      }

      writeClearJsonFrame(
        output,
        LanProtocol.envelope(
          TYPE_END,
          JSONObject()
            .put("ok", true)
            .put("bytesSent", sent)
            .put("offset", offset),
        ),
      )
    } finally {
      ChatFileCrypto.zeroize(serverEph.privateKey)
    }
  }

  private fun writeError(out: OutputStream, type: String, code: String) {
    writeClearJsonFrame(
      out,
      LanProtocol.envelope(type, JSONObject().put("ok", false).put("error", code)),
    )
  }

  private fun writeClearJsonFrame(out: OutputStream, json: JSONObject) {
    LanProtocol.writeClearJsonFrame(out, json)
  }

  private fun readClearJsonFrame(input: InputStream): JSONObject? =
    LanProtocol.readClearJsonFrame(input)
}
