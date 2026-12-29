package expo.modules.lantransport

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import java.util.concurrent.atomic.AtomicReference

/**
 * agent.30 — QUIC TLS identity material.
 *
 * Prefer AndroidKeyStore EC key with hardware Key Attestation (challenge = BE millis).
 * Falls back to in-process self-signed cert when HW attestation is unavailable
 * (emulator / no GMS / OEM gaps) — see [QuicAttestationVerifier.allowSoftwareQuicCert].
 */
object QuicCertMaterial {
  private const val TAG = "QuicCertMaterial"
  const val KEYSTORE_ALIAS = "llchat-quic-attest-v1"
  private const val ANDROID_KEYSTORE = "AndroidKeyStore"

  data class Material(
    val privateKey: PrivateKey,
    /** Leaf used for TLS + UDP fingerprint. */
    val certificate: X509Certificate,
    /** Full chain leaf→…→root (attested) or single self-signed (fallback). */
    val certificateChain: Array<X509Certificate>,
    /** Lowercase hex SHA-256 of DER leaf certificate (pin against UDP probe). */
    val fingerprintSha256Hex: String,
    val attested: Boolean,
    val challengeTsMs: Long,
    /** When true, private key lives in AndroidKeyStore under [KEYSTORE_ALIAS]. */
    val androidKeyStore: Boolean,
  ) {
    /** Compat for older call sites expecting KeyPair. */
    val keyPair: KeyPair
      get() = KeyPair(certificate.publicKey, privateKey)
  }

  private val holder = AtomicReference<Material?>(null)

  fun current(): Material {
    holder.get()?.let { return it }
    synchronized(this) {
      holder.get()?.let { return it }
      val minted = mintPreferAttested()
      holder.set(minted)
      return minted
    }
  }

  /** Test / process restart within same JVM — normally unused. */
  fun clearForTests() {
    holder.set(null)
    try {
      val ks = KeyStore.getInstance(ANDROID_KEYSTORE)
      ks.load(null)
      if (ks.containsAlias(KEYSTORE_ALIAS)) {
        ks.deleteEntry(KEYSTORE_ALIAS)
      }
    } catch (_: Exception) {
      // ignore
    }
  }

  fun fingerprintOf(certDer: ByteArray): String {
    val dig = MessageDigest.getInstance("SHA-256").digest(certDer)
    return dig.joinToString("") { b -> "%02x".format(b) }
  }

  private fun mintPreferAttested(): Material {
    return try {
      mintAttested()
    } catch (e: Exception) {
      Log.w(TAG, "attested mint failed, software fallback: ${e.message}")
      mintSoftware()
    }
  }

  private fun mintAttested(): Material {
    val ks = KeyStore.getInstance(ANDROID_KEYSTORE)
    ks.load(null)
    if (ks.containsAlias(KEYSTORE_ALIAS)) {
      ks.deleteEntry(KEYSTORE_ALIAS)
    }

    val challengeTs = System.currentTimeMillis()
    val challenge = QuicAttestationVerifier.encodeChallengeTs(challengeTs)

    val purposes = KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
    val builder =
      KeyGenParameterSpec.Builder(KEYSTORE_ALIAS, purposes)
        .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
        .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_NONE)
        .setAttestationChallenge(challenge)

    val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE)
    kpg.initialize(builder.build())
    kpg.generateKeyPair()

    val chainRaw =
      ks.getCertificateChain(KEYSTORE_ALIAS)
        ?: throw IllegalStateException("attestation chain missing after generate")
    val chain =
      chainRaw.map { it as X509Certificate }.toTypedArray()
    if (chain.isEmpty()) throw IllegalStateException("empty attestation chain")

    val leaf = chain[0]
    // Ensure the attestation extension is present somewhere in the chain.
    val oid = "1.3.6.1.4.1.11129.2.1.17"
    val hasExt = chain.any { c -> c.getExtensionValue(oid) != null }
    if (!hasExt) {
      throw IllegalStateException("generated key has no attestation extension")
    }

    val privateKey =
      ks.getKey(KEYSTORE_ALIAS, null) as? PrivateKey
        ?: throw IllegalStateException("AndroidKeyStore private key missing")

    val fp = fingerprintOf(leaf.encoded)
    Log.i(
      TAG,
      "minted ATTESTED QUIC cert fp=${fp.take(16)}… chainLen=${chain.size} challengeTs=$challengeTs",
    )
    Log.i(
      "LLCHAT_DIAG",
      "[crypto/quic-cert] mode=ATTESTED aks=true secLevelHint=TEE_or_StrongBox fp=${fp.take(12)} chainLen=${chain.size}",
    )
    return Material(
      privateKey = privateKey,
      certificate = leaf,
      certificateChain = chain,
      fingerprintSha256Hex = fp,
      attested = true,
      challengeTsMs = challengeTs,
      androidKeyStore = true,
    )
  }

  private fun mintSoftware(): Material {
    val kpg = KeyPairGenerator.getInstance("EC")
    kpg.initialize(256, SecureRandom())
    val kp = kpg.generateKeyPair()
    val now = System.currentTimeMillis()
    val notBefore = Date(now - 60_000L)
    val notAfter = Date(now + 365L * 24 * 60 * 60 * 1000)
    val subject = X500Name("CN=LanLocalChat-QUIC")
    val serial = BigInteger(160, SecureRandom())
    val builder =
      JcaX509v3CertificateBuilder(subject, serial, notBefore, notAfter, subject, kp.public)
    val signer = JcaContentSignerBuilder("SHA256withECDSA").build(kp.private)
    val holderCert = builder.build(signer)
    val cert = JcaX509CertificateConverter().getCertificate(holderCert)
    val fp = fingerprintOf(cert.encoded)
    Log.i(TAG, "minted SOFTWARE QUIC cert fp=${fp.take(16)}…")
    Log.i(
      "LLCHAT_DIAG",
      "[crypto/quic-cert] mode=SOFTWARE aks=false secLevelHint=none fp=${fp.take(12)}",
    )
    return Material(
      privateKey = kp.private,
      certificate = cert,
      certificateChain = arrayOf(cert),
      fingerprintSha256Hex = fp,
      attested = false,
      challengeTsMs = now,
      androidKeyStore = false,
    )
  }
}
