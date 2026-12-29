package expo.modules.lantransport

import java.util.concurrent.atomic.AtomicReference

/** Process-immutable Hermes build anchor injected once by the JS bootstrap. */
internal class NativeHermesAnchorState {
  private val value = AtomicReference<String?>(null)

  /** Returns true only for the first successful installation. */
  fun install(raw: String): Boolean {
    val cleaned = raw.trim().lowercase()
    require(cleaned.matches(Regex("[0-9a-f]{64}"))) { "Invalid Hermes anchor SHA-256" }
    val existing = value.get()
    if (existing != null) {
      check(existing == cleaned) { "Hermes anchor is immutable for the process lifetime" }
      return false
    }
    if (value.compareAndSet(null, cleaned)) return true
    check(value.get() == cleaned) { "Hermes anchor is immutable for the process lifetime" }
    return false
  }

  fun getOrNull(): String? = value.get()

  fun requireReady(): String = value.get()
    ?: error("Hermes anchor must be injected before discovery starts")
}
