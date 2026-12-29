package expo.modules.chatthread

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.view.Gravity
import org.telegram.ui.ActionBar.ActionBarLayout
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnPreDraw
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import org.json.JSONObject

/** Transparent route anchor. The Activity owns the actual page and its motion. */
class NativeHostedPageView(context: Context, private val owner: AppContext) : ExpoView(context, owner) {
  private val onPageEvent by EventDispatcher()
  private var kind = ""
  private var model = "{}"
  private var command = "{}"
  private var active = false
  private var activity: Activity? = null
  private var frame: PageFrame? = null
  private var body: View? = null
  private var maskButton: android.widget.ImageButton? = null
  private var ready = false
  private var presented = false
  private var revealPending = false
  private var lightBars = true
  private var closing = false
  private var closeDelivered = false
  private var pageMotion: TelegramPageMotion? = null
  private val reconcile = Runnable { updatePage() }
  private var retainedOwner: LifecycleOwner? = null
  private val retainedObserver = object : DefaultLifecycleObserver {
    override fun onDestroy(owner: LifecycleOwner) { release() }
  }

  fun setKind(value: String?) {
    val next = value.orEmpty()
    if (kind != next) { release(); closeDelivered = false; kind = next; acknowledgeFocus() }
    schedule()
  }
  fun setModel(value: String?) {
    model = value ?: "{}"
    runCatching { JSONObject(model).optJSONObject("palette") }.getOrNull()?.let(AvatarBitmapCache::setPalette)
    schedule()
  }
  fun setCommand(value: String?) { command = value ?: "{}"; schedule() }
  fun setActive(value: Boolean) {
    active = value
    acknowledgeFocus()
    schedule()
  }
  private fun acknowledgeFocus() {
    if (active && kind.startsWith("root-")) owner.currentActivity?.let {
      NativeActivityPageHost.acknowledgeTab(it, kind.removePrefix("root-"))
    }
  }

  private fun selected(host: Activity): Boolean = if (kind.startsWith("root-"))
    NativeActivityPageHost.tabActive(host, kind.removePrefix("root-"), active)
  else active

