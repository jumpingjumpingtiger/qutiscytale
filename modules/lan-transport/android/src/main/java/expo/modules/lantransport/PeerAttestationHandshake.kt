package expo.modules.lantransport

import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64

/**
 * Mutual proof over the control stream before a QUIC session is published.
 * The server certificate fingerprint is obtained from the actual TLS connection
 * by the dialer and from the listener's installed TLS material by the accepter.
 * No fingerprint supplied by the peer is trusted as a channel binding.
 */
internal object PeerAttestationHandshake {
  private const val VERSION = "qutis-peer-attestation-v1"
  private val random = SecureRandom()
  private val hex64 = Regex("[0-9a-f]{64}")
  private const val MAX_CERTS = 8
  private const val MAX_CERT_BYTES = 16 * 1024

  private fun nonce() = ByteArray(32).also(random::nextBytes).joinToString("") { "%02x".format(it.toInt() and 255) }

  internal fun transcript(role: String, clientNonce: String, serverNonce: String, clientFp: String, serverFp: String): ByteArray {
    require(role == "client" || role == "server")
    require(listOf(clientNonce, serverNonce, clientFp, serverFp).all { hex64.matches(it) })
    return listOf(VERSION, role, clientNonce, serverNonce, clientFp, serverFp).joinToString("|").toByteArray(Charsets.UTF_8)
  }

  private fun sign(key: PrivateKey, bytes: ByteArray): String {
    val signature = Signature.getInstance("SHA256withECDSA")
    signature.initSign(key)
    signature.update(bytes)
    return Base64.getEncoder().encodeToString(signature.sign())
  }

  internal fun verifySignature(cert: X509Certificate, bytes: ByteArray, encoded: String): Boolean = runCatching {
    require(encoded.length <= 256)
    val signature = Signature.getInstance("SHA256withECDSA")
    signature.initVerify(cert.publicKey)
    signature.update(bytes)
    signature.verify(Base64.getDecoder().decode(encoded))
  }.getOrDefault(false)

  private fun chainJson(chain: Array<X509Certificate>): JSONArray = JSONArray().apply {
    require(chain.size in 2..MAX_CERTS)
    chain.forEach { put(Base64.getEncoder().encodeToString(it.encoded)) }
  }

  private fun verifyChain(frame: JSONObject, expectedPackage: String, expectedServerFp: String? = null): X509Certificate {
    val entries = frame.getJSONArray("chain")
    require(entries.length() in 2..MAX_CERTS)
    val factory = CertificateFactory.getInstance("X.509")
    val chain = (0 until entries.length()).map { i ->
      val encoded = entries.getString(i)
      require(encoded.length <= MAX_CERT_BYTES * 2)
      val bytes = Base64.getDecoder().decode(encoded)
      require(bytes.size <= MAX_CERT_BYTES)
      factory.generateCertificate(bytes.inputStream()) as X509Certificate
    }
    val fp = QuicCertMaterial.fingerprintOf(chain.first().encoded)
    require(expectedServerFp == null || fp == expectedServerFp) { "TLS certificate mismatch" }
    val result = QuicAttestationVerifier.verifyPeerChain(
      chain, fp, expectedPackageName = expectedPackage, strictHardware = true
    )
    require(result.trust == QuicAttestationVerifier.Trust.ATTESTED) { "Attestation rejected: ${result.reason}" }
    return chain.first()
  }

  private fun read(input: InputStream, type: String): JSONObject {
    val frame = LanProtocol.readClearJsonFrame(input) ?: error("Attestation connection closed")
    require(frame.optString("type") == type) { "Unexpected attestation frame" }
    return frame.getJSONObject("payload")
  }

  private fun write(output: OutputStream, type: String, payload: JSONObject) =
    LanProtocol.writeClearJsonFrame(output, LanProtocol.envelope(type, payload))

  fun dial(input: InputStream, output: OutputStream, local: QuicCertMaterial.Material, serverTlsFp: String, expectedPackage: String) =
    dialWithVerifier(input, output, local, serverTlsFp, expectedPackage, ::verifyChain)

  internal fun dialWithVerifier(
    input: InputStream, output: OutputStream, local: QuicCertMaterial.Material, serverTlsFp: String,
    expectedPackage: String, verify: (JSONObject, String, String?) -> X509Certificate,
  ) {
    require(local.attested && local.androidKeyStore) { "Hardware key required" }
    val a = nonce()
    write(output, "attest_hello_v1", JSONObject().put("nonce", a).put("chain", chainJson(local.certificateChain)))
    val reply = read(input, "attest_server_v1")
    val b = reply.getString("nonce")
    val server = verify(reply, expectedPackage, serverTlsFp)
    val clientFp = local.fingerprintSha256Hex
    require(verifySignature(server, transcript("server", a, b, clientFp, serverTlsFp), reply.getString("signature"))) {
      "Invalid server proof"
    }
    write(output, "attest_client_v1", JSONObject().put("signature",
      sign(local.privateKey, transcript("client", a, b, clientFp, serverTlsFp))))
    read(input, "attest_ok_v1")
  }

  fun accept(input: InputStream, output: OutputStream, local: QuicCertMaterial.Material, expectedPackage: String) =
    acceptWithVerifier(input, output, local, expectedPackage, ::verifyChain)

  internal fun acceptWithVerifier(
    input: InputStream, output: OutputStream, local: QuicCertMaterial.Material, expectedPackage: String,
    verify: (JSONObject, String, String?) -> X509Certificate,
  ) {
    require(local.attested && local.androidKeyStore) { "Hardware key required" }
    val hello = read(input, "attest_hello_v1")
    val a = hello.getString("nonce")
    val client = verify(hello, expectedPackage, null)
    val clientFp = QuicCertMaterial.fingerprintOf(client.encoded)
    val serverFp = local.fingerprintSha256Hex
    val b = nonce()
    val proof = sign(local.privateKey, transcript("server", a, b, clientFp, serverFp))
    write(output, "attest_server_v1", JSONObject().put("nonce", b)
      .put("chain", chainJson(local.certificateChain)).put("signature", proof))
    val response = read(input, "attest_client_v1")
    require(verifySignature(client, transcript("client", a, b, clientFp, serverFp), response.getString("signature"))) {
      "Invalid client proof"
    }
    write(output, "attest_ok_v1", JSONObject())
  }
}
