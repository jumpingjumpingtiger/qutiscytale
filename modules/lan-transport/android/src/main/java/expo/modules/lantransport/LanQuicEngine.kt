package expo.modules.lantransport

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * agent.27 — QUIC façade used by [LanEngine].
 * Phase 2+: backed by [KwikQuicTransport] (QUIC RFC). MsQuic NDK remains optional later.
 */
class LanQuicEngine(
  private val appContext: Context,
  private val fileStore: LanFileStore? = null,
  private val expectedAttestationPackageName: String = QuicAttestationVerifier.EXPECTED_PACKAGE,
  private val onLog: (String) -> Unit,
  private val onEnvelope: (type: String, payload: JSONObject, connectionId: String, remoteHost: String) -> Unit,
  private val onConnectionState: (
    connectionId: String,
    peerHost: String,
    peerPort: Int,
    state: String,
    certFp: String?,
  ) -> Unit = { _, _, _, _, _ -> },
) {
  private val TAG = "LanQuicEngine"
  private val running = AtomicBoolean(false)
  private var transport: KwikQuicTransport? = null

  val registry: QuicPeerRegistry
    get() = transport?.registry ?: QuicPeerRegistry()

  fun certFingerprint(): String =
    transport?.certFingerprint() ?: QuicCertMaterial.current().fingerprintSha256Hex

  fun localQuicPort(): Int = transport?.localPort() ?: 0

  fun isTransportReady(): Boolean = transport?.isReady() == true

  fun startListen(): Int {
    if (!running.compareAndSet(false, true)) {
      return localQuicPort()
    }
    val t =
      KwikQuicTransport(
        appContext = appContext,
        fileStore = fileStore,
        expectedAttestationPackageName = expectedAttestationPackageName,
        onLog = onLog,
        onEnvelope = onEnvelope,
        onConnectionState = onConnectionState,
      )
    val port = t.startListen()
    transport = t
    onLog("LanQuicEngine ready port=$port fp=${t.certFingerprint().take(16)}…")
    return port
  }

  fun stop() {
    if (!running.getAndSet(false)) return
    try {
      transport?.stop()
    } catch (e: Exception) {
      Log.w(TAG, "stop", e)
    }
    transport = null
  }

  fun dial(host: String, quicPort: Int, expectedCertFp: String, peerIdentityId: String? = null): String {
    val t = transport ?: throw IllegalStateException("QUIC engine not started")
    return t.dial(host, quicPort, expectedCertFp, peerIdentityId)
  }

  fun quicFingerForConn(connectionId: String): String? = transport?.quicFingerForConn(connectionId)

  fun listSessionMetas(): List<QuicPeerRegistry.SessionMeta> = transport?.listSessionMetas().orEmpty()

  fun sendJson(connectionId: String, json: JSONObject) {
    val t = transport ?: throw IllegalStateException("QUIC engine not started")
    t.sendJson(connectionId, json)
  }

  fun sendJsonPinned(host: String, quicPort: Int, expectedCertFp: String, json: JSONObject): String {
    val t = transport ?: throw IllegalStateException("QUIC engine not started")
    return t.sendJsonToHost(host, quicPort, expectedCertFp, json)
  }

  fun pullChatFile(
    connectionId: String,
    fileId: String,
    messageId: String,
    offset: Long,
    destinationPath: String,
    onProgress: (Long, Long) -> Unit,
  ): JSONObject {
    val t = transport ?: throw IllegalStateException("QUIC engine not started")
    return t.pullChatFile(connectionId, fileId, messageId, offset, destinationPath, onProgress)
  }

  fun controlConnectionIdForPeer(peerIdentityId: String): String? =
    transport?.controlConnectionIdForPeer(peerIdentityId)

  fun pullFile(
    host: String,
    quicPort: Int,
    expectedCertFp: String,
    fileTicket: String,
    destinationPath: String,
    contentKeyHex: String? = null,
    onProgress: (Long, Long) -> Unit,
  ): JSONObject {
    val t = transport ?: throw IllegalStateException("QUIC engine not started")
    return t.pullFile(host, quicPort, expectedCertFp, fileTicket, destinationPath, contentKeyHex, onProgress)
  }

  fun close(connectionId: String) {
    transport?.close(connectionId)
  }

  fun closeAll(reason: String = "") {
    transport?.closeAll(reason)
  }

  fun closeMatching(peerCertFp: String?, host: String?) {
    transport?.closeMatching(peerCertFp, host)
  }
}
