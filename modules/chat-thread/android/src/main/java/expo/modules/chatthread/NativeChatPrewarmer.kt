package expo.modules.chatthread

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONObject

/** Progressive local warm-up. Query one thread at a time; decode on the media pool,
 * and yield as soon as an actual Chat opens. No message arrays or posters cross JS.
 */
internal object NativeChatPrewarmer {
  data class Target(val conversation: String, val group: String?, val revision: String)
  private val main = Handler(Looper.getMainLooper())
  private var owner: Any? = null
  private var context: Context? = null
  private var config = JSONObject()
  private var targets = emptyList<Target>()
  private val warmed = linkedSetOf<String>()
  private val attempted = mutableMapOf<String, Long>()
  private val failures = mutableMapOf<String, Int>()
  private const val RETRY_DELAY_MS = 5_000L
  private const val MAX_ATTEMPTS = 3
  @Volatile private var generation = 0
  private val pauseOwners = HashSet<Any>()
  private val paused get() = pauseOwners.isNotEmpty()
  private var busy = false
  private var scheduled = false
  private val task = Runnable { scheduled = false; next() }
  private fun key(target: Target) = "${config.optString("selfIdentityId")}|${target.conversation}|${target.revision}"
  fun start(owner: Any, context: Context, config: JSONObject, targets: List<Target>) {
    // A presence-only snapshot retains the same immutable target list.
    if (this.owner === owner && this.targets === targets && this.config.optString("selfIdentityId") == config.optString("selfIdentityId")) {
      this.config = config
      schedule()
      return
    }
    if (this.owner !== owner || this.config.optString("selfIdentityId") != config.optString("selfIdentityId")) {
      generation++; busy = false; scheduled = false; main.removeCallbacks(task)
    }
    val targetsChanged = this.targets != targets
    this.owner = owner; this.context = context.applicationContext; this.config = config; this.targets = targets
    // Keep bookkeeping for the current revisions, including lists larger than
    // the old fixed cache limit. Removed revisions can be collected immediately.
    val currentKeys = targets.mapTo(HashSet()) { key(it) }
    warmed.retainAll(currentKeys)
    attempted.keys.retainAll(currentKeys)
    failures.keys.retainAll(currentKeys)
    if (targetsChanged && scheduled) {
      main.removeCallbacks(task)
      scheduled = false
    }
    schedule()
  }
  fun stop(owner: Any) {
    if (this.owner !== owner) return
    this.owner = null; generation++; busy = false; scheduled = false; main.removeCallbacks(task)
  }
  fun pause(owner: Any) { pauseOwners.add(owner); generation++; busy = false; scheduled = false; main.removeCallbacks(task) }
  fun resume(owner: Any) { pauseOwners.remove(owner); schedule() }
  private fun schedule(delayMs: Long = 120L) {
    if (paused || busy || scheduled || owner == null) return
    scheduled = true; main.postDelayed(task, delayMs)
  }
  private fun next() {
    if (paused || busy || owner == null) return
    val now = SystemClock.elapsedRealtime()
    val remaining = targets.filter { key(it) !in warmed && (failures[key(it)] ?: 0) < MAX_ATTEMPTS }
    val target = remaining.firstOrNull { now - (attempted[key(it)] ?: Long.MIN_VALUE / 2) >= RETRY_DELAY_MS }
    if (target == null) {
      // Retry transient misses without requiring a list change or a new tap.
      val retryAt = remaining.mapNotNull { attempted[key(it)]?.plus(RETRY_DELAY_MS) }.minOrNull()
      if (retryAt != null) schedule((retryAt - now).coerceAtLeast(120L))
      return
    }
    val id = key(target)
    val ctx = context ?: return
    val token = generation
    val snapshotConfig = JSONObject(config.toString()).put("conversationId", target.conversation)
      .put("groupId", target.group ?: JSONObject.NULL).put("groupMode", target.group != null)
      .put("windowSize", 12).put("warmOnly", true)
    busy = true
    NativeChatSessionStore.executeWarm storage@{
      if (token != generation) return@storage
      val versionBefore = runCatching { NativeChatSessionStore.openingDataVersion(ctx, snapshotConfig) }.getOrNull()
      val snapshot = runCatching { NativeChatSessionStore.load(ctx, snapshotConfig) }.getOrNull()
      if (token != generation) return@storage
      val versionAfter = runCatching { NativeChatSessionStore.openingDataVersion(ctx, snapshotConfig) }.getOrNull()
      if (snapshot != null && versionBefore != null && versionBefore == versionAfter) {
        NativeChatSessionStore.rememberWarmOpeningSnapshot(snapshotConfig, snapshot, versionBefore)
      }
      NativeChatExecutors.media.execute decode@{
        if (token != generation) return@decode
        val prepared = snapshot != null && runCatching {
          NativeChatSessionStore.prepareOpeningMedia(ctx, snapshot.messages, snapshot.unreadCount, snapshot.mediaAnchor) { token == generation }
        }.getOrDefault(false)
        val hasMissingMedia = snapshot?.messages?.any { (it.mediaKind == "image" && it.imageUri.isNullOrBlank()) || (it.mediaKind == "video" && it.fileUri.isNullOrBlank()) } ?: true
        main.post {
          if (token != generation) return@post
          busy = false
          // A cancelled warm-up must be eligible again as soon as Chat closes.
          attempted[id] = SystemClock.elapsedRealtime()
          if (prepared && !hasMissingMedia) {
            warmed.add(id)
            failures.remove(id)
            attempted.remove(id)
          } else {
            failures[id] = (failures[id] ?: 0) + 1
          }
          schedule()
        }
      }
    }
  }
}
