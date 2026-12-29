package expo.modules.lantransport

import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets

/** Length-prefixed UTF-8 JSON frames (+ optional binary blob stream for files). */
object LanProtocol {
  const val TYPE_MESSAGE = "message"
  const val TYPE_ACK = "ack"
  const val TYPE_GROUP = "group"
  const val TYPE_GROUP_SYNC = "group_sync"
  /** agent.28 — QUIC link identity heartbeat (verified conn). */
  const val TYPE_IDENTITY_HB = "identity_hb"
  /** agent.28 — QUIC link group heartbeat. */
  const val TYPE_GROUP_HB = "group_hb"
  /** agent.27 — per (peer×group) E2E bootstrap after verified ghb. */
  const val TYPE_GROUP_PEER_HELLO = "group_peer_hello"
  /** agent.28 — QUIC link group discover advertise. */
  const val TYPE_GROUP_ADV = "group_adv"
  /**
   * Post-TLS admission: dialer/peer presents a token recently heard on UDP `t=ep`.
   * Must succeed before STEP3 idhb can mark verified.
   */
  const val TYPE_ADMIT = "admit"
  /** Accepter ack after validating [TYPE_ADMIT] against local 3-cycle token ring. */
  const val TYPE_ADMIT_OK = "admit_ok"
  const val TYPE_FILE_REQUEST = "file_request"
  const val TYPE_FILE_META = "file_meta"
  /** agent.31 — chat file bulk session (dedicated QUIC stream). */
  const val TYPE_FILE_SESSION_OPEN = "file_session_open"
  const val TYPE_FILE_SESSION_READY = "file_session_ready"
  const val TYPE_FILE_SESSION_META = "file_session_meta"
  const val TYPE_FILE_SESSION_END = "file_session_end"
  const val MAX_FRAME_BYTES = 512 * 1024
  const val FILE_CHUNK_BYTES = 64 * 1024
  /** AES-GCM nonce(12)+tag(16) overhead on each sealed chunk. */
  const val FILE_CHUNK_AEAD_OVERHEAD = 28
  const val MAX_FILE_BYTES = 64L * 1024L * 1024L
  /** Chat attachments (Me→Files QR path stays at MAX_FILE_BYTES). */
  const val MAX_CHAT_FILE_BYTES = 256L * 1024L * 1024L

  /** QUIC path — length-prefix JSON without LanShell (TLS provides transport secrecy). */
  fun writeClearJsonFrame(out: OutputStream, json: JSONObject) {
    val bytes = json.toString().toByteArray(StandardCharsets.UTF_8)
    if (bytes.size > MAX_FRAME_BYTES) {
      throw IllegalArgumentException("Frame too large: ${bytes.size}")
    }
    val dos = DataOutputStream(out)
    dos.writeInt(bytes.size)
    dos.write(bytes)
    dos.flush()
  }

  fun readClearJsonFrame(input: InputStream): JSONObject? {
    val dis = DataInputStream(input)
    val length =
      try {
        dis.readInt()
      } catch (_: Exception) {
        return null
      }
    if (length <= 0 || length > MAX_FRAME_BYTES) {
      throw IllegalArgumentException("Invalid frame length: $length")
    }
    val bytes = ByteArray(length)
    dis.readFully(bytes)
    return try {
      JSONObject(String(bytes, StandardCharsets.UTF_8))
    } catch (_: Exception) {
      null
    }
  }

  fun writeBinaryChunk(out: OutputStream, chunk: ByteArray) {
    val dos = DataOutputStream(out)
    dos.writeInt(chunk.size)
    if (chunk.isNotEmpty()) {
      dos.write(chunk)
    }
    dos.flush()
  }

  fun readBinaryChunk(input: InputStream): ByteArray? {
    val dis = DataInputStream(input)
    val length = try {
      dis.readInt()
    } catch (_: Exception) {
      return null
    }
    if (length < 0 || length > FILE_CHUNK_BYTES + FILE_CHUNK_AEAD_OVERHEAD) {
      throw IllegalArgumentException("Invalid chunk length: $length")
    }
    if (length == 0) {
      return ByteArray(0)
    }
    val bytes = ByteArray(length)
    dis.readFully(bytes)
    return bytes
  }

  fun envelope(type: String, payload: JSONObject): JSONObject {
    return JSONObject()
      .put("type", type)
      .put("payload", payload)
  }
}
