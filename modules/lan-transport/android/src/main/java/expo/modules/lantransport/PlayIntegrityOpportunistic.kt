package expo.modules.lantransport

import android.content.Context
import android.util.Log
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.play.core.integrity.IntegrityManagerFactory
import com.google.android.play.core.integrity.IntegrityTokenRequest
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicReference

/**
 * agent.30 Phase B — opportunistic Play Integrity.
 *
 * unavailable (no GMS / offline / no project / no decode) → do not raise bar (TEE-only).
 * pass / fail only when a token is obtained AND decoded (optional HTTP decode URL).
 */
object PlayIntegrityOpportunistic {
  private const val TAG = "PlayIntegrityOpp"

  enum class State {
    UNAVAILABLE,
    PASS,
    FAIL,
  }

  data class Snapshot(
    val state: State,
    val reason: String,
    val checkedAtMs: Long,
  )

  private val latest = AtomicReference(
    Snapshot(State.UNAVAILABLE, "not_checked", 0L),
  )

  /** Google Cloud project number for Integrity Standard API. 0 = disabled. */
  @Volatile
  var cloudProjectNumber: Long = 0L

  /**
   * Optional HTTPS endpoint that accepts POST {"token":"..."} and returns
   * {"ok":true|false,"verdict":"..."}. Empty = cannot decode → treat as unavailable.
   */
  @Volatile
  var decodeUrl: String = ""

  /** When true and state==FAIL, callers may refuse new LAN sessions. Default false (warn only). */
  @Volatile
  var rejectOnFail: Boolean = false

  fun snapshot(): Snapshot = latest.get()

  fun shouldRaiseBar(): Boolean = latest.get().state == State.PASS

  fun shouldBlockLan(): Boolean =
    rejectOnFail && latest.get().state == State.FAIL

  /**
   * Best-effort refresh. Never throws to callers — always updates [latest].
   */
  fun refresh(context: Context, nonce: String): Snapshot {
    val now = System.currentTimeMillis()
    fun set(state: State, reason: String): Snapshot {
      val s = Snapshot(state, reason, now)
      latest.set(s)
      Log.i(TAG, "integrity $state reason=$reason")
      return s
    }

    if (cloudProjectNumber <= 0L) {
      return set(State.UNAVAILABLE, "no_cloud_project")
    }

    val gms =
      GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context)
    if (gms != ConnectionResult.SUCCESS) {
      return set(State.UNAVAILABLE, "no_gms code=$gms")
    }

    return try {
      val manager = IntegrityManagerFactory.create(context)
      val request =
        IntegrityTokenRequest.builder()
          .setNonce(nonce)
          .setCloudProjectNumber(cloudProjectNumber)
          .build()
      val task = manager.requestIntegrityToken(request)
      // Block briefly on the IO thread that called us (AsyncFunction).
      val tokenResponse = com.google.android.gms.tasks.Tasks.await(task)
      val token = tokenResponse.token()
      if (token.isNullOrBlank()) {
        return set(State.UNAVAILABLE, "empty_token")
      }
      val url = decodeUrl.trim()
      if (url.isEmpty()) {
        // Token obtained but no decode path — cannot raise bar cryptographically.
        return set(State.UNAVAILABLE, "token_ok_no_decode")
      }
      decodeRemote(url, token, nonce)?.let { return set(it.first, it.second) }
      set(State.UNAVAILABLE, "decode_failed")
    } catch (e: Exception) {
      set(State.UNAVAILABLE, "request_failed:${e.javaClass.simpleName}:${e.message?.take(80)}")
    }
  }

  private fun decodeRemote(url: String, token: String, nonce: String): Pair<State, String>? {
    return try {
      val conn = (URL(url).openConnection() as HttpURLConnection).apply {
        requestMethod = "POST"
        connectTimeout = 8_000
        readTimeout = 8_000
        doOutput = true
        setRequestProperty("Content-Type", "application/json")
      }
      val body =
        JSONObject()
          .put("token", token)
          .put("nonce", nonce)
          .toString()
      conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
      val code = conn.responseCode
      val text =
        (if (code in 200..299) conn.inputStream else conn.errorStream)
          ?.bufferedReader()
          ?.use { it.readText() }
          .orEmpty()
      if (code !in 200..299) {
        return State.UNAVAILABLE to "decode_http_$code"
      }
      val json = JSONObject(text)
      val ok = json.optBoolean("ok", false)
      val verdict = json.optString("verdict", if (ok) "pass" else "fail")
      if (ok) State.PASS to verdict else State.FAIL to verdict
    } catch (e: Exception) {
      Log.w(TAG, "decode: ${e.message}")
      null
    }
  }
}
