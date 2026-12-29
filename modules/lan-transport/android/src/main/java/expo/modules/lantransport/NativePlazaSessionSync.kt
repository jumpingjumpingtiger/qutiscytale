package expo.modules.lantransport

import android.content.Context
import expo.modules.kotlin.modules.ModuleDefinitionBuilder

internal data class PlazaSyncState(
  val owner: String?,
  val enabled: Boolean,
  val ids: List<String>,
  val advertMetadata: String,
)

internal fun isPlazaSessionConfigured(owner: String?, transportOwner: String?, directoryMonitoring: Boolean): Boolean =
  !owner.isNullOrBlank() && owner == transportOwner && directoryMonitoring

/** Keep Plaza lifecycle commands out of LanTransportModule.definition's JVM method. */
internal fun ModuleDefinitionBuilder.registerNativePlazaSessionSync(
  contextForCall: () -> Context,
  readState: (Context) -> PlazaSyncState,
  writeEnabled: (Context, Boolean) -> PlazaSyncState,
  readProjection: (Context) -> Map<String, Any?>,
  sync: (PlazaSyncState, Long?) -> Boolean,
) {
  AsyncFunction("syncPlazasFromLocalState") { generationValue: Double? ->
    val state = readState(contextForCall())
    val configured = sync(state, generationValue?.toLong())
    mapOf("ownerIdentityId" to state.owner, "enabled" to state.enabled, "configured" to configured)
  }
  AsyncFunction("getPlazaSessionState") {
    readProjection(contextForCall())
  }
  AsyncFunction("setPlazaUdpEnabled") { enabled: Boolean, generationValue: Double? ->
    val state = writeEnabled(contextForCall(), enabled)
    val configured = sync(state, generationValue?.toLong())
    mapOf("ownerIdentityId" to state.owner, "enabled" to state.enabled, "configured" to configured)
  }
}
