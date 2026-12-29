package expo.modules.lantransport

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.SocketException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * LAN UDP STEP1 endpoint probe — Wi‑Fi-bound **multicast only**.
 *
 * agent.28: only `t=ep` (quicCertFp + quicPort + ip + admitToken). Identity / group /
 * BD heartbeats ride verified QUIC, not UDP.
 */
class LanUdpBeacon(
  private val appContext: Context,
  /** agent.28 STEP1 — unsigned endpoint probe (internal QUIC dial only, not Discover). */
  private val onEndpointProbe: (
    host: String,
    quicPort: Int,
    port: Int,
    quicCertFp: String,
    admitToken: String,
  ) -> Unit,
  private val onLog: (String) -> Unit,
) {
  private val TAG = "LanUdpBeacon"
  private val running = AtomicBoolean(false)
  private val presence = AtomicReference<Presence?>(null)
  private val scheduler = Executors.newSingleThreadScheduledExecutor()
  private var sendFuture: ScheduledFuture<*>? = null
  private var sendSocket: DatagramSocket? = null
  private var multicastSocket: MulticastSocket? = null
  private var mcastRxThread: Thread? = null

  data class Presence(
    val identityId: String,
    val publicKey: String,
    val nickname: String,
    val installationId: String,
    /** Advertised connect port (QUIC listen; historically named tcpPort). */
    val tcpPort: Int,
    /** MsQuic UDP listen port advertised for dial. */
    val quicPort: Int = 0,
    /** SHA-256 hex of ephemeral QUIC cert (process lifetime). */
    val quicCertFp: String = "",
    val localIpv4: String?,
  )

  fun start(presenceInfo: Presence, intervalMs: Long = INTERVAL_MS) {
    startInternal(presenceInfo, intervalMs)
  }

  private fun startInternal(presenceInfo: Presence, intervalMs: Long) {
    stop()
    presence.set(presenceInfo)
    if (!running.compareAndSet(false, true)) return

    val wifiNif = LanWifiNetwork.wifiInterface(appContext)
    val localIp = presenceInfo.localIpv4 ?: LanWifiNetwork.wifiIpv4(appContext)
    onLog("UDP bind wifiIp=$localIp iface=${wifiNif?.name}")

    try {
      val mcast =
        MulticastSocket(null).apply {
          reuseAddress = true
          bind(InetSocketAddress(PORT))
          soTimeout = 1500
          LanWifiNetwork.bindDatagram(appContext, this)
          try {
            if (wifiNif != null) {
              networkInterface = wifiNif
              joinGroup(InetSocketAddress(MULTICAST_GROUP, PORT), wifiNif)
            } else {
              joinGroup(MULTICAST_GROUP)
            }
          } catch (e: Exception) {
            onLog("multicast join soft-fail: ${e.message}")
          }
        }
      multicastSocket = mcast

      sendSocket =
        DatagramSocket(null).apply {
          reuseAddress = true
          bind(InetSocketAddress(0))
          LanWifiNetwork.bindDatagram(appContext, this)
        }
    } catch (e: Exception) {
      Log.e(TAG, "UDP beacon bind failed", e)
      onLog("UDP beacon bind failed: ${e.message}")
      running.set(false)
      return
    }

    mcastRxThread =
      Thread({ receiveLoop { multicastSocket } }, "qc-udp-mcast-rx").also {
        it.isDaemon = true
        it.start()
      }

    sendFuture =
      scheduler.scheduleAtFixedRate(
        {
          if (!running.get()) return@scheduleAtFixedRate
          try {
            sendOnce()
          } catch (e: Exception) {
            onLog("endpoint probe send failed: ${e.message}")
          }
        },
        0,
        intervalMs,
        TimeUnit.MILLISECONDS,
      )

    onLog("UDP endpoint probe on $PORT every ${intervalMs}ms (multicast)")
  }

  /** NSD / prior probe hint — retained for callers; multicast does not unicast. */
  fun notePeerHost(host: String?) {
    // no-op: discovery is multicast-only
  }

  fun updatePresence(presenceInfo: Presence) {
    presence.set(presenceInfo)
    try {
      repeat(3) { sendOnce() }
    } catch (_: Exception) {
    }
  }

  fun refreshFields(
    nickname: String? = null,
    publicKey: String? = null,
  ) {
    val current = presence.get() ?: return
    updatePresence(
      current.copy(
        nickname = nickname?.trim()?.ifBlank { current.nickname } ?: current.nickname,
        publicKey = publicKey?.ifBlank { null } ?: current.publicKey,
      )
    )
  }

  fun stop() {
    running.set(false)
    sendFuture?.cancel(false)
    sendFuture = null
    try {
      val nif = LanWifiNetwork.wifiInterface(appContext)
      if (nif != null) {
        multicastSocket?.leaveGroup(InetSocketAddress(MULTICAST_GROUP, PORT), nif)
      } else {
        multicastSocket?.leaveGroup(MULTICAST_GROUP)
      }
    } catch (_: Exception) {
    }
    try {
      multicastSocket?.close()
    } catch (_: Exception) {
    }
    multicastSocket = null
    try {
      sendSocket?.close()
    } catch (_: Exception) {
    }
    sendSocket = null
    mcastRxThread = null
    presence.set(null)
  }

  private fun sendOnce() {
    val self = presence.get() ?: return
    val fp = self.quicCertFp.trim().lowercase()
    if (fp.isBlank() || self.quicPort <= 0) return
    val payload =
      JSONObject()
        .put("v", 1)
        .put("t", "ep")
        .put("quicCertFp", fp)
        .put("quicPort", self.quicPort)
        .put("port", self.tcpPort)
        .put("ip", self.localIpv4 ?: JSONObject.NULL)
        .put("admitToken", QuicAdmitTokens.issueNext())
        .put("ts", System.currentTimeMillis())
    sendPayload(payload)
  }

  private fun sendPayload(payload: JSONObject) {
    val bytes = LanWireMagic.sealPayloadBytes(payload.toString())
    val sock = sendSocket ?: return
    try {
      sock.send(DatagramPacket(bytes, bytes.size, MULTICAST_GROUP, PORT))
    } catch (e: Exception) {
      onLog("mcast send: ${e.message}")
    }
  }

  private fun receiveLoop(socketProvider: () -> DatagramSocket?) {
    val buf = ByteArray(2048)
    while (running.get()) {
      val sock = socketProvider() ?: break
      try {
        val packet = DatagramPacket(buf, buf.size)
        sock.receive(packet)
        handlePacket(packet)
      } catch (_: java.net.SocketTimeoutException) {
        // loop
      } catch (e: SocketException) {
        if (running.get()) onLog("rx socket: ${e.message}")
        break
      } catch (e: Exception) {
        if (running.get()) onLog("rx error: ${e.message}")
      }
    }
  }

  private fun handlePacket(packet: DatagramPacket) {
    val self = presence.get() ?: return
    if (packet.length <= 0) return
    val wire = packet.data.copyOf(packet.length)
    val opened = LanWireMagic.openPayloadBytes(wire) ?: return
    try {
      val json = JSONObject(opened)
      val t = json.optString("t")
      if (t != "ep") return
      handleEndpointProbe(json, packet, self)
    } catch (e: Exception) {
      if (running.get()) onLog("ep parse: ${e.message}")
    }
  }

  /** agent.28 STEP1 — unsigned endpoint advert (fp + ip + port). */
  private fun handleEndpointProbe(json: JSONObject, packet: DatagramPacket, self: Presence) {
    val quicCertFp = json.optString("quicCertFp").trim().lowercase()
    val quicPort = json.optInt("quicPort")
    val port = json.optInt("port").takeIf { it > 0 } ?: quicPort
    val ts = json.optLong("ts")
    val admitToken = json.optString("admitToken").trim()
    val fromPacket = packet.address?.hostAddress?.trim().orEmpty()
    if (quicCertFp.isBlank() || quicPort <= 0 || port <= 0) return
    if (ts > 0L && kotlin.math.abs(System.currentTimeMillis() - ts) > MAX_PROBE_AGE_MS) return
    val selfFp = self.quicCertFp.trim().lowercase()
    if (selfFp.isNotBlank() && quicCertFp == selfFp) {
      return
    }

    val advertised = json.optString("ip").trim()
    val host =
      when {
        advertised.isNotBlank() &&
          advertised != "null" &&
          !advertised.startsWith("10.10.") &&
          !(advertised.contains(':') && !advertised.contains('.')) -> advertised
        fromPacket.isNotBlank() && !(fromPacket.contains(':') && !fromPacket.contains('.')) ->
          fromPacket
        else -> {
          android.util.Log.i(
            "LLCHAT_DIAG",
            "[udp/ep] drop-host fp=${quicCertFp.take(12)} adv=$advertised from=$fromPacket",
          )
          return
        }
      }

    android.util.Log.i(
      "LLCHAT_DIAG",
      "[udp/ep] accept host=$host qport=$quicPort fp=${quicCertFp.take(12)} tokenLen=${admitToken.length}",
    )
    onEndpointProbe(host, quicPort, port, quicCertFp, admitToken)
  }

  companion object {
    private val MULTICAST_GROUP = java.net.InetAddress.getByName("239.255.77.88")
    const val PORT = 47888
    const val INTERVAL_MS = 1000L
    /**
     * Close QUIC after this many missed probe cycles
     * (3 × [INTERVAL_MS]).
     */
    const val EP_MISS_CLOSE_MS = INTERVAL_MS * QuicAdmitTokens.RING
    const val TIMEOUT_MS = EP_MISS_CLOSE_MS
    const val MAX_PROBE_AGE_MS = 60_000L
  }
}