  private fun switchTab(host: Activity, key: String) {
    NativeActivityPageHost.requestTab(host, key)
    event("action", mapOf("source" to "tab", "action" to "tab", "id" to key))
  }
  private fun schedule() { removeCallbacks(reconcile); post(reconcile) }
  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    closeDelivered = false
    retainedOwner?.lifecycle?.removeObserver(retainedObserver)
    retainedOwner = null
    schedule()
  }
  override fun onDetachedFromWindow() {
    removeCallbacks(reconcile)
    if (kind.startsWith("root-") && presented && frame?.visibility == View.VISIBLE &&
      activity?.isFinishing == false && activity?.isDestroyed == false) {
      retainedOwner = activity as? LifecycleOwner
      retainedOwner?.lifecycle?.addObserver(retainedObserver)
    } else release()
    super.onDetachedFromWindow()
  }

  private fun event(name: String, data: Map<String, Any?> = emptyMap()) {
    onPageEvent(mapOf("name" to name, "data" to data))
  }

  private fun updatePage() {
    if (!isAttachedToWindow || closeDelivered || closing) return
    val host = owner.currentActivity ?: return
    if (host.isFinishing || host.isDestroyed) return
    if (!selected(host)) {
      if (!presented && kind.startsWith("root-")) release()
      // The next Activity page covers this one only after its first layout is ready.
      return
    }
    if (command == "close" && !kind.startsWith("root-") && kind != "onboarding") {
      if (frame != null) close()
      else { closeDelivered = true; event("closed") }
      return
    }
    val existing = frame
    if (frame == null) {
      val page = createBody(host) ?: return
      activity = host
      body = page
      val container = PageFrame(host)
      if (!kind.startsWith("root-") && kind != "onboarding") {
        container.slide = TelegramBackSlide(container, prepare = {
          if (!presented || closing || frame !== container || pageMotion != null ||
            backGuardAction().isNotBlank() ||
            container.visibility != View.VISIBLE ||
            ViewCompat.getRootWindowInsets(container)?.isVisible(WindowInsetsCompat.Type.ime()) == true) null
          else container to { show: Boolean ->
            if (show) NativeActivityPageHost.revealUnderlay(host, container)
            else NativeActivityPageHost.hideUnderlay(host, container)
          }
        }, close = { close() })
      }
      frame = container
      val palette = runCatching { JSONObject(model).optJSONObject("palette") }.getOrNull() ?: JSONObject()
      val background = runCatching { Color.parseColor(palette.optString("background", "#DDE7EF")) }.getOrDefault(Color.parseColor("#DDE7EF"))
      container.setBackgroundColor(background)
      val fullBleed = kind.startsWith("root-") || kind in setOf("onboarding", "plaza", "plaza-info", "profile", "members", "member-profile", "scan", "share", "profile-search")
      if (!fullBleed) {
        val title = JSONObject(model).optString("pageTitle").ifBlank {
          if (kind in setOf("migration", "settings", "invite")) JSONObject(model).optString("title") else ""
        }.ifBlank {
          when (kind) {
            "plaza-search" -> "Search plaza"
            "group-create" -> "Create group"
            "files" -> "Files"
            "chat-search" -> "Search messages"
            "settings" -> "Settings"
            "invite" -> "Group invite"
            "choice" -> "Options"
            else -> "Device migration"
          }
        }
        val ink = runCatching { Color.parseColor(palette.optString("text", "#182334")) }.getOrDefault(Color.BLACK)
        val tint = runCatching { Color.parseColor(palette.optString("tint", "#187A58")) }.getOrDefault(Color.BLUE)
        val headerAction = JSONObject(model).optString("headerAction")
        container.addView(TextView(host).apply {
          text = title; textSize = 20f; gravity = Gravity.CENTER_VERTICAL
          setTextColor(ink); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        }, FrameLayout.LayoutParams(-1, dp(52)).apply {
          leftMargin = dp(56); rightMargin = if (kind == "files" || headerAction.isNotBlank()) dp(56) else dp(12)
        })
        container.addView(ImageView(host).apply {
          scaleType = ImageView.ScaleType.CENTER
          setImageDrawable(ProfileActionIconDrawable("back", ink, dp(24)))
          contentDescription = "Back"; isFocusable = true
          this.background = actionSurface(Color.TRANSPARENT, ink, dp(24))
          setOnClickListener { requestClose() }
        }, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.START))
        if (kind == "files") {
          container.addView(ImageView(host).apply {
            scaleType = ImageView.ScaleType.CENTER
            setImageDrawable(ProfileActionIconDrawable("help", tint, dp(22)))
            contentDescription = "Help"; isFocusable = true
            this.background = actionSurface(Color.TRANSPARENT, tint, dp(24))
            setOnClickListener { event("action", mapOf("action" to "help", "id" to "")) }
          }, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.END))
        }
        if (headerAction == "mask") {
          maskButton = android.widget.ImageButton(host).apply {
            scaleType = ImageView.ScaleType.CENTER
            setPadding(0, 0, 0, 0)
            setOnClickListener { event("action", mapOf("id" to "mask")) }
            container.addView(this, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.END).apply {
              marginEnd = dp(8)
              topMargin = dp(2)
            })
          }
        } else if (headerAction.isNotBlank()) {
          container.addView(TextView(host).apply {
            if (headerAction == "add") {
              setCompoundDrawables(null, ProfileActionIconDrawable("plus", tint, dp(24)), null, null)
              contentDescription = "Add"
            } else text = headerAction
            textSize = 22f; gravity = Gravity.CENTER
            setTextColor(tint); isFocusable = true
            this.background = actionSurface(Color.TRANSPARENT, tint, dp(24))
            setOnClickListener { event("action", mapOf("id" to headerAction)) }
          }, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.END))
        }
      }
      container.addView(page, FrameLayout.LayoutParams(-1, -1).apply { if (!fullBleed) topMargin = dp(52) })
      ViewCompat.setOnApplyWindowInsetsListener(container) { view, insets ->
        val bars = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars())
        val ime = if (kind == "plaza") 0 else insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
        // Plaza owns its system bar and IME insets in NativePlazaPageView.
        // Applying them to both containers offsets the toolbar and composer twice.
        if (kind == "plaza") view.setPadding(0, 0, 0, 0)
        else view.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime))
        insets
      }
      container.alpha = 0f
      val light = androidx.core.graphics.ColorUtils.calculateLuminance(background) > .5
      lightBars = light
      val rootKey = kind.takeIf { it.startsWith("root-") }?.removePrefix("root-")
      val immediate = kind == "onboarding"
      NativeActivityPageHost.attach(host, container, light, rootKey = rootKey, staged = !immediate,
        backProgress = { container.slide?.progress(it) },
        backCancelled = { container.slide?.cancel() },
        onSuspended = { container.slide?.reset() },
        activateTab = if (rootKey == null) null else ({
          if (isAttachedToWindow && frame === container && presented) {
            if (active) NativeActivityPageHost.acknowledgeTab(host, rootKey)
            updatePage()
          }
        }),
        retireRoot = if (rootKey != null) { { if (!isAttachedToWindow) release() } } else null,
        handlesBack = { kind != "onboarding" && (rootKey == null || NativeActivityPageHost.hasPreviousTab(host)) }) {
        if (rootKey != null) NativeActivityPageHost.previousTab(host)?.let {
          switchTab(host, it)
        }
        else requestClose()
      }
      ViewCompat.requestApplyInsets(container)
      if (immediate) { container.alpha = 1f; ready = true; presented = true }
      // Plaza data may still be loading on the first visit. Present its
      // native shell after layout; waiting for the feed's pre-draw while
      // the host is invisible can leave the first navigation staged forever.
      else if (rootKey == null && kind !in setOf("profile") &&
        !(kind == "settings" && JSONObject(model).optBoolean("nativeIdentityDirectory"))) container.doOnPreDraw { reveal() }
    } else {
      val palette = runCatching { JSONObject(model).optJSONObject("palette") }.getOrNull() ?: JSONObject()
      val background = runCatching { Color.parseColor(palette.optString("background", "#DDE7EF")) }.getOrDefault(Color.parseColor("#DDE7EF"))
      lightBars = androidx.core.graphics.ColorUtils.calculateLuminance(background) > .5
      frame?.let { page ->
        page.setBackgroundColor(background)
        activity?.let { NativeActivityPageHost.updateSystemBars(it, page, background, lightBars) }
      }
      if (!presented && ready) reveal()
    }
    maskButton?.let { button ->
      val data = JSONObject(model)
      val masked = data.optBoolean("masked", true)
      val palette = data.optJSONObject("palette")
      fun tone(key: String, fallback: String) =
        runCatching { Color.parseColor(palette?.optString(key, fallback) ?: fallback) }.getOrDefault(Color.parseColor(fallback))
      val fill = tone("tintMuted", "#DCEEFF")
      val ink = NativeUiStyle.textOn(tone("tint", "#3390EC"), fill)
      val label = data.optString("maskLabel", if (masked) "Show details" else "Hide details")
      val state = Triple(masked, fill, ink)
      if (button.tag != state) {
        button.tag = state
        button.background = actionSurface(fill, ink, dp(14))
        button.setImageDrawable(ProfileActionIconDrawable(if (masked) "eye" else "eyeoff", ink, dp(22)))
      }
      if (button.contentDescription != label) button.contentDescription = label
    }
    when (val page = body) {
      is NativePlazaPageView -> { page.setModel(model); page.setScrollCommand(command) }
      is NativePlazaSearchView -> page.setModel(model)
      is NativeGroupCreateView -> page.setModel(model)
      is NativeFileListView -> page.setModel(model)
      is NativeMigrationView -> page.setModel(model)
      is NativeChatMessageSearchView -> page.setModel(model)
      is NativeProfileRouteView -> page.setModel(model)
      is NativeGroupMembersView -> page.setModel(model)
      is NativeGroupMemberProfileView -> page.setModel(model)
      is NativeSettingsListView -> page.setModel(model)
      is NativeGroupInviteView -> page.setModel(model)
      is NativePlazaInfoPage -> page.setModel(model)
      is NativeScanPage -> page.setModel(model)
      is NativeChoiceListView -> page.setModel(model)
      is NativeProfileSheetView -> page.setModel(model)
      is NativeProfileSearchView -> page.setModel(model)
      is NativeRootTabPage -> page.setModel(model)
    }
    if (existing != null && frame === existing && presented) NativeActivityPageHost.show(host, existing, lightBars)
  }

  private fun createBody(host: Activity): View? = when (kind) {
    "root-chats", "root-discover", "root-contacts", "root-groups", "root-me" ->
      NativeRootTabPage(host, owner, kind.removePrefix("root-"),
        emit = { source, data ->
          if (source == "tab") switchTab(host, data.getValue("id") as String)
          else event("action", data + ("source" to source))
        },
        onContentReady = { reveal() })
    "plaza" -> NativePlazaPageView(host, owner).apply {
      onActionSink = { if (it["source"] == "toolbar" && it["action"] == "back") close() else event("action", it) }
      onReadySink = { reveal(); event("ready", it) }
    }
    "plaza-info" -> NativePlazaInfoPage(host, owner, { name, data -> event(name, data) }) { close() }
    "plaza-search" -> NativePlazaSearchView(host, owner).apply { onResult = { event("action", mapOf("id" to it)) } }
    "group-create" -> NativeGroupCreateView(host, owner).apply { onActionSink = { event("action", it) } }
    "files" -> NativeFileListView(host, owner).apply { onActionSink = { event("action", it) } }
    "migration" -> NativeMigrationView(host, owner).apply { onActionSink = { event("action", it) } }
    "chat-search" -> NativeChatMessageSearchView(host, owner).apply { onActionSink = { event("action", it) } }
    "profile" -> NativeProfileRouteView(host, owner).apply {
      onReadySink = { reveal() }
      onActionSink = { if (it["action"] == "back") close() else event("action", it) }
      onProfileActionSink = { event("profile-action", it) }
    }
    "members" -> NativeGroupMembersView(host, owner).apply {
      onActionSink = { if (it["action"] == "back") close() else event("action", it) }
    }
    "member-profile" -> NativeGroupMemberProfileView(host, owner).apply {
      onActionSink = { if (it["action"] == "back") close() else event("action", it) }
    }
    "settings" -> NativeSettingsListView(host, owner).apply {
      onActionSink = { event("action", it) }
      onReadySink = { reveal() }
    }
    "onboarding" -> NativeSettingsListView(host, owner).apply { onActionSink = { event("action", it) } }
    "invite" -> NativeGroupInviteView(host, owner).apply { onActionSink = { event("action", it) } }
    "scan" -> NativeScanPage(host, owner, { name, data -> event(name, data) }) { close() }
    "choice" -> NativeChoiceListView(host, owner).apply { onSelectSink = { event("action", it) } }
    "share" -> NativeProfileSheetView(host, owner).apply {
      hosted = true
      onActionSink = { if (it["action"] == "close") close() else event("action", it) }
    }
    "profile-search" -> NativeProfileSearchView(host, owner).apply {
      hosted = true
      onActionSink = { if (it["action"] == "close") close() else event("action", it) }
    }
    else -> null
  }

  private fun reveal() {
    val page = frame ?: return
    if (presented || revealPending || closing) return
    ready = true
    if (!selected(activity ?: return)) return
    revealPending = true
    page.doOnPreDraw {
      // Android 11 can traverse a stale child array if the Activity's
      // children are reordered from inside a pre-draw traversal.
      page.post {
        revealPending = false
        val host = activity ?: return@post
        if (frame !== page || closing || !selected(host)) return@post
        NativeActivityPageHost.show(host, page, lightBars)
        presented = true
        (body as? NativePlazaInfoPage)?.onProfileEntering()
        if (kind.startsWith("root-")) {
          page.translationX = 0f
          page.alpha = 1f
          return@post
        }
        page.translationX = ChatMotion.travel(page)
        page.alpha = 1f
        if (ChatMotion.animationsEnabled()) {
          NativeActivityPageHost.revealUnderlay(host, page)
          pageMotion?.cancel()
          pageMotion = TelegramPageMotion(page, 0f, 1f, ChatMotion.CHAT_ENTER) {
            pageMotion = null
            NativeActivityPageHost.hideUnderlay(host, page)
          }
            .also { it.start() }
        } else page.translationX = 0f
      }
    }
  }

  private fun backGuardAction(): String =
    if (kind == "migration") runCatching { JSONObject(model).optString("backGuardAction") }.getOrDefault("") else ""

  private fun requestClose() {
    if ((body as? NativePlazaPageView)?.dismissAttachments() == true) return
    if ((body as? NativePlazaPageView)?.closePostDetail() == true) return
    val action = backGuardAction()
    if (action.isNotBlank()) event("action", mapOf("id" to action)) else close()
  }

  private fun close() {
    val page = frame ?: return
    if (closing) return
    page.slide?.commit()
    closing = true
    page.retiring = true
    activity?.let { NativeActivityPageHost.revealUnderlay(it, page) }
    pageMotion?.cancel()
    pageMotion = null
    page.animate().cancel()
    val finish = { closeDelivered = true; release(); event("closed") }
    if (!ChatMotion.animationsEnabled()) finish()
    else pageMotion = TelegramPageMotion(page, ChatMotion.travel(page), 0f,
      ChatMotion.exitDuration(page, page.translationX, ChatMotion.travel(page))) {
      pageMotion = null
      finish()
    }.also { it.start() }
  }

  private fun release() {
    retainedOwner?.lifecycle?.removeObserver(retainedObserver)
    retainedOwner = null
    val page = frame ?: return
    page.retiring = true
    page.slide?.reset()
    pageMotion?.cancel()
    pageMotion = null
    page.animate().withEndAction(null).cancel()
    val host = activity
    // Route detachment can itself occur while React is traversing the view
    // tree. Remove Activity-owned children on the next main-loop turn.
    android.os.Handler(android.os.Looper.getMainLooper()).post {
      host?.let { NativeActivityPageHost.detach(it, page) }
      page.removeAllViews()
    }
    maskButton = null
    frame = null; body = null; activity = null; ready = false; presented = false; revealPending = false; closing = false
  }

  private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()

  private class PageFrame(context: Context) : ActionBarLayout(context)
}
