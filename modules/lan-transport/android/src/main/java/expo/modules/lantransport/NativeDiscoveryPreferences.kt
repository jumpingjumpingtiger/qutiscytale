package expo.modules.lantransport

import android.content.Context
import org.json.JSONObject

/** Persists discovery consent independently of React providers. A stored false is not an absent value. */
internal class NativeDiscoveryPreferences(private val read: (String) -> String?, private val write: (String, String) -> Unit) {
  companion object {
    fun create(context: Context): NativeDiscoveryPreferences {
      val vault = NativeSessionVault(context)
      return NativeDiscoveryPreferences(vault::read, vault::write)
    }
  }
  private fun id(key: String): String {
    require(key in setOf("bssid", "autoDiscovery", "onboarding")) { "Unknown discovery preference" }
    return "discovery-preference-v1:$key"
  }
  @Synchronized fun load(key: String, legacy: String?): Boolean {
    val id = id(key)
    val raw = read(id)
    if (raw == null) {
      val enabled = legacy == "1"
      save(key, enabled)
      return enabled
    }
    val state = JSONObject(raw)
    require(state.getInt("version") == 1 && state.get("enabled") is Boolean) { "Invalid discovery preference" }
    return state.getBoolean("enabled")
  }
  @Synchronized fun save(key: String, enabled: Boolean) {
    write(id(key), JSONObject().put("version", 1).put("enabled", enabled).toString())
  }
}
