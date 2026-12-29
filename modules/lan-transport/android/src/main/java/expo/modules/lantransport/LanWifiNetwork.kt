package expo.modules.lantransport

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.util.Log
import android.net.wifi.WifiManager
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.Socket
import java.util.Collections

/**
 * Pin LAN discovery/traffic to the **primary** Wi‑Fi STA so:
 * - VPN (tun0) does not steal UDP / confuse local IPv4
 * - Dual-Wi‑Fi (Pixel wlan0+wlan1) does not bind to a secondary AP that may
 *   collide with a peer's address on the primary LAN
 */
object LanWifiNetwork {
  private const val TAG = "LanWifiNetwork"

  fun wifiNetwork(context: Context): Network? {
    val cm = connectivity(context) ?: return null
    try {
      var primary: Network? = null
      var fallback: Network? = null
      for (network in cm.allNetworks) {
        if (!isWifi(cm, network)) continue
        if (fallback == null) fallback = network
        if (isPrimaryWifi(cm, network)) {
          primary = network
          break
        }
        // Prefer networks that look like the default Wi‑Fi route.
        if (primary == null && hasLanRoute(cm, network)) {
          primary = network
        }
      }
      if (primary != null) return primary
      val active = cm.activeNetwork
      if (active != null && isWifi(cm, active)) return active
      return fallback
    } catch (e: Exception) {
      Log.w(TAG, "wifiNetwork lookup failed", e)
    }
    return null
  }

