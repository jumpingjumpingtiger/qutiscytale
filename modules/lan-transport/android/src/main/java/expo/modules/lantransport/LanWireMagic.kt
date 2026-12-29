package expo.modules.lantransport

import android.content.Context

/**
 * UDP discovery bodies: opaque binary shell magic[5] || AES-GCM
 * (camouflage as typical app traffic). QUIC app frames do not use this path —
 * only [LanUdpBeacon] seal/open goes through magic filtering.
 */
object LanWireMagic {
  @Volatile
  private var appContext: Context? = null

  @Volatile
  private var appVer: String = "1.0.0"

  fun bind(context: Context, version: String) {
    appContext = context.applicationContext
    appVer = version
  }

  fun sealPayloadBytes(plainUtf8: String): ByteArray {
    val ctx = appContext ?: error("LAN shell context must be bound before sealing")
    LanShell.requireHermesAnchorReady()
    return LanShell.sealBytes(ctx, appVer, plainUtf8)
  }

  fun openPayloadBytes(wire: ByteArray): String? {
    val ctx = appContext ?: return null
    if (runCatching { LanShell.requireHermesAnchorReady() }.isFailure) return null
    val result = LanShell.openBytes(ctx, appVer, wire)
    if (result["ok"] != true) {
      // Expected foreign / stale multicast frames are normal on a LAN; logging
      // each one can itself stall the process under beacon traffic.
      return null
    }
    val envelope = result["envelope"] as? String ?: return null
    return envelope
  }
}
