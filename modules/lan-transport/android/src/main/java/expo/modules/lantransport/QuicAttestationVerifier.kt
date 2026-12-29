package expo.modules.lantransport

import android.util.Log
import org.bouncycastle.asn1.ASN1Encodable
import org.bouncycastle.asn1.ASN1Enumerated
import org.bouncycastle.asn1.ASN1InputStream
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1OctetString
import org.bouncycastle.asn1.ASN1Sequence
import org.bouncycastle.asn1.ASN1Set
import org.bouncycastle.asn1.ASN1TaggedObject
import org.bouncycastle.asn1.DEROctetString
import java.nio.ByteBuffer
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap

/**
 * agent.30 — offline verify of Android Key Attestation chains for QUIC peers.
 */
object QuicAttestationVerifier {
  private const val TAG = "QuicAttestVerify"
  private const val ATTESTATION_OID = "1.3.6.1.4.1.11129.2.1.17"
  private const val TAG_ATTESTATION_APPLICATION_ID = 709
  private const val CHALLENGE_WINDOW_MS = 8L * 60L * 60L * 1000L

  /** Official app id — must match attestationApplicationId package infos. */
  const val EXPECTED_PACKAGE = "com.qutiscytale.app"

  /**
   * Empty = debug / local builds: require package name only.
   * Production: set to Play App Signing cert SHA-256 hex (same as LanShell pin).
   */
  @Volatile
  var expectedSigningCertSha256Hex: String = ""

  /**
   * When true, accept legacy agent.27 software self-signed leaf (CN=LanLocalChat-QUIC)
   * if the chain does not anchor to Google HW roots. Transitional / emulator.
   */
  @Volatile
  var allowSoftwareQuicCert: Boolean = true

  enum class Trust {
    ATTESTED,
    SOFTWARE_FALLBACK,
    REJECTED,
  }

  data class Result(
    val trust: Trust,
    val reason: String,
    val packageNames: List<String> = emptyList(),
    val signingDigestsHex: List<String> = emptyList(),
    val challengeTsMs: Long? = null,
    val attestationSecurityLevel: Int? = null,
  )

  private val replayCache = ConcurrentHashMap<String, Long>()

  fun verifyPeerChain(
    chain: List<X509Certificate>,
    expectedLeafFpHex: String,
    expectedPackageName: String = EXPECTED_PACKAGE,
    remoteHost: String? = null,
    nowMs: Long = System.currentTimeMillis(),
    strictHardware: Boolean = false,
  ): Result {
    if (chain.isEmpty()) {
      return Result(Trust.REJECTED, "empty_chain")
    }
    val leaf = chain[0]
    val leafFp = QuicCertMaterial.fingerprintOf(leaf.encoded)
    if (strictHardware) {
      if (!expectedSigningCertSha256Hex.trim().matches(Regex("[0-9a-fA-F]{64}"))) {
        return Result(Trust.REJECTED, "signing_pin_required")
      }
      // Only the attested leaf may be used as the proof-of-possession key.
      if (chain.size < 2 || leaf.getExtensionValue(ATTESTATION_OID) == null ||
        chain.drop(1).any { it.getExtensionValue(ATTESTATION_OID) != null }) {
        return Result(Trust.REJECTED, "attestation_not_bound_to_leaf")
      }
      if (runCatching {
          chain.forEach { it.checkValidity(java.util.Date(nowMs)) }
          require(chain.drop(1).all { it.basicConstraints >= 0 })
        }.isFailure) return Result(Trust.REJECTED, "invalid_certificate_constraints")
    }
    if (leafFp != expectedLeafFpHex.lowercase()) {
      return Result(Trust.REJECTED, "fp_mismatch")
    }

    val hasAttestationExt =
      chain.any { c ->
        try {
          c.getExtensionValue(ATTESTATION_OID) != null
        } catch (_: Exception) {
          false
        }
      }

    if (!hasAttestationExt) {
      return if (!strictHardware && allowSoftwareQuicCert && looksLikeSoftwareSelfSigned(leaf)) {
        noteReplay(leafFp, remoteHost, nowMs)
        Result(Trust.SOFTWARE_FALLBACK, "software_self_signed")
      } else {
        Result(Trust.REJECTED, "no_attestation_extension")
      }
    }

    if (!chainAnchorsToGoogleRoot(chain)) {
      return if (!strictHardware && allowSoftwareQuicCert) {
        noteReplay(leafFp, remoteHost, nowMs)
        Result(Trust.SOFTWARE_FALLBACK, "root_not_google")
      } else {
        Result(Trust.REJECTED, "root_not_google")
      }
    }

    if (!verifyLinkSignatures(chain)) {
      return Result(Trust.REJECTED, "chain_signature_invalid")
    }

    val desc =
      parseKeyDescription(chain)
        ?: return Result(Trust.REJECTED, "attestation_parse_failed")

    val challengeTs = decodeChallengeTs(desc.attestationChallenge)
    if (challengeTs == null) {
      return Result(Trust.REJECTED, "challenge_malformed")
    }
    val skew = kotlin.math.abs(nowMs - challengeTs)
    // The per-connection proof supplies freshness for the strict handshake.
    // The certificate's creation time is not a per-connection challenge.
    if (strictHardware && (challengeTs > nowMs + 300_000L || nowMs - challengeTs > 30L * 86_400_000L)) {
      return Result(Trust.REJECTED, "attestation_age_out_of_range")
    }
    if (!strictHardware && skew > CHALLENGE_WINDOW_MS) {
      return Result(Trust.REJECTED, "challenge_stale skewMs=$skew")
    }

    // SecurityLevel: 0=Software 1=TEE 2=StrongBox — reject pure software attestation.
    if (desc.attestationSecurityLevel !in 1..2) {
      return if (!strictHardware && allowSoftwareQuicCert) {
        Result(Trust.SOFTWARE_FALLBACK, "attestation_security_software")
      } else {
        Result(Trust.REJECTED, "attestation_security_software")
      }
    }
    if (strictHardware && desc.keySecurityLevel !in 1..2) {
      return Result(Trust.REJECTED, "key_security_software")
    }

    if (!desc.packageNames.contains(expectedPackageName)) {
      return Result(
        Trust.REJECTED,
        "package_mismatch got=${desc.packageNames.joinToString()}",
        packageNames = desc.packageNames,
        signingDigestsHex = desc.signingDigestsHex,
        challengeTsMs = challengeTs,
        attestationSecurityLevel = desc.attestationSecurityLevel,
      )
    }

    val pinned = expectedSigningCertSha256Hex.trim().lowercase()
    if (pinned.isNotBlank()) {
      val ok = desc.signingDigestsHex.any { it.equals(pinned, ignoreCase = true) }
      if (!ok) {
        return Result(
          Trust.REJECTED,
          "signing_digest_mismatch",
          packageNames = desc.packageNames,
          signingDigestsHex = desc.signingDigestsHex,
          challengeTsMs = challengeTs,
          attestationSecurityLevel = desc.attestationSecurityLevel,
        )
      }
    }

    if (isReplaySuspicious(leafFp, remoteHost, nowMs)) {
      return Result(Trust.REJECTED, "replay_suspicious")
    }
    noteReplay(leafFp, remoteHost, nowMs)

    return Result(
      Trust.ATTESTED,
      "ok",
      packageNames = desc.packageNames,
      signingDigestsHex = desc.signingDigestsHex,
      challengeTsMs = challengeTs,
      attestationSecurityLevel = desc.attestationSecurityLevel,
    )
  }

