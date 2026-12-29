package expo.modules.chatthread

import android.app.Activity
import android.app.Application
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.view.View
import org.json.JSONObject

private fun normalizedNativeEntryPath(value: String): String = value
  .substringBefore('?')
  .replace(Regex("/\\([^/]+\\)"), "")
  .trimEnd('/')
  .ifEmpty { "/" }

/** Creates/owns visible Chat before the compatibility business controller mounts.
 * Fabric never parents this surface. Back and lifecycle remain native even if JS stalls.
 */
internal class NativeChatRuntime(
  context: Context,
  private val activity: () -> Activity?,
  private val emit: (Double, String, Map<String, Any?>) -> Unit,
  private val emitAttachmentProgress: (Map<String, Any?>) -> Unit = {},
) {
  var permissionRequester: ((Array<String>, () -> Unit) -> Unit)? = null
  private class Session(val id: Double, val surface: NativeChatThreadView, val target: JSONObject) {
    lateinit var window: NativeChatWindow
    var ownsWindow = true
    var businessAttached = false
    var visible = true
    var properties = JSONObject()
  }
  private data class RetainedSurface(val key: String, val view: NativeChatThreadView)
  private var retainedSurface: RetainedSurface? = null
  // One unbound surface, constructed on the UI thread while Chats is idle.
  private var spareSurface: NativeChatThreadView? = null
  private val main = android.os.Handler(android.os.Looper.getMainLooper())
  private var spareIdle: android.os.MessageQueue.IdleHandler? = null
  private fun canPrepareSurface(): Boolean {
    val host = hostActivity ?: return false
    return resumed && !host.isFinishing && !host.isDestroyed && session == null &&
      entryContext.optString("selfIdentityId").isNotBlank() &&
      normalizedNativeEntryPath(entryContext.optString("entryPath")) == "/chats"
  }
  private val prepareSpare = Runnable {
    if (!canPrepareSurface() || spareSurface != null || spareIdle != null) return@Runnable
    val idle = android.os.MessageQueue.IdleHandler {
      spareIdle = null
      val host = hostActivity
      if (host != null && canPrepareSurface() && spareSurface == null) {
        val started = android.os.SystemClock.elapsedRealtime()
        spareSurface = NativeChatThreadView(host)
        android.util.Log.i("LLCHAT_NAV", "native-surface-prepared ms=${android.os.SystemClock.elapsedRealtime() - started}")
      }
      false
    }
    spareIdle = idle
    android.os.Looper.myQueue().addIdleHandler(idle)
  }
  private fun scheduleSpare() {
    if (!canPrepareSurface() || spareSurface != null || spareIdle != null) return
    main.removeCallbacks(prepareSpare)
    main.postDelayed(prepareSpare, 500L)
  }
  private fun cancelSpare(clear: Boolean) {
    main.removeCallbacks(prepareSpare)
    spareIdle?.let { android.os.Looper.myQueue().removeIdleHandler(it) }
    spareIdle = null
    if (clear) spareSurface = null
  }
  private val stack = NativeSessionStack<Double, Session>()
  private val session: Session? get() = stack.top
  private var entryContext = JSONObject()
  private var hostActivity: Activity? = activity()
  private var resumed = (activity() as? androidx.lifecycle.LifecycleOwner)?.lifecycle?.currentState
    ?.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) ?: true
  private val pending = linkedMapOf<Double, MutableList<Pair<String, Map<String, Any?>>>>()
  private fun updateForegroundConversation(expected: Session? = session) {
    val current = expected?.takeIf {
      it === session && it.visible && resumed && it.target.optString("mode") != "profile" && it.surface.isReadingLatest()
    }
    if (current == null) NativeChatSessionStore.setForegroundConversation(null, null)
    else NativeChatSessionStore.setForegroundConversation(current.target.optString("selfIdentityId"), current.target.optString("conversationId"))
  }
  private val application = context.applicationContext as Application
  private val lifecycle = object : Application.ActivityLifecycleCallbacks {
    override fun onActivityPaused(a: Activity) {
      if (a === hostActivity) {
        resumed = false
        cancelSpare(false)
        android.util.Log.i("LLCHAT_NAV", "host-lifecycle paused activity=${a.javaClass.simpleName}")
        NativeChatSessionStore.setForegroundConversation(null, null)
        session?.window?.cover()
      }
    }
    override fun onActivityResumed(a: Activity) {
      if (a === hostActivity || hostActivity == null || hostActivity?.isDestroyed == true) {
        hostActivity = a
        resumed = true
        android.util.Log.i("LLCHAT_NAV", "host-lifecycle resumed activity=${a.javaClass.simpleName}")
        session?.let { if (it.visible) it.window.show() }
        updateForegroundConversation()
        scheduleSpare()
      }
    }
    override fun onActivityDestroyed(a: Activity) {
      if (a === session?.surface?.hostActivity) clearSessions()
      if (a === hostActivity) {
        cancelSpare(true)
        clearRetainedSurface()
        hostActivity = null
        resumed = false
      }
    }
    override fun onActivityCreated(a: Activity, state: Bundle?) {
      if (hostActivity == null && a.packageName == application.packageName) hostActivity = a
    }
    override fun onActivityStarted(a: Activity) {}
    override fun onActivityStopped(a: Activity) {}
    override fun onActivitySaveInstanceState(a: Activity, state: Bundle) {}
  }
  init { application.registerActivityLifecycleCallbacks(lifecycle) }

  fun configure(raw: String) {
    val next = JSONObject(raw)
    if (entryContext.optString("selfIdentityId") != next.optString("selfIdentityId")) {
      cancelSpare(true)
      clearSessions()
      clearRetainedSurface()
    }
    entryContext = next
    if (!canPrepareSurface()) cancelSpare(false)
    else scheduleSpare()
    session?.let {
      val targetPath = it.target.optString("entryPath", next.optString("entryPath"))
      val currentPath = next.optString("entryPath")
      val visible = normalizedNativeEntryPath(targetPath) == normalizedNativeEntryPath(currentPath)
      it.visible = visible
      android.util.Log.i("LLCHAT_NAV", "route-visibility visible=$visible target=${normalizedNativeEntryPath(targetPath)} current=${normalizedNativeEntryPath(currentPath)}")
      if (visible) { if (resumed) it.window.show() else it.window.cover() } else it.window.coverForNavigation()
      updateForegroundConversation(it)
    }
    NativeChatEntry.install(this) { target ->
      if (entryContext.optString("selfIdentityId").isBlank()) null else {
        // The directory remains visible while the native page is being
        // prepared. Repeated taps must not create a second staged window.
        val existing = session?.takeIf {
          it.visible && it.target.optString("mode") != "profile" &&
            it.target.optString("conversationId") == target.optString("conversationId") &&
            it.target.optString("targetMessageId") == target.optString("targetMessageId")
        }
        if (existing != null) existing.id else {
          val config = JSONObject(entryContext.toString())
          target.keys().forEach { config.put(it, target.get(it)) }
          runCatching { present(config.toString()); target.getDouble("sessionId") }.getOrNull()
        }
      }
    }
    NativeChatEntry.installProfile(this) { kind, id, source, details ->
      if (entryContext.optString("selfIdentityId").isBlank()) null else runCatching {
        val target = JSONObject().put("kind", kind).put("id", id).put("source", source)
          .put("entryPath", entryContext.optString("entryPath")).put("sessionId", NativeChatEntry.nextSessionId())
        if (details != null) details.keys().forEach { target.put(it, details.get(it)) }
        presentProfile(target.toString())
        val current = session ?: error("Native profile was not created")
        emit(current.id, "onNativeChatIntent", publicTarget(current))
        current.id
      }.getOrNull()
    }
  }

  fun presentProfile(raw: String) {
    val target = JSONObject(raw)
    val kind = target.getString("kind"); val id = target.getString("id")
    require(kind == "peer" || kind == "group") { "Invalid native profile kind" }
    require(id.isNotBlank()) { "Native profile id is required" }
    val config = JSONObject(entryContext.toString())
    target.keys().forEach { config.put(it, target.get(it)) }
    config.put("mode", "profile").put("groupMode", kind == "group")
    val self = config.optString("selfIdentityId")
    val pair = listOf(self, id).sorted()
    config.put("conversationId", if (kind == "group") "group:$id" else "p2p:${pair[0]}:${pair[1]}")
    if (kind == "group") config.put("groupId", id) else config.put("profilePeer", id)
    present(config.toString())
  }

  fun present(raw: String) {
    val config = JSONObject(raw)
    val id = config.getDouble("sessionId")
    if (session?.id == id) {
      if (resumed) session?.window?.show()
      updateForegroundConversation()
      return
    }
    require(config.optString("selfIdentityId").isNotBlank()) { "Native identity context not ready" }
    val host = activity() ?: error("Activity unavailable")
    check(!host.isFinishing && !host.isDestroyed)
    // The Expo currentActivity supplier can transiently lag lifecycle callbacks
    // while a route is changing. Refresh from the concrete Activity lifecycle
    // before deciding whether this native window should be shown or covered.
    hostActivity = host
    (host as? androidx.lifecycle.LifecycleOwner)?.lifecycle?.currentState?.let { state ->
      resumed = state.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
    }
    if (config.optBoolean("resetStack")) clearSessions()
    NativeChatPrewarmer.pause(this)
    val conversationId = config.optString("conversationId")
    val reusableKey = "${config.optString("selfIdentityId")}|$conversationId"
    val reusable = if (config.optString("mode") != "profile") retainedSurface?.takeIf { it.key == reusableKey && it.view.context === host } else null
    if (reusable != null) retainedSurface = null
    else clearRetainedSurface()
    val createStarted = android.os.SystemClock.elapsedRealtime()
    cancelSpare(false)
    val prepared = if (reusable == null && config.optString("mode") != "profile" &&
      config.optString("destination") != "members") spareSurface?.takeIf { it.context === host } else null
    if (prepared != null) spareSurface = null
    val surface = reusable?.view ?: prepared ?: NativeChatThreadView(host)
    val reusedSurface = reusable != null
    if (reusedSurface) surface.prepareRetainedPresentation()
    android.util.Log.i("LLCHAT_NAV", "native-surface-${if (reusedSurface) "reused" else if (prepared != null) "prepared" else "created"} ms=${android.os.SystemClock.elapsedRealtime() - createStarted} fabricParent=false")
    surface.permissionRequester = permissionRequester
    val previous = session
    val sharedWindow = previous?.takeIf {
      resumed && it.visible && normalizedNativeEntryPath(it.target.optString("entryPath")) ==
        normalizedNativeEntryPath(config.optString("entryPath")) &&
        config.optString("mode") != "profile" && it.window.canHostChild()
    }?.window
    if (sharedWindow == null) previous?.window?.cover()
    previous?.businessAttached = false
    NativeChatSessionStore.setForegroundConversation(null, null)
    val current = Session(id, surface, JSONObject(config.toString()))
    val targetPath = config.optString("entryPath", entryContext.optString("entryPath"))
    val currentPath = entryContext.optString("entryPath")
    current.visible = normalizedNativeEntryPath(targetPath) == normalizedNativeEntryPath(currentPath)
    android.util.Log.i("LLCHAT_NAV", "present visible=${current.visible} resumed=$resumed target=${normalizedNativeEntryPath(targetPath)} current=${normalizedNativeEntryPath(currentPath)}")
    stack.push(id, current)
    var readCommitPending = false
    fun markLatestRead() {
      val eligible = surface.isReadingLatest()
      if (config.optString("mode") == "profile" || !eligible) {
        android.util.Log.i("LLCHAT_UNREAD", "mark-read-skip session=${config.optString("sessionId").takeLast(8)} " +
          "conv=${config.optString("conversationId").takeLast(10)} eligible=$eligible")
        return
      }
      if (readCommitPending) return
      android.util.Log.i("LLCHAT_UNREAD", "mark-read-start session=${config.optString("sessionId").takeLast(8)} " +
        "conv=${config.optString("conversationId").takeLast(10)}")
      readCommitPending = true
      NativeChatMutations.markRead(surface.context, config.optString("conversationId")) { error, changed ->
        readCommitPending = false
        if (error != null) android.util.Log.w("LLCHAT_NAV", "native read marker write failed", error)
        else {
          android.util.Log.i("LLCHAT_UNREAD", "mark-read-finished session=${config.optString("sessionId").takeLast(8)} changed=$changed")
          if (changed) emit(current.id, "onNativeReadCommitted", emptyMap())
        }
      }
    }
    surface.eventSink = { name, payload ->
      if (stack.get(id) === current && (session === current || name == "onInitialLayoutReady")) when (name) {
        "onLongPress" -> {
          if (current.target.optString("mode") == "profile") emit(current.id, "onNativeProfileMediaAction", payload)
          else dispatch(current, name, payload)
        }
        "onHeaderBack" -> current.window.close(forceExit = true)
        "onHeaderProfile" -> current.window.showProfile(source = payload, sourceSurface = surface)
        "onAvatarPress" -> current.window.showProfile(payload["identityId"] as? String, payload, sourceSurface = surface)
        "onNativeOpenChat" -> {
          val target = JSONObject(entryContext.toString())
            .put("conversationId", payload["conversationId"]).put("title", payload["title"])
            .put("sessionId", NativeChatEntry.nextSessionId()).put("from", "chat")
            .put("entryPath", current.target.optString("entryPath", entryContext.optString("entryPath", "/chats")))
          payload["targetMessageId"]?.let { target.put("targetMessageId", it) }
          present(target.toString())
          session?.let { emit(it.id, "onNativeChatIntent", publicTarget(it)) }
        }
        "onQuotePress" -> (payload["messageId"] as? String)?.let { surface.locateNativeMessage(it) }
        "onAttach" -> handleAttachment(current, payload)
        // These interactions are fully owned by the native view. Forwarding
        // them through Expo only made the hidden HostedLabThreadScreen rerender
        // for state that NativeChatThreadView has already committed locally.
        "onAtBottomChange" -> {
          updateForegroundConversation(current)
          if (payload["atBottom"] == true && payload["initialPositionResolved"] == true) markLatestRead()
        }
        "onUnreadJump", "onClearReply", "onNativeSendCommitted", "onImagePress" -> Unit
        "onInitialLayoutReady" -> current.window.markReady(surface)
        else -> dispatch(current, name, payload)
      }
    }
    val opened: () -> Unit = {
      updateForegroundConversation(current)
      dispatch(current, "onNativeWindowOpened", emptyMap())
      markLatestRead()
    }
    current.ownsWindow = sharedWindow == null
    current.window = sharedWindow ?: NativeChatWindow(activity, surface,
      onOpened = opened,
      onClosed = { didClose(current) }, transientContext = { JSONObject(entryContext.toString()) },
      profileOnly = config.optString("mode") == "profile", initialPeer = config.optString("profilePeer").takeIf { it.isNotBlank() },
      membersOnly = config.optString("destination") == "members",
      initialOrigin = config.optJSONObject("origin")?.let { origin -> origin.keys().asSequence().associateWith { origin.get(it) } })
    NativeChatSessionStore.setForegroundConversation(null, null)
    try {
      config.optJSONObject("palette")?.let { applyColors(surface, it, force = !reusedSurface) }
      val group = config.optString("conversationId").startsWith("group:")
      config.put("groupMode", group)
      if (group) config.put("groupId", config.getString("conversationId").removePrefix("group:"))
      surface.setGroupMode(group)
      if (!reusedSurface) surface.setHeader(config.optString("title", "Chat"), "", 1, false)
      surface.setPlaceholder(if (group) "Group message" else "Message")
      if (!reusedSurface) {
        surface.setSendDisabled(true)
        surface.setAttachEnabled(false)
      }
      if (config.optString("mode") == "profile") surface.setProfileContext(config.toString())
      else { surface.setNativeSessionConfig(config.toString()); surface.setTransitionReady(true) }
      if (sharedWindow != null) sharedWindow.pushSurface(id, surface, opened) { didClose(current) }
      else if (resumed && current.visible) current.window.show()
    } catch (error: Exception) {
      closeNow(id)
      throw error
    }
  }

  private fun dispatch(s: Session, name: String, payload: Map<String, Any?>) {
    if (s.businessAttached || s.target.optString("mode") == "profile" || name == "onNativeProfileAction") emit(s.id, name, payload)
    else {
      // A rapid close can happen before the matching React effect ever mounts.
      // Preserve late delivery while bounding abandoned, closed sessions.
      if (name == "onNativeWindowClosed" && pending.size >= 16) {
        val stale = pending.keys.filter { it != s.id && stack.get(it) == null }
        stale.take((pending.size - 15).coerceAtLeast(0)).forEach { pending.remove(it) }
      }
      val queue = pending.getOrPut(s.id) { mutableListOf() }
      if (queue.size < 64) queue.add(name to payload)
    }
  }

  private fun handleAttachment(s: Session, payload: Map<String, Any?>) {
    val surface = s.surface
    val action = payload["action"] as? String
    val sourceUri = payload["uri"] as? String
    // The native gallery has already granted the provider URI. Keep the
    // selected asset, draft creation, copy/hash and send on the native side;
    // picker launch actions still cross to RN for Activity Result compatibility.
    if (s.target.optString("mode") == "profile" || action != "asset" || sourceUri.isNullOrBlank()) {
      dispatch(s, "onAttach", payload)
      return
    }
    val request = JSONObject()
      .put("conversationId", s.target.optString("conversationId"))
      .put("sourceUri", sourceUri)
      .put("fileName", (payload["name"] as? String)?.takeIf { it.isNotBlank() } ?: "attachment")
      .put("mime", (payload["mimeType"] as? String)?.takeIf { it.isNotBlank() } ?: "application/octet-stream")
      .put("fileSize", (payload["size"] as? Number)?.toLong() ?: 0L)
    (payload["width"] as? Number)?.toDouble()?.takeIf { it > 0.0 }?.let { request.put("width", it) }
    (payload["height"] as? Number)?.toDouble()?.takeIf { it > 0.0 }?.let { request.put("height", it) }
    (payload["album"] as? String)?.let { raw ->
      runCatching { ChatMediaAlbum.parse(JSONObject(raw)) }.getOrNull()?.let { request.put("album", it.json()) }
    }
    surface.currentReplyToJson()?.let { rawReply -> runCatching { request.put("replyTo", JSONObject(rawReply)) } }
    surface.prepareMediaSend { }
    NativeChatAttachmentSender.start(
      surface.context.applicationContext,
      request.toString(),
      emit = { _, progress -> emitAttachmentProgress(progress) },
      onDraftCreated = { rawDraft ->
      runCatching {
        val messageId = JSONObject(rawDraft).optJSONObject("message")?.optString("messageId").orEmpty()
        if (messageId.isNotBlank()) surface.pinNativeOutgoingMessage(messageId)
        surface.clearReplyFromNative()
      }
    }) { _, error ->
      if (error != null) dispatch(s, "onNativeSendError", mapOf("message" to (error.message ?: "Attachment could not be sent")))
    }
  }

  fun attach(id: Double) {
    stack.get(id)?.businessAttached = true
    pending.remove(id)?.forEach { (name, payload) -> emit(id, name, payload) }
  }
  fun detachBusiness(id: Double) { stack.get(id)?.businessAttached = false }
  private fun didClose(closed: Session) {
    val wasTop = session === closed
    if (stack.remove(closed.id) == null) return
    if (wasTop) NativeChatSessionStore.setForegroundConversation(null, null)
    val conversationId = closed.target.optString("conversationId")
    if (closed.target.optString("mode") != "profile" &&
      closed.surface.sessionConfiguration() != null && conversationId.isNotBlank() &&
      activity()?.isFinishing == false && activity()?.isDestroyed == false) {
      clearRetainedSurface()
      closed.surface.retireForReuse()
      retainedSurface = RetainedSurface("${closed.target.optString("selfIdentityId")}|$conversationId", closed.surface)
      android.util.Log.i("LLCHAT_NAV", "native-surface-retained conv=${conversationId.take(10)}")
    }
    dispatch(closed, "onNativeWindowClosed", emptyMap())
    if (wasTop) restorePrevious()
  }
  private fun restorePrevious() {
    val previous = session
    if (previous != null) {
      if (previous.visible && resumed) previous.window.show()
      updateForegroundConversation(previous)
      emit(previous.id, "onNativeChatRestored", publicTarget(previous))
    } else {
      NativeChatSessionStore.setForegroundConversation(null, null)
      NativeChatPrewarmer.resume(this)
      scheduleSpare()
    }
  }
  fun closeConversation(conversation: String) {
    stack.valuesReversed().filter { it.target.optString("conversationId") == conversation }
      .forEach { closeNow(it.id) }
  }
  private fun publicTarget(session: Session): Map<String, Any?> {
    val target = linkedMapOf<String, Any?>()
    listOf("conversationId", "entryPath", "sessionId", "from", "title", "online", "total", "targetMessageId", "returnTo", "mode", "destination").forEach {
      if (session.target.has(it) && !session.target.isNull(it)) target[it] = session.target.get(it)
    }
    return target
  }
  private fun clearSessions() {
    NativeChatSessionStore.setForegroundConversation(null, null)
    val removed = stack.clear()
    removed.map { it.window }.distinct().forEach { it.dispose() }
    removed.forEach {
      it.surface.setNativeSessionConfig(null)
      dispatch(it, "onNativeWindowClosed", emptyMap())
    }
    NativeChatPrewarmer.resume(this)
  }
  private fun clearRetainedSurface() {
    val retained = retainedSurface ?: return
    retainedSurface = null
    retained.view.setNativeSessionConfig(null)
    retained.view.eventSink = { _, _ -> }
  }
  fun update(id: Double, raw: String, messages: List<ChatThreadMessage>) {
    val s = stack.get(id) ?: return
    val p = JSONObject(raw); val old = s.properties; val v = s.surface
    fun changed(key: String) = p.has(key) && (!old.has(key) || p.opt(key) != old.opt(key))
    fun string(key: String): String? = if (p.isNull(key)) null else p.optString(key)
    if (changed("nativeSessionConfig")) {
      val supplied = string("nativeSessionConfig")
      v.setNativeSessionConfig(supplied)
    }
    if (p.isNull("nativeSessionConfig")) {
      v.setMessages(messages)
      if (changed("scrollToMessageId")) v.setScrollToMessageId(string("scrollToMessageId"))
      if (changed("scrollAlign")) v.setScrollAlign(string("scrollAlign"))
      if (changed("alignTop")) v.setAlignTop(p.optBoolean("alignTop"))
      if (changed("statusText")) v.setStatusText(string("statusText"))
    }
    if (changed("groupMode")) v.setGroupMode(p.optBoolean("groupMode"))
    if (listOf("headerTitle", "headerSubtitle", "headerAvatarId", "headerWarning").any(::changed))
      v.setHeader(string("headerTitle"), string("headerSubtitle"), p.optInt("headerAvatarId", 1), p.optBoolean("headerWarning"))
    if (changed("headerBackground")) v.setHeaderBackground(string("headerBackground"))
    if (changed("placeholder")) v.setPlaceholder(p.optString("placeholder", "Message"))
    if (changed("sendLabel")) v.setSendLabel(p.optString("sendLabel", "Send"))
    if (changed("disabled")) v.setSendDisabled(p.optBoolean("disabled"))
    if (changed("attachEnabled")) v.setAttachEnabled(p.optBoolean("attachEnabled", true))
    if (changed("replyPreview")) v.setReplyPreview(string("replyPreview"))
    if (changed("replyToJson")) v.setReplyToJson(string("replyToJson"))
    if (changed("restoreDraftText")) v.setRestoreDraftText(p.optString("restoreDraftText"))
    if (changed("restoreDraftNonce")) v.setRestoreDraftNonce(p.optInt("restoreDraftNonce"))
    if (changed("focusNonce")) v.setFocusNonce(p.optInt("focusNonce"))
    if (changed("pinToEndMessageId")) v.setPinToEndMessageId(string("pinToEndMessageId"))
    if (changed("pinToEndNonce")) v.setPinToEndNonce(p.optInt("pinToEndNonce"))
    val colorKeys = listOf("backgroundColor", "bubbleMine", "bubbleTheirs", "bubbleMineText", "bubbleTheirsText", "composerBackground", "composerField", "tint", "tintMuted", "textOnAccent", "textColor", "textSecondary", "senderColor", "borderColor", "danger", "dangerSurface", "backgroundSelected")
    if (colorKeys.any(::changed)) applyColors(v, p)
    s.properties = p
  }
  private fun applyColors(v: NativeChatThreadView, p: JSONObject, force: Boolean = false) {
    val previous = v.colors.copy()
    fun color(key: String, fallback: Int): Int {
      val raw = p.optString(key)
      if (raw.isBlank() || raw == "null") return fallback
      return runCatching { Color.parseColor(raw) }.getOrDefault(fallback)
    }
    v.colors.apply {
      bubbleMine = color("bubbleMine", bubbleMine); bubbleTheirs = color("bubbleTheirs", bubbleTheirs)
      bubbleMineText = color("bubbleMineText", bubbleMineText); bubbleTheirsText = color("bubbleTheirsText", bubbleTheirsText)
      composerBackground = color("composerBackground", composerBackground); composerField = color("composerField", composerField)
      tint = color("tint", tint); tintMuted = color("tintMuted", tintMuted); textOnAccent = color("textOnAccent", textOnAccent)
      text = color("textColor", text); textSecondary = color("textSecondary", textSecondary)
      sender = color("senderColor", sender); border = color("borderColor", border)
      danger = color("danger", danger); dangerSurface = color("dangerSurface", dangerSurface)
      backgroundSelected = color("backgroundSelected", backgroundSelected)
    }
    val background = color("backgroundColor", previous.background)
    if (!force && previous == v.colors && previous.background == background) return
    if (p.has("backgroundColor")) v.setThreadBackground(p.optString("backgroundColor"))
    v.refreshBubbleColors(); v.refreshAvatarTheme(); v.applyHeaderColors(); v.applyComposerColors()
  }
  fun prepareMedia(id: Double, complete: () -> Unit) {
    val s = session?.takeIf { it.id == id } ?: return complete()
    s.surface.prepareMediaSend(complete)
  }
  fun replyFromNativeMessage(id: Double, messageId: String): Boolean =
    stack.get(id)?.surface?.replyFromNativeMessage(messageId) == true
  fun clearReply(id: Double) { stack.get(id)?.surface?.clearReplyFromNative() }
  fun clearHistory(id: Double, complete: (Throwable?) -> Unit) {
    val s = stack.get(id) ?: return complete(IllegalStateException("Native chat session is unavailable"))
    val conversationId = s.target.optString("conversationId").trim()
    val owner = s.target.optString("selfIdentityId").trim()
    val groupId = conversationId.removePrefix("group:").takeIf { conversationId.startsWith("group:") }
    NativeChatMutations.clearConversationHistory(s.surface.context, conversationId, groupId, owner) { error ->
      if (error == null && stack.get(id) === s) {
        s.surface.clearReplyFromNative()
        s.surface.setUnreadCount(0)
        s.surface.setScrollToMessageId(null)
        s.surface.setScrollAlign(null)
      }
      complete(error)
    }
  }
  fun avatar(id: Double, message: String) = session?.takeIf { it.id == id }?.surface?.resolveAvatarSource(message)
  fun closeNow(id: Double) {
    val s = stack.get(id) ?: return
    s.surface.setNativeSessionConfig(null)
    if (s.ownsWindow) {
      s.window.dispose()
      didClose(s)
    } else if (!s.window.removeSurface(id)) didClose(s)
  }
  fun dispose() {
    cancelSpare(true)
    clearSessions()
    clearRetainedSurface()
    application.unregisterActivityLifecycleCallbacks(lifecycle)
    pending.clear()
    NativeChatEntry.release(this)
    NativeChatSessionStore.setForegroundConversation(null, null)
  }
}