  /** Fail closed on cellular while allowing a VPN whose underlying LAN is Wi-Fi. */
  fun isLanWifiAvailable(context: Context): Boolean {
    val cm = connectivity(context) ?: return false
    return try {
      val active = cm.activeNetwork
      val activeCaps = active?.let(cm::getNetworkCapabilities)
      if (activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true &&
        !activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return false
      wifiNetwork(context) != null
    } catch (_: Exception) { false }
  }

  /** Prefer LinkProperties of the primary Wi‑Fi Network; never return tun/VPN addresses. */
  fun wifiIpv4(context: Context): String? {
    val cm = connectivity(context)
    val network = wifiNetwork(context)
    if (cm != null && network != null) {
      try {
        val lp = cm.getLinkProperties(network)
        if (lp != null) {
          for (la in lp.linkAddresses) {
            val addr = la.address
            if (addr is Inet4Address && !addr.isLoopbackAddress) {
              return addr.hostAddress
            }
          }
        }
      } catch (e: Exception) {
        Log.w(TAG, "LinkProperties IPv4 failed", e)
      }
    }
    return ipv4FromWlanInterface()
  }

  /** Current primary-Wi-Fi hint used to keep lan_bound group presence local and native. */
  @Suppress("DEPRECATION")
  fun currentLanBoundHint(context: Context): String? {
    if (wifiNetwork(context) == null) return null
    val ip = wifiIpv4(context)
    val subnet = ip?.let {
      val parts = it.split('.')
      if (parts.size == 4) "subnet:${parts[0]}.${parts[1]}.${parts[2]}.0/24" else "ip:$it"
    }
    val bssid = try {
      val manager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
      manager?.connectionInfo?.bssid?.trim()?.lowercase()?.takeUnless {
        it.isBlank() || it == "02:00:00:00:00:00" || it == "00:00:00:00:00:00"
      }
    } catch (_: Exception) { null }
    return when {
      bssid != null && subnet != null -> "bssid:$bssid|$subnet"
      bssid != null -> "bssid:$bssid"
      else -> subnet
    }
  }

  fun lanBoundHintsCompatible(bound: String?, current: String?): Boolean {
    val expected = bound?.trim().orEmpty()
    if (expected.isBlank()) return true
    val actual = current?.trim().orEmpty()
    if (actual.isBlank()) return false
    if (expected == actual) return true
    fun part(value: String, prefix: String) = value.split('|').firstOrNull { it.startsWith(prefix) }?.removePrefix(prefix)
    val expectedBssid = part(expected, "bssid:")
    val actualBssid = part(actual, "bssid:")
    if (expectedBssid != null) return actualBssid != null && expectedBssid.equals(actualBssid, ignoreCase = true)
    val expectedSubnet = part(expected, "subnet:")
    val actualSubnet = part(actual, "subnet:")
    if (expectedSubnet != null && actualSubnet != null && expectedSubnet == actualSubnet) return true
    val expectedIp = part(expected, "ip:")
    val actualIp = part(actual, "ip:")
    return expectedIp != null && actualIp != null && expectedIp == actualIp
  }

  fun wifiInterface(context: Context): NetworkInterface? {
    val ip = wifiIpv4(context)
    try {
      var wlan0: NetworkInterface? = null
      for (nif in Collections.list(NetworkInterface.getNetworkInterfaces())) {
        if (!nif.isUp || nif.isLoopback || isNonLanName(nif.name)) continue
        val match =
          Collections.list(nif.inetAddresses).any { addr ->
            addr is Inet4Address && (ip == null || addr.hostAddress == ip)
          }
        if (match) return nif
        if (nif.name.equals("wlan0", ignoreCase = true)) wlan0 = nif
      }
      // Prefer wlan0 over wlan1 when IP match failed.
      if (wlan0 != null) return wlan0
      for (nif in Collections.list(NetworkInterface.getNetworkInterfaces())) {
        if (!nif.isUp || nif.isLoopback || isNonLanName(nif.name)) continue
        if (nif.name.startsWith("wlan", ignoreCase = true)) return nif
      }
    } catch (_: Exception) {
    }
    return null
  }

  fun bindDatagram(context: Context, socket: DatagramSocket) {
    if (!hasVpnTransport(context)) return
    val network = wifiNetwork(context) ?: return
    try {
      network.bindSocket(socket)
    } catch (e: Exception) {
      Log.w(TAG, "bindDatagram failed (continuing unbound): ${e.message}")
    }
  }

  /** Bind LAN QUIC sockets to the selected Wi-Fi network, regardless of VPN state. */
  fun bindLanDatagram(context: Context, socket: DatagramSocket): Boolean {
    val network = wifiNetwork(context) ?: run {
      Log.w(TAG, "bindLanDatagram skipped: no Wi-Fi network")
      return false
    }
    return try {
      network.bindSocket(socket)
      Log.i(TAG, "LAN datagram bound to Wi-Fi network=${network.networkHandle}")
      true
    } catch (e: Exception) {
      Log.w(TAG, "bindLanDatagram failed network=${network.networkHandle}: ${e.message}")
      false
    }
  }

  fun bindTcp(context: Context, socket: Socket) {
    // Only pin to Wi‑Fi when a VPN is also present. Blind bindSocket on some
    // Android 16 builds throws EPERM and has left sockets unusable for LAN.
    if (!hasVpnTransport(context)) return
    val network = wifiNetwork(context) ?: return
    try {
      network.bindSocket(socket)
    } catch (e: Exception) {
      Log.w(TAG, "bindTcp failed (continuing unbound): ${e.message}")
    }
  }

  private fun hasVpnTransport(context: Context): Boolean {
    val cm = connectivity(context) ?: return false
    return try {
      cm.allNetworks.any { network ->
        cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
      }
    } catch (_: Exception) {
      false
    }
  }

  /** Keep a Wi‑Fi NetworkCallback so the system treats LAN as intentional. */
  fun requestWifiKeepalive(context: Context): ConnectivityManager.NetworkCallback? {
    val cm = connectivity(context) ?: return null
    val request =
      NetworkRequest.Builder()
        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        .build()
    val callback =
      object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
          Log.i(TAG, "Wi‑Fi network available for LAN")
        }
      }
    return try {
      cm.requestNetwork(request, callback)
      callback
    } catch (e: Exception) {
      Log.w(TAG, "requestNetwork Wi‑Fi failed", e)
      null
    }
  }

  fun releaseWifiKeepalive(context: Context, callback: ConnectivityManager.NetworkCallback?) {
    if (callback == null) return
    try {
      connectivity(context)?.unregisterNetworkCallback(callback)
    } catch (_: Exception) {
    }
  }

  private fun connectivity(context: Context): ConnectivityManager? {
    return context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE)
      as? ConnectivityManager
  }

  private fun isWifi(cm: ConnectivityManager, network: Network): Boolean {
    val caps = cm.getNetworkCapabilities(network) ?: return false
    return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
      !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
  }

  private fun isPrimaryWifi(cm: ConnectivityManager, network: Network): Boolean {
    val caps = cm.getNetworkCapabilities(network) ?: return false
    val info = caps.transportInfo ?: return false
    // WifiInfo.isPrimary() is API 31+ and not always visible to the compiler
    // (unresolved reference on some android.jar stubs). Use reflection.
    return try {
      if (Build.VERSION.SDK_INT < 31) return true
      val method = info.javaClass.methods.firstOrNull {
        it.name == "isPrimary" && it.parameterCount == 0
      } ?: return false
      method.invoke(info) as? Boolean == true
    } catch (_: Exception) {
      false
    }
  }

  private fun hasLanRoute(cm: ConnectivityManager, network: Network): Boolean {
    return try {
      val lp = cm.getLinkProperties(network) ?: return false
      lp.linkAddresses.any { it.address is Inet4Address && !it.address.isLoopbackAddress }
    } catch (_: Exception) {
      false
    }
  }

  private fun ipv4FromWlanInterface(): String? {
    try {
      // Prefer wlan0 explicitly (dual-STA phones often also have wlan1).
      for (preferred in listOf("wlan0", "wlan1")) {
        for (nif in Collections.list(NetworkInterface.getNetworkInterfaces())) {
          if (!nif.name.equals(preferred, ignoreCase = true)) continue
          if (!nif.isUp || nif.isLoopback) continue
          for (addr in Collections.list(nif.inetAddresses)) {
            if (addr is Inet4Address && !addr.isLoopbackAddress) {
              return addr.hostAddress
            }
          }
        }
      }
      for (nif in Collections.list(NetworkInterface.getNetworkInterfaces())) {
        if (!nif.isUp || nif.isLoopback || isNonLanName(nif.name)) continue
        if (!nif.name.startsWith("wlan", ignoreCase = true) &&
          !nif.name.startsWith("eth", ignoreCase = true)
        ) {
          continue
        }
        for (addr in Collections.list(nif.inetAddresses)) {
          if (addr is Inet4Address && !addr.isLoopbackAddress) {
            return addr.hostAddress
          }
        }
      }
    } catch (_: Exception) {
    }
    return null
  }

  fun isNonLanName(name: String): Boolean {
    val n = name.lowercase()
    return n.startsWith("tun") ||
      n.startsWith("ppp") ||
      n.startsWith("rmnet") ||
      n.startsWith("ccmni") ||
      n.startsWith("dummy") ||
      n.startsWith("ipsec") ||
      n.startsWith("wg") ||
      n.contains("vpn")
  }
}
