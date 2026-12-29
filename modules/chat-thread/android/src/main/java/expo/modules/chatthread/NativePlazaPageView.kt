package expo.modules.chatthread

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.os.Handler
import android.os.Looper
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.WindowInsetsCompat
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import expo.modules.lantransport.NativePlazaDirectory
import expo.modules.lantransport.NativeLanTransportDispatch
import org.json.JSONObject

/** Android Plaza page layout: the native feed, toolbar, composer and IME inset share one owner. */
class NativePlazaPageView(context: Context, private val owner: AppContext) : ExpoView(context, owner) {
  override val shouldUseAndroidLayout = true
  private val onAction by EventDispatcher()
  internal var onActionSink: ((Map<String, Any>) -> Unit)? = null
  private fun dispatchOnAction(event: Map<String, Any>) {
    onActionSink?.invoke(event) ?: onAction(event)
  }
  private val onReady by EventDispatcher()
  internal var onReadySink: ((Map<String, Any>) -> Unit)? = null
  private fun dispatchOnReady(event: Map<String, Any>) {
    onReadySink?.invoke(event) ?: onReady(event)
  }
  private var palette = JSONObject()
  private var model = JSONObject()
  private var sessionOwnerId = ""
  private var sessionPlazaId = ""
  private var sessionGeneration = 0
  private val likesInFlight = mutableSetOf<String>()
  private val expandedReplies = NativePlazaReplyExpansionState()
  private val collapsedBranches = mutableSetOf<String>()
  private val readiness = NativePlazaPageReadiness()
  private val stateRefreshHandler = Handler(Looper.getMainLooper())
  private val stateRefresh = Runnable { reloadNativeState() }

