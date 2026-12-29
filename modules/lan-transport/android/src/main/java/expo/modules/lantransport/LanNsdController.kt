package expo.modules.lantransport

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build

class LanNsdController(
  context: Context,
  private val serviceType: String,
  private val onPeerResolved: (LanPeer) -> Unit,
  private val onPeerLost: (String) -> Unit,
  private val onLog: (String) -> Unit,
) {
  private val nsdManager = context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
  private var registrationListener: NsdManager.RegistrationListener? = null
  private var discoveryListener: NsdManager.DiscoveryListener? = null
  private var registeredName: String? = null
  private val resolving = HashSet<String>()
  private val resolveAttempts = HashMap<String, Int>()
  /** host:port → last announce (re-emit when endpoint changes). */
  private val announcedEndpoint = HashMap<String, Pair<String, Int>>()

  fun registerAndDiscover(
    identityId: String,
    publicKey: String,
    nickname: String,
    installationId: String,
    port: Int,
    localIpv4: String? = null,
  ) {
    // Capture outer values first: inside NsdServiceInfo.apply {}, `serviceType`/`port`
    // resolve to NsdServiceInfo getters (often null/0), not constructor params.
    val resolvedType = normalizeType(this.serviceType)
    val listenPort = port
    // agent.28: NSD is host:port unicast seed only — no identity TXT / name leak.
    val encodedName = encodeServiceName(localIpv4, listenPort)
    val info = NsdServiceInfo().apply {
      serviceName = encodedName
      serviceType = resolvedType
      this.port = listenPort
      setAttribute("caps", "msg,ack,file,quic")
      if (!localIpv4.isNullOrBlank()) {
        setAttribute("ip", localIpv4)
      }
    }

    val regListener = object : NsdManager.RegistrationListener {
      override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
        registeredName = serviceInfo.serviceName
        onLog("NSD registered ${serviceInfo.serviceName}")
      }

      override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
        onLog("NSD register failed: $errorCode")
      }

      override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
        onLog("NSD unregistered")
      }

      override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
        onLog("NSD unregister failed: $errorCode")
      }
    }
    registrationListener = regListener
    nsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, regListener)

    val discListener = object : NsdManager.DiscoveryListener {
      override fun onDiscoveryStarted(regType: String) {
        onLog("NSD discovery started: $regType")
      }

      override fun onServiceFound(service: NsdServiceInfo) {
        val name = service.serviceName
        if (name == registeredName) return
        // MIUI often never completes resolve for Android.local. peers — advertise
        // host/port/identity in the service name so discovery still works.
        emitFromServiceName(name)
        resolve(service)
      }

      override fun onServiceLost(service: NsdServiceInfo) {
        val fromName = parseServiceName(service.serviceName)
        val key = fromName?.let { "${it.host}:${it.port}" } ?: service.serviceName
        synchronized(announcedEndpoint) { announcedEndpoint.remove(key) }
        onLog("NSD lost hint $key")
      }

      override fun onDiscoveryStopped(serviceType: String) {
        onLog("NSD discovery stopped")
      }

      override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
        onLog("NSD start discovery failed: $errorCode")
      }

      override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
        onLog("NSD stop discovery failed: $errorCode")
      }
    }
    discoveryListener = discListener
    nsdManager.discoverServices(resolvedType, NsdManager.PROTOCOL_DNS_SD, discListener)
  }

  fun stop() {
    try {
      discoveryListener?.let { nsdManager.stopServiceDiscovery(it) }
    } catch (_: Exception) {
    }
    discoveryListener = null
    try {
      registrationListener?.let { nsdManager.unregisterService(it) }
    } catch (_: Exception) {
    }
    registrationListener = null
    synchronized(announcedEndpoint) { announcedEndpoint.clear() }
  }

  private fun emitFromServiceName(name: String?) {
    val parsed = parseServiceName(name) ?: return
    val key = "${parsed.host}:${parsed.port}"
    val endpointChanged =
      synchronized(announcedEndpoint) {
        val prev = announcedEndpoint[key]
        val same = prev != null && prev.first == parsed.host && prev.second == parsed.port
        if (same) return
        announcedEndpoint[key] = parsed.host to parsed.port
        prev != null
      }
    onLog(
      "NSD name-hint ${parsed.host}:${parsed.port}" +
        if (endpointChanged) " (endpoint refresh)" else ""
    )
    // Empty identity — engine uses host for UDP unicast seed only.
    onPeerResolved(
      LanPeer(
        identityId = "",
        publicKey = "",
        nickname = "",
        installationId = "",
        host = parsed.host,
        port = parsed.port,
        capabilities = listOf("msg", "ack", "file", "quic"),
      )
    )
  }

  private fun resolve(service: NsdServiceInfo) {
    val key = service.serviceName
    synchronized(resolving) {
      if (!resolving.add(key)) return
    }
    nsdManager.resolveService(service, object : NsdManager.ResolveListener {
      override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
        synchronized(resolving) { resolving.remove(key) }
        // Name-encoded hint already emitted in onServiceFound; still retry resolve
        // a couple times for nickname/publicKey TXT enrichment.
        val attempts = synchronized(resolving) {
          val n = (resolveAttempts[key] ?: 0) + 1
          resolveAttempts[key] = n
          n
        }
        onLog("NSD resolve failed ($key): $errorCode attempt=$attempts")
        emitFromServiceName(serviceInfo.serviceName)
        if (attempts <= 2) {
          android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            if (discoveryListener == null) return@postDelayed
            resolve(serviceInfo)
          }, 750L * attempts)
        }
      }

      override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
        synchronized(resolving) {
          resolving.remove(key)
          resolveAttempts.remove(key)
        }
        val attrs = serviceInfo.attributesOrEmpty()
        val fromName = parseServiceName(serviceInfo.serviceName)
        val hostFromResolve = serviceInfo.host?.hostAddress
        val host = when {
          !hostFromResolve.isNullOrBlank() &&
            hostFromResolve != "0.0.0.0" &&
            !isLikelyVpnAddress(hostFromResolve) -> hostFromResolve
          !attrs["ip"].isNullOrBlank() -> attrs["ip"]!!
          fromName != null -> fromName.host
          else -> return
        }
        val peerPort =
          when {
            serviceInfo.port > 0 -> serviceInfo.port
            fromName != null -> fromName.port
            else -> return
          }
        val peer = LanPeer(
          identityId = "",
          publicKey = "",
          nickname = "",
          installationId = "",
          host = host,
          port = peerPort,
          capabilities = (attrs["caps"] ?: "msg,ack,file,quic").split(',').filter { it.isNotBlank() },
        )
        onPeerResolved(peer)
      }
    })
  }

  private fun normalizeType(type: String): String {
    var t = type.trim()
    if (!t.startsWith("_")) t = "_$t"
    if (!t.endsWith(".")) t = "$t."
    // Android expects e.g. "_qutiscytale._tcp."
    return t
  }

  private fun NsdServiceInfo.attributesOrEmpty(): Map<String, String> {
    val raw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
      attributes
    } else {
      emptyMap()
    }
    val out = HashMap<String, String>()
    for ((k, v) in raw) {
      out[k] = try {
        String(v, Charsets.UTF_8)
      } catch (_: Exception) {
        ""
      }
    }
    return out
  }

  companion object {
    data class EncodedPeer(val host: String, val port: Int)

    /**
     * `qc-<ipv4hex8>-<portHex4>` — host:port seed only (no identity).
     */
    fun encodeServiceName(ipv4: String?, port: Int): String {
      val ipHex = ipv4ToHex(ipv4) ?: "00000000"
      val portHex = (port and 0xffff).toString(16).padStart(4, '0')
      return "qc-$ipHex-$portHex"
    }

    fun parseServiceName(name: String?): EncodedPeer? {
      if (name.isNullOrBlank()) return null
      val parts = name.split('-')
      if (parts.size < 3 || !parts[0].equals("qc", ignoreCase = true)) return null
      val host = hexToIpv4(parts[1]) ?: return null
      val port = parts[2].toIntOrNull(16) ?: return null
      if (port <= 0 || port > 65535) return null
      return EncodedPeer(host = host, port = port)
    }

    private fun ipv4ToHex(ipv4: String?): String? {
      if (ipv4.isNullOrBlank()) return null
      val parts = ipv4.trim().split('.')
      if (parts.size != 4) return null
      return try {
        parts.joinToString("") { p ->
          val n = p.toInt()
          if (n !in 0..255) throw IllegalArgumentException()
          n.toString(16).padStart(2, '0')
        }.uppercase()
      } catch (_: Exception) {
        null
      }
    }

    private fun hexToIpv4(hex: String): String? {
      if (hex.length != 8) return null
      return try {
        val b = (0..3).map { i ->
          hex.substring(i * 2, i * 2 + 2).toInt(16)
        }
        b.joinToString(".")
      } catch (_: Exception) {
        null
      }
    }

    private fun isLikelyVpnAddress(host: String): Boolean {
      // Common tunnel pools; prefer TXT/name-encoded LAN IP when resolve returns these.
      return host.startsWith("10.10.") ||
        host.startsWith("10.8.") ||
        host.startsWith("26.") ||
        host.startsWith("100.64.")
    }
  }
}