  private fun looksLikeSoftwareSelfSigned(leaf: X509Certificate): Boolean {
    val cn = leaf.subjectX500Principal.name
    return cn.contains("LanLocalChat-QUIC", ignoreCase = true)
  }

  private fun chainAnchorsToGoogleRoot(chain: List<X509Certificate>): Boolean {
    val root = chain.lastOrNull() ?: return false
    val rootPub = root.publicKey.encoded
    return QuicAttestationRoots.roots.any { r ->
      r.publicKey.encoded.contentEquals(rootPub) ||
        try {
          root.verify(r.publicKey)
          true
        } catch (_: Exception) {
          false
        }
    }
  }

  private fun verifyLinkSignatures(chain: List<X509Certificate>): Boolean {
    try {
      for (i in 0 until chain.size - 1) {
        chain[i].verify(chain[i + 1].publicKey)
      }
      // Root is self-signed or verified against embedded anchors above.
      val root = chain.last()
      val anchored =
        QuicAttestationRoots.roots.any { r ->
          try {
            root.verify(r.publicKey)
            true
          } catch (_: Exception) {
            r.publicKey.encoded.contentEquals(root.publicKey.encoded)
          }
        }
      if (!anchored) {
        // Root may be the Google root itself (equal to anchor).
        return QuicAttestationRoots.roots.any {
          it.encoded.contentEquals(root.encoded) ||
            it.publicKey.encoded.contentEquals(root.publicKey.encoded)
        }
      }
      return true
    } catch (e: Exception) {
      Log.w(TAG, "chain verify: ${e.message}")
      return false
    }
  }

  private data class KeyDesc(
    val attestationChallenge: ByteArray,
    val attestationSecurityLevel: Int,
    val keySecurityLevel: Int,
    val packageNames: List<String>,
    val signingDigestsHex: List<String>,
  )

  private fun parseKeyDescription(chain: List<X509Certificate>): KeyDesc? {
    // First occurrence of the extension in the chain (nearest to leaf) is the only trusted one.
    for (cert in chain) {
      val ext = cert.getExtensionValue(ATTESTATION_OID) ?: continue
      return try {
        parseKeyDescriptionBytes(ext)
      } catch (e: Exception) {
        Log.w(TAG, "parse attestation: ${e.message}")
        null
      }
    }
    return null
  }