  private val page = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
  private val toolbar = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(10), 0, dp(10), 0) }
  private val avatar = TextView(context).apply { gravity = Gravity.CENTER; textSize = 14f; setTypeface(typeface, Typeface.BOLD); minWidth = dp(34); minHeight = dp(34); isFocusable = true; contentDescription = "Plaza info" }
  private val entityBadge = NativeEntityBadge(resources.displayMetrics.density, 16)
  private val titleColumn = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL }
  private val title = TextView(context).apply { textSize = 17f; setTypeface(typeface, Typeface.BOLD); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
  private val subtitle = TextView(context).apply { textSize = 11f; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
  private val info = TextView(context).apply { text = "⋮"; textSize = 26f; gravity = Gravity.CENTER; minWidth = dp(48); minHeight = dp(48); isFocusable = true; contentDescription = "Plaza menu" }
  private val back = NativeConversationHeaderViews.back(context, Color.WHITE) { if (!closePostDetail()) emit("back") }
  private val notice = TextView(context).apply { textSize = 13f; setPadding(dp(16), dp(6), dp(16), dp(6)); visibility = GONE }
  private val feed = NativePlazaFeedView(context, owner)
  private val composer = NativePlazaComposerView(context, owner)
  private val footer = TextView(context).apply { gravity = Gravity.CENTER; textSize = 13f; setPadding(dp(12), dp(4), dp(12), dp(4)); visibility = GONE }
  private val newPosts = TextView(context).apply { gravity = Gravity.CENTER; textSize = 13f; setTypeface(typeface, Typeface.BOLD); setPadding(dp(14), dp(8), dp(14), dp(8)); visibility = GONE; elevation = dp(4).toFloat() }
  private val feedFrame = FrameLayout(context)
  private val attachmentHost = FrameLayout(context)
  private val attachmentPanel = NativeChatAttachmentPanel(
    attachmentHost,
    requestPermissions = { permissions, done ->
      val manager = owner.permissions
      if (manager != null) manager.askForPermissions({ done() }, *permissions)
      else done()
    },
    onAssets = { assets ->
      val rows = assets.map { asset -> buildMap<String, Any> {
        put("uri", asset.uri.toString()); put("name", asset.name); put("mimeType", asset.mime)
        put("size", asset.size)
        if (asset.width > 0) put("width", asset.width)
        if (asset.height > 0) put("height", asset.height)
      } }
      dispatchOnAction(mapOf("source" to "composer", "action" to "attach-assets", "assets" to rows))
    },
    onAction = { action ->
      dispatchOnAction(mapOf("source" to "composer", "action" to "attach", "pickerAction" to action))
    },
  )
  private var imeAnimating = false
  private var replyTarget = ""
  private var pendingReplyReveal = ""
  private var detailPost: JSONObject? = null
  private val detailHistory = java.util.ArrayDeque<JSONObject>()
  private var feedDraft = ""
  private val detailDrafts = mutableMapOf<String, String>()

  internal fun closePostDetail(): Boolean {
    val current = detailPost ?: return false
    detailDrafts[current.optString("messageId")] = composer.draftText()
    val previous = if (detailHistory.isEmpty()) null else detailHistory.removeLast()
    composer.replaceDraft(if (previous == null) feedDraft else detailDrafts.remove(previous.optString("messageId")).orEmpty())
    detailPost = previous
    feed.setDetailRoot(previous?.optString("messageId").orEmpty())
    val event = mutableMapOf<String, Any>("source" to "feed", "action" to "detail-closed")
    if (previous != null) {
      event["id"] = previous.optString("messageId")
      event["nickname"] = previous.optString("nickname")
      event["text"] = previous.optString("preview")
    }
    dispatchOnAction(event)
    renderModel()
    return true
  }

  private fun revealPendingReply() {
    val id = pendingReplyReveal
    if (id.isBlank() || id != replyTarget) return
    pendingReplyReveal = ""
    feed.post { if (replyTarget == id) feed.revealReplyTarget(id) }
  }

  init {
    setBackgroundColor(Color.TRANSPARENT)
    titleColumn.addView(title)
    titleColumn.addView(subtitle)
    toolbar.addView(back, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(6) })
    val avatarSlot = NativeConversationHeaderViews.avatarSlot(context, entityBadge, avatar)
    toolbar.addView(avatarSlot, LinearLayout.LayoutParams(NativeConversationHeaderViews.slotWidth(context), -1).apply { marginEnd = dp(4) })
    avatar.setOnClickListener { openInfo() }
    toolbar.addView(titleColumn, LinearLayout.LayoutParams(0, -2, 1f))
    toolbar.addView(info)
    info.setOnClickListener { showMenu() }
    feed.actionSink = { event ->
      if (event["action"] == "open-detail") {
        val id = event["id"]?.toString().orEmpty()
        if (id.isNotBlank() && id != detailPost?.optString("messageId")) {
          val current = detailPost
          if (current == null) feedDraft = composer.draftText()
          else {
            detailHistory.addLast(current)
            detailDrafts[current.optString("messageId")] = composer.draftText()
          }
          composer.replaceDraft(detailDrafts.remove(id).orEmpty())
          detailPost = JSONObject().put("messageId", id)
            .put("nickname", event["nickname"]?.toString().orEmpty())
            .put("preview", event["text"]?.toString()?.take(240).orEmpty())
          feed.setDetailRoot(id)
          dispatchOnAction(mapOf("source" to "feed", "action" to "detail-open", "id" to id,
            "nickname" to event["nickname"].toString(), "text" to event["text"].toString()))
          renderModel()
        }
      } else if (event["action"] == "new-post-count") {
        val count = (event["count"] as? Number)?.toInt()?.coerceAtLeast(0) ?: 0
        newPosts.text = "$count new ${if (count == 1) "post" else "posts"} · View ↑"
        newPosts.visibility = if (count > 0) VISIBLE else GONE
      } else if (event["action"] == "expand-received-reply") {
        if (expandedReplies.expand(event["id"]?.toString().orEmpty())) renderModel()
      } else if (event["action"] == "like") {
        sendNativeLike(event["id"]?.toString().orEmpty())
      } else if (event["action"] == "replies") {
        expandedReplies.toggle(event["id"]?.toString().orEmpty())
        renderModel()
      } else if (event["action"] == "branch") {
        val id = event["id"]?.toString().orEmpty()
        if (id.isNotBlank()) {
          if (detailPost != null) feed.toggleDetailBranch(id)
          else {
            if (!collapsedBranches.remove(id)) collapsedBranches.add(id)
            renderModel()
          }
        }
      } else dispatchOnAction(mapOf("source" to "feed") + event)
    }
    feed.scrollSink = { event ->
      if ((event["offset"] as? Number)?.toFloat()?.let { it <= 40f } == true) newPosts.visibility = GONE
    }
    feed.readySink = { if (readiness.markFeedReady()) dispatchOnReady(mapOf("ready" to true)) }
    composer.actionSink = { event ->
      if (event["action"] == "send") sendNativeText(event["text"]?.toString().orEmpty())
      else dispatchOnAction(mapOf("source" to "composer") + event)
    }
    // Draft text remains in the native EditText; forwarding each keystroke to RN
    // only duplicates view state and creates needless bridge traffic.
    composer.draftSink = {}
    newPosts.setOnClickListener { feed.setScrollCommand(JSONObject().put("kind", "offset").put("sequence", System.nanoTime()).put("animated", true).toString()); newPosts.visibility = GONE }
    feedFrame.addView(feed, FrameLayout.LayoutParams(-1, -1))
    feedFrame.addView(newPosts, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(8) })
    page.addView(toolbar, LinearLayout.LayoutParams(-1, NativeConversationHeaderViews.height(context)))
    page.addView(notice, LinearLayout.LayoutParams(-1, -2))
    page.addView(feedFrame, LinearLayout.LayoutParams(-1, 0, 1f))
    page.addView(footer, LinearLayout.LayoutParams(-1, -2))
    page.addView(composer, LinearLayout.LayoutParams(-1, -2))
    attachmentHost.addView(page, FrameLayout.LayoutParams(-1, -1))
    addView(attachmentHost, LayoutParams(-1, -1))
    composer.openAttachments = {
      attachmentPanel.show(palette) { composer.dismissKeyboardForAttachments() }
    }

    ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
      if (!imeAnimating) applyInsets(insets)
      insets
    }
    ViewCompat.setWindowInsetsAnimationCallback(this, object : WindowInsetsAnimationCompat.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
      override fun onPrepare(animation: WindowInsetsAnimationCompat) {
        if (animation.typeMask and WindowInsetsCompat.Type.ime() != 0) imeAnimating = true
      }
      override fun onProgress(insets: WindowInsetsCompat, runningAnimations: MutableList<WindowInsetsAnimationCompat>): WindowInsetsCompat {
        if (runningAnimations.any { it.typeMask and WindowInsetsCompat.Type.ime() != 0 }) applyInsets(insets)
        return insets
      }
      override fun onEnd(animation: WindowInsetsAnimationCompat) {
        if (animation.typeMask and WindowInsetsCompat.Type.ime() != 0) {
          imeAnimating = false
          ViewCompat.getRootWindowInsets(this@NativePlazaPageView)?.let(::applyInsets)
          revealPendingReply()
        }
      }
    })
  }

  private fun applyInsets(insets: WindowInsetsCompat) {
    val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
    val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
    val bottom = maxOf(bars.bottom, ime.bottom)
    if (page.paddingTop != bars.top || page.paddingBottom != bottom || page.paddingLeft != bars.left || page.paddingRight != bars.right) {
      page.setPadding(bars.left, bars.top, bars.right, bottom)
    }
  }

  fun setModel(raw: String?) {
    val next = JSONObject(raw ?: "{}")
    val nextOwner = next.optString("ownerId").trim()
    val nextPlaza = next.optString("plazaId").trim()
    val sessionChanged = nextOwner != sessionOwnerId || nextPlaza != sessionPlazaId
    if (sessionChanged) {
      detailPost = null
      detailHistory.clear()
      feedDraft = ""
      detailDrafts.clear()
      feed.setDetailRoot("")
      expandedReplies.reset()
      collapsedBranches.clear()
      readiness.reset()
      sessionOwnerId = nextOwner
      sessionPlazaId = nextPlaza
      sessionGeneration++
      next.put("joined", false).put("exists", false).put("blocked", false).put("plazaName", "")
    } else {
      listOf("joined", "exists", "blocked", "plazaName").forEach { key -> if (!next.has(key) && model.has(key)) next.put(key, model.opt(key)) }
    }
    model = next
    val feedModel = model.optJSONObject("feed")
    feed.setRoom(sessionOwnerId, sessionPlazaId, feedModel?.optString("targetId"))
    renderModel()
    if (sessionChanged) reloadNativeState()
  }

  private fun renderModel() {
    val feedModel = model.optJSONObject("feed")
    palette = model.optJSONObject("palette") ?: JSONObject()
    val background = color("background", "#DDE7F1")
    page.setBackgroundColor(background)
    toolbar.setBackgroundColor(background)
    title.setTextColor(color("text", "#182334"))
    subtitle.setTextColor(color("textSecondary", "#68788E"))
    info.setTextColor(color("text", "#182334"))
    back.setImageDrawable(ProfileActionIconDrawable("back", color("text", "#182334"), dp(24)))
    title.text = if (detailPost != null) "Post" else model.optString("plazaName").takeIf { it.isNotBlank() }?.let(::formatPlazaTitle) ?: model.optString("title", "Public plaza")
    avatar.text = model.optString("plazaName").takeIf { it.isNotBlank() }
      ?.take(1)?.uppercase() ?: model.optString("avatar", title.text.toString().take(1)).take(1).uppercase()
    avatar.setTextColor(color("textOnAccent", "#FFFFFF"))
    avatar.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color("tint", "#187A58")) }
    val joined = model.optBoolean("joined")
    val blocked = model.optBoolean("blocked")
    val online = NativeLanTransportDispatch.isPlazaOnline(sessionOwnerId)
    entityBadge.update("plaza", online && joined, background)
    subtitle.text = "Anonymous posts"
    subtitle.visibility = if (detailPost == null) VISIBLE else GONE
    avatar.visibility = if (detailPost == null) VISIBLE else GONE
    (avatar.parent as? View)?.visibility = if (detailPost == null) VISIBLE else GONE
    info.visibility = if (detailPost == null) VISIBLE else GONE
    newPosts.visibility = if (detailPost == null && model.optInt("newPostCount") > 0) VISIBLE else GONE
    val error = model.optString("error")
    val target = model.optString("targetNotice")
    notice.text = if (error.isNotBlank()) error else target
    notice.setTextColor(if (error.isNotBlank()) color("danger", "#B3261E") else color("textSecondary", "#68788E"))
    notice.visibility = if (notice.text.isNullOrBlank()) GONE else VISIBLE
    footer.text = if (joined) model.optString("footer") else "You have left this plaza. Local posts are read-only."
    footer.setTextColor(color("textSecondary", "#68788E"))
    footer.visibility = if (footer.text.isNullOrBlank()) GONE else VISIBLE
    newPosts.setTextColor(color("textOnAccent", "#FFFFFF"))
    newPosts.background = rounded(color("tint", "#187A58"), 20)
    if (model.has("newPostCount")) {
      val count = model.optInt("newPostCount", 0)
      newPosts.text = "$count new ${if (count == 1) "post" else "posts"} · View ↑"
      newPosts.visibility = if (detailPost == null && count > 0) VISIBLE else GONE
    }
    val feedState = JSONObject(feedModel?.toString() ?: "{}")
    feedState.put("expandedIds", org.json.JSONArray(expandedReplies.snapshot()))
    feedState.put("collapsedBranches", org.json.JSONArray(collapsedBranches.toList()))
    val composerState = JSONObject(model.optJSONObject("composer")?.toString() ?: "{}")
    val busy = composerState.optBoolean("busy")
    // Composing a post must not change every existing reaction button.
    feedState.put("likeEnabled", joined && !blocked && online)
    composerState.put("blocked", !joined || blocked || !online || busy)
      .put("placeholder", if (!joined || blocked) "Left plaza — posts are read-only" else if (detailPost != null) "Write a reply…" else "Write a public post…")
    feed.setModel(feedState.toString())
    composer.setModel(composerState.toString())
    val nextReply = composerState.optJSONObject("reply")?.optString("messageId").orEmpty()
    if (nextReply != replyTarget) {
      replyTarget = nextReply
      pendingReplyReveal = nextReply
      if (nextReply.isNotBlank()) {
        composer.focusReply()
        // Also covers a keyboard that was already open or an IME without animation.
        postDelayed({ if (replyTarget == nextReply) revealPendingReply() }, 400L)
      }
    }
  }

  private fun reloadNativeState() {
    val ownerId = sessionOwnerId
    val plazaId = sessionPlazaId
    if (!plazaId.matches(Regex("[a-f0-9]{32}"))) return
    val token = sessionGeneration
    val fallbackName = model.optString("fallbackName", model.optString("title"))
    NativeChatSessionStore.execute {
      val result = runCatching { JSONObject(NativePlazaRepository.detailSnapshot(context, ownerId, plazaId, fallbackName)) }
      post {
        if (token != sessionGeneration || !isAttachedToWindow || sessionOwnerId != ownerId || sessionPlazaId != plazaId) return@post
        result.onSuccess { state ->
          model.put("plazaName", state.optString("name", fallbackName))
            .put("joined", state.optBoolean("joined"))
            .put("exists", state.optBoolean("exists"))
            .put("blocked", state.optBoolean("blocked"))
          renderModel()
          if (readiness.markSessionReady()) dispatchOnReady(mapOf("ready" to true))
        }.onFailure { android.util.Log.w("NativePlazaPage", "Could not load native Plaza session state", it) }
      }
    }
  }

  private fun scheduleNativeStateReload() {
    stateRefreshHandler.removeCallbacks(stateRefresh)
    stateRefreshHandler.postDelayed(stateRefresh, 120L)
  }

  private fun sendNativeText(rawText: String) {
    val text = rawText.trim()
    if (text.isEmpty()) return
    val sendingOwner = sessionOwnerId
    val sendingPlaza = sessionPlazaId
    val sendingPost = detailPost?.optString("messageId")
    val reply = model.optJSONObject("composer")?.optJSONObject("reply") ?: detailPost
    val quote = reply?.optString("messageId")?.takeIf { it.isNotBlank() }?.let { messageId ->
      JSONObject().put("messageId", messageId)
        .put("nickname", reply.optString("nickname"))
        .put("preview", reply.optString("preview"))
        .toString()
    }
    composer.setNativeBusy(true)
    dispatchOnAction(mapOf("source" to "composer", "action" to "native-send-started"))
    NativeChatMutations.sendPlazaMessageNative(context, sessionOwnerId, sessionPlazaId, text, quote, null, null) { messageId, error ->
      post {
        composer.setNativeBusy(false)
        if (error != null) {
          if (sessionOwnerId == sendingOwner && sessionPlazaId == sendingPlaza &&
            detailPost?.optString("messageId") == sendingPost && composer.draftText().isEmpty()) {
            composer.replaceDraft(rawText)
          }
          dispatchOnAction(mapOf("source" to "composer", "action" to "native-send-failed", "message" to (error.message ?: "Post failed")))
        }
        else dispatchOnAction(mapOf("source" to "composer", "action" to "native-send-committed", "messageId" to (messageId ?: "")))
      }
    }
  }

  private fun sendNativeLike(messageId: String) {
    val target = messageId.trim()
    if (target.isBlank() || !likesInFlight.add(target)) return
    NativeChatMutations.sendPlazaLikeFromLocalState(context, sessionOwnerId, sessionPlazaId, target) { sent, error ->
      post {
        likesInFlight.remove(target)
        if (!sent) dispatchOnAction(mapOf("source" to "feed", "action" to "native-like-failed", "message" to (error?.message ?: "Reaction could not be sent")))
      }
    }
  }

  fun setScrollCommand(raw: String?) { feed.setScrollCommand(raw) }
  internal fun dismissAttachments(): Boolean = attachmentPanel.dismiss()

  private fun showMenu() {
    val activity = owner.currentActivity ?: return
    val ink = color("text", "#182334")
    val tint = color("tint", "#3390EC")
    val danger = color("danger", "#C44242")
    val row = LinearLayout(activity).apply {
      gravity = Gravity.CENTER
      setPadding(dp(8), dp(8), dp(8), dp(8))
      background = rounded(color("backgroundElement", "#FFFFFF"), 16)
    }
    val popup = android.widget.PopupWindow(row, dp(246), -2, true).apply {
      isOutsideTouchable = true
      setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
      elevation = dp(6).toFloat()
    }
    listOf(Triple("search", "Search", false), Triple("info", "Info", false), Triple("delete", "Clear", true)).forEach { (icon, title, destructive) ->
      val foreground = if (destructive) danger else tint
      row.addView(LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
        background = actionSurface(Color.TRANSPARENT, foreground, dp(12))
        contentDescription = title; isFocusable = true
        addView(android.widget.ImageView(activity).apply {
          scaleType = android.widget.ImageView.ScaleType.CENTER
          setImageDrawable(ProfileActionIconDrawable(icon, foreground, dp(22)))
        }, LinearLayout.LayoutParams(dp(32), dp(32)))
        addView(TextView(activity).apply {
          text = title; textSize = 12f; gravity = Gravity.CENTER; setTextColor(if (destructive) danger else ink)
        })
        setOnClickListener {
          popup.dismiss()
          when (title) {
            "Search" -> emit("search")
            "Info" -> openInfo()
            "Clear" -> confirmClearHistory()
          }
        }
      }, LinearLayout.LayoutParams(0, dp(60), 1f))
    }
    popup.showAsDropDown(info, 0, 0, Gravity.END)
  }

  private fun confirmClearHistory() {
    val activity = owner.currentActivity ?: return
    val colors = NativeDialogs.colors(palette)
    val dialog = NativeDialogs.builder(activity, colors)
      .setTitle("Clear local history?")
      .setMessage("Only this phone's plaza messages will be removed. They cannot be downloaded again.")
      .setNegativeButton("Cancel", null)
      .setPositiveButton("Clear history") { _, _ ->
        NativePlazaHistoryActions.clearAndSnapshot(context, sessionOwnerId, sessionPlazaId) { _, error ->
          post {
            if (error != null) android.widget.Toast.makeText(context, error.message ?: "Could not clear history", android.widget.Toast.LENGTH_LONG).show()
            else reloadNativeState()
          }
        }
      }.create()
    dialog.show()
    NativeDialogs.style(dialog, colors, destructive = true)
  }

  private fun emit(action: String, extra: Map<String, Any> = emptyMap()) {
    dispatchOnAction(mapOf("source" to "toolbar", "action" to action) + extra)
  }
  private fun openInfo() {
    val location = IntArray(2)
    avatar.getLocationOnScreen(location)
    emit("info", mapOf("name" to currentPlazaName(), "originX" to location[0], "originY" to location[1], "originWidth" to avatar.width))
  }
  private fun currentPlazaName() = model.optString("plazaName").trim().ifBlank { "Public plaza" }
  private fun formatPlazaTitle(name: String): String = "#${name.trim().replace(Regex("^#+\\s*"), "").ifBlank { "Plaza" }}"
  private fun color(key: String, fallback: String) = runCatching { Color.parseColor(palette.optString(key, fallback)) }.getOrDefault(Color.parseColor(fallback))
  private fun rounded(color: Int, radius: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }
  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
  private val plazaDirectoryListener: () -> Unit = { post { if (isAttachedToWindow) scheduleNativeStateReload() }; Unit }
  private val badgeTick = object : Runnable {
    override fun run() {
      if (!isAttachedToWindow) return
      entityBadge.update("plaza", model.optBoolean("joined") && NativeLanTransportDispatch.isPlazaOnline(sessionOwnerId), color("background", "#DDE7F1"))
      postDelayed(this, 2000L)
    }
  }
  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    removeCallbacks(badgeTick); post(badgeTick)
    NativeChatChanges.subscribe(this, context) { scheduleNativeStateReload() }
    NativePlazaDirectory.subscribe(plazaDirectoryListener)
    reloadNativeState()
  }
  override fun onDetachedFromWindow() {
    removeCallbacks(badgeTick)
    attachmentPanel.dismiss(false)
    sessionGeneration++
    stateRefreshHandler.removeCallbacks(stateRefresh)
    NativeChatChanges.unsubscribe(this)
    NativePlazaDirectory.unsubscribe(plazaDirectoryListener)
    super.onDetachedFromWindow()
  }
}
