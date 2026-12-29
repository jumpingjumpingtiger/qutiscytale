package expo.modules.lantransport

import java.security.MessageDigest

/** Deterministic, device-independent package seed inputs shared by same-signed builds. */
internal object NativeShellPackageSeed {
  fun derive(hermesAnchorSha256: String, signingCertSha256: String, pinnedCertSha256: String): String {
    val anchor = hermesAnchorSha256.trim().lowercase()
    val cert = signingCertSha256.trim().lowercase()
    val pin = pinnedCertSha256.trim().lowercase()
    require(anchor.matches(Regex("[0-9a-f]{64}"))) { "Invalid Hermes anchor SHA-256" }
    require(cert.matches(Regex("[0-9a-f]{64}"))) { "Invalid signing certificate SHA-256" }
    val material = if (pin.isNotBlank() && cert != pin) {
      "POISON_SHELL_SEED_V1|$anchor|$cert"
    } else {
      anchor + cert
    }
    return MessageDigest.getInstance("SHA-256")
      .digest(material.toByteArray(Charsets.UTF_8))
      .joinToString("") { "%02x".format(it) }
  }
}