  private fun parseKeyDescriptionBytes(extensionValue: ByteArray): KeyDesc {
    // Extension value is OCTET STRING wrapping the KeyDescription SEQUENCE.
    ASN1InputStream(extensionValue).use { outer ->
      val oct = outer.readObject() as ASN1OctetString
      ASN1InputStream(oct.octets).use { inner ->
        val seq = ASN1Sequence.getInstance(inner.readObject())
        // KeyDescription: version, attSecLevel (ENUMERATED), kmVersion, kmSecLevel, challenge, ...
        val attSecLevel = asn1IntValue(seq.getObjectAt(1))
        val keySecLevel = asn1IntValue(seq.getObjectAt(3))
        val challenge = ASN1OctetString.getInstance(seq.getObjectAt(4)).octets
        val softwareEnforced = ASN1Sequence.getInstance(seq.getObjectAt(6))
        val teeEnforced = ASN1Sequence.getInstance(seq.getObjectAt(7))
        val appId =
          findTaggedOctets(softwareEnforced, TAG_ATTESTATION_APPLICATION_ID)
            ?: findTaggedOctets(teeEnforced, TAG_ATTESTATION_APPLICATION_ID)
            ?: ByteArray(0)
        val (packages, digests) = parseAttestationApplicationId(appId)
        return KeyDesc(
          attestationChallenge = challenge,
          attestationSecurityLevel = attSecLevel,
          keySecurityLevel = keySecLevel,
          packageNames = packages,
          signingDigestsHex = digests,
        )
      }
    }
  }

  private fun findTaggedOctets(authList: ASN1Sequence, tagNo: Int): ByteArray? {
    for (i in 0 until authList.size()) {
      val enc = authList.getObjectAt(i)
      val tagged =
        when (enc) {
          is ASN1TaggedObject -> enc
          else -> continue
        }
      if (tagged.tagNo != tagNo) continue
      val obj = tagged.baseObject ?: tagged.explicitBaseObject
      return when (obj) {
        is ASN1OctetString -> obj.octets
        is DEROctetString -> obj.octets
        else -> {
          try {
            ASN1OctetString.getInstance(obj).octets
          } catch (_: Exception) {
            null
          }
        }
      }
    }
    return null
  }

  private fun parseAttestationApplicationId(raw: ByteArray): Pair<List<String>, List<String>> {
    if (raw.isEmpty()) return emptyList<String>() to emptyList()
    ASN1InputStream(raw).use { ais ->
      val seq = ASN1Sequence.getInstance(ais.readObject())
      val packages = mutableListOf<String>()
      val digests = mutableListOf<String>()
      if (seq.size() > 0) {
        val pkgSet = ASN1Set.getInstance(seq.getObjectAt(0))
        for (enc in pkgSet) {
          val info = ASN1Sequence.getInstance(enc as ASN1Encodable)
          val nameOct = ASN1OctetString.getInstance(info.getObjectAt(0)).octets
          packages.add(String(nameOct, Charsets.UTF_8))
        }
      }
      if (seq.size() > 1) {
        val digSet = ASN1Set.getInstance(seq.getObjectAt(1))
        for (enc in digSet) {
          val d = ASN1OctetString.getInstance(enc as ASN1Encodable).octets
          digests.add(d.joinToString("") { b -> "%02x".format(b) })
        }
      }
      return packages to digests
    }
  }

  fun encodeChallengeTs(tsMs: Long): ByteArray =
    ByteBuffer.allocate(8).putLong(tsMs).array()

  fun decodeChallengeTs(challenge: ByteArray): Long? {
    if (challenge.size == 8) {
      return ByteBuffer.wrap(challenge).long
    }
    // Also accept ASCII decimal millis (some older samples).
    val asText = runCatching { String(challenge, Charsets.UTF_8).trim() }.getOrNull()
    return asText?.toLongOrNull()
  }

  /** KeyDescription fields use INTEGER or ENUMERATED depending on slot. */
  private fun asn1IntValue(enc: ASN1Encodable): Int {
    return when (enc) {
      is ASN1Integer -> enc.value.toInt()
      is ASN1Enumerated -> enc.value.toInt()
      else -> {
        try {
          ASN1Enumerated.getInstance(enc).value.toInt()
        } catch (_: Exception) {
          ASN1Integer.getInstance(enc).value.toInt()
        }
      }
    }
  }

  private fun noteReplay(leafFp: String, host: String?, nowMs: Long) {
    val key = "${host ?: "?"}|$leafFp"
    replayCache[key] = nowMs
    if (replayCache.size > 256) {
      val cutoff = nowMs - CHALLENGE_WINDOW_MS
      replayCache.entries.removeIf { it.value < cutoff }
    }
  }

  private fun isReplaySuspicious(leafFp: String, host: String?, nowMs: Long): Boolean {
    if (host.isNullOrBlank()) return false
    // Same cert fingerprint appearing from a different host within a short window.
    val recent =
      replayCache.entries.filter {
        it.key.endsWith("|$leafFp") && nowMs - it.value < 60_000L
      }
    return recent.any { !it.key.startsWith("$host|") }
  }
}
