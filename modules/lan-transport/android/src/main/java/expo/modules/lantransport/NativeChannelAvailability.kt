package expo.modules.lantransport

import android.content.Context

/** Shared native liveness policy used by directories and sharing recipients. */
object NativeChannelAvailability {
  fun groupOnline(context: Context, groupType: String, boundLanHint: String?): Boolean {
    if (groupType !in setOf("lan_bound", "lan_unbound")) return false
    val wifiAvailable = LanWifiNetwork.isLanWifiAvailable(context)
    val ipv4 = if (wifiAvailable) LanWifiNetwork.wifiIpv4(context) else null
    val validLanIp = !ipv4.isNullOrBlank() && ipv4 != "0.0.0.0" && !ipv4.startsWith("10.10.")
    val discoveryRunning = NativeDiscoverySnapshot.isRunning()
    val boundCompatible = groupType != "lan_bound" ||
      LanWifiNetwork.lanBoundHintsCompatible(boundLanHint, LanWifiNetwork.currentLanBoundHint(context))
    return policyAllowsGroup(groupType, wifiAvailable, validLanIp, discoveryRunning, boundCompatible)
  }

  internal fun policyAllowsGroup(
    groupType: String,
    wifiAvailable: Boolean,
    validLanIp: Boolean,
    discoveryRunning: Boolean,
    boundCompatible: Boolean,
  ): Boolean = groupType in setOf("lan_bound", "lan_unbound") && wifiAvailable && validLanIp &&
    discoveryRunning && (groupType != "lan_bound" || boundCompatible)
}
