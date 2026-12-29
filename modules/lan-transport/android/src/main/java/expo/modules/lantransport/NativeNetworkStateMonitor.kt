package expo.modules.lantransport

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.LinkProperties
import android.net.NetworkRequest
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/** Native connectivity observer; consumers receive only a UI refresh signal. */
internal class NativeNetworkStateMonitor(
  context: Context,
  private val onChanged: (Boolean) -> Unit,
  private val onLanChanged: (Boolean) -> Unit,
) {
  private val app = context.applicationContext
  private var lanKey: String? = null
  private val connectivity = context.applicationContext
    .getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
  private val closed = AtomicBoolean(false)
  private val callback = object : ConnectivityManager.NetworkCallback() {
    override fun onAvailable(network: Network) = publish()
    override fun onLost(network: Network) = publish()
    override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = publish()
    override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = publish()
  }
  private val request = NetworkRequest.Builder()
    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
    .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
    .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
    .build()

  init {
    try {
      // Observe non-default Wi-Fi too: a device may keep cellular as its
      // internet default while using Wi-Fi solely for local LAN traffic.
      connectivity?.registerNetworkCallback(request, callback)
      publish()
    } catch (error: Exception) {
      Log.w(TAG, "Could not register native network callback", error)
    }
  }

  @Synchronized private fun publish() {
    if (closed.get()) return
    val connected = connectivity?.activeNetwork?.let { network ->
      connectivity.getNetworkCapabilities(network)?.let { capabilities ->
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
          capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
          capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
      }
    } ?: false
    onChanged(connected)
    val wifi = if (LanWifiNetwork.isLanWifiAvailable(app)) LanWifiNetwork.wifiNetwork(app) else null
    val ip = if (wifi != null) LanWifiNetwork.wifiIpv4(app) else null
    val nextLanKey = if (wifi != null && !ip.isNullOrBlank() && ip != "0.0.0.0")
      "${wifi.networkHandle}:$ip" else null
    if (nextLanKey != lanKey) {
      lanKey = nextLanKey
      onLanChanged(nextLanKey != null)
    }
  }

  fun close() {
    if (!closed.compareAndSet(false, true)) return
    runCatching { connectivity?.unregisterNetworkCallback(callback) }
  }

  private companion object { const val TAG = "NativeNetworkState" }
}
