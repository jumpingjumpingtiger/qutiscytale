package expo.modules.chatthread

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import expo.modules.kotlin.AppContext
import org.json.JSONObject

/** Activity-hosted tab root. Route changes mirror selection for deep links and business actions. */
internal class NativeRootTabPage(
  context: Context,
  private val owner: AppContext,
  private val tab: String,
  private val emit: (String, Map<String, Any>) -> Unit,
  private val onContentReady: () -> Unit = {},
) : LinearLayout(context) {
  private val content = LinearLayout(context).apply { orientation = VERTICAL }
  private val bar = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
  private val tabs = listOf("chats", "discover", "contacts", "groups", "me")
  private val items = mutableMapOf<String, Pair<ImageView, TextView>>()
  private val badges = mutableMapOf<String, TextView>()
  private val iconTones = mutableMapOf<String, Int>()
  private val badgeTones = mutableMapOf<String, Int>()
  private var settingsTone: Int? = null
  private var lastModel = ""
  private var directory: NativeDirectoryView? = null
  private var conversations: NativeConversationListView? = null
  private var notices: NativeNoticeBannerView? = null
  private var identity: NativeMeSummaryView? = null
  private var cohort: NativeMeSummaryView? = null
  private var room: NativeRoomCardView? = null
  private var banner: NativeSponsoredBannerView? = null
  private var rewardPrompt: android.app.AlertDialog? = null

  private fun confirmReward() {
    if (!isShown || rewardPrompt != null) return
    val model = JSONObject(lastModel)
    val colors = NativeDialogs.colors(model.optJSONObject("palette") ?: JSONObject())
    val builder = NativeDialogs.builder(context, colors)
    if (model.optBoolean("rewardAvailable")) {
      builder.setTitle("Hide sponsored banner?")
        .setMessage("Watch a short rewarded ad to hide this banner until tonight (23:59:59).")
        .setNegativeButton(android.R.string.cancel, null)
        .setPositiveButton("Continue") { _, _ ->
          if (isShown) emit("banner", mapOf("action" to "reward"))
        }
    } else {
      builder.setTitle("Sponsored banner")
        .setMessage("Rewarded ads are not available in this build, so the banner cannot be hidden yet.")
        .setPositiveButton(android.R.string.ok, null)
    }
    val dialog = builder.create()
    dialog.setOnDismissListener { if (rewardPrompt === dialog) rewardPrompt = null }
    rewardPrompt = dialog
    dialog.show()
    NativeDialogs.style(dialog, colors)
  }

  override fun onDetachedFromWindow() {
    rewardPrompt?.dismiss()
    rewardPrompt = null
    super.onDetachedFromWindow()
  }
  private var actions: NativeMeActionsView? = null
  private var meHeader: LinearLayout? = null
  private var cohortModel = ""
  private var directoryReady = false
  private var noticeReady = tab !in setOf("contacts", "groups")
  private var contentReady = false
  private var roomReady = false
  private var meModelReady = false

  private fun checkContentReady() {
    val ready = if (tab == "me") roomReady && meModelReady else directoryReady && noticeReady
    if (!contentReady && ready) {
      contentReady = true
      onContentReady()
    }
  }

  init {
    orientation = VERTICAL
    addView(content, LayoutParams(-1, 0, 1f))
    addView(bar, LayoutParams(-1, dp(56)))
    when (tab) {
      "chats" -> {
        conversations = NativeConversationListView(context, owner).apply {
          onDataReady = { directoryReady = true; checkContentReady() }
          onRowActionSink = { emit("row", it) }
        }
        content.addView(conversations, LayoutParams(-1, -1))
      }
      "contacts", "groups", "discover" -> {
        if (tab != "discover") {
          notices = NativeNoticeBannerView(context, owner).apply {
            onReadySink = { noticeReady = true; checkContentReady() }
            onActionSink = { emit("notice", it) }
            onDismissedSink = { emit("notice-dismissed", it) }
          }
          content.addView(notices, LayoutParams(-1, -2))
        }
        directory = NativeDirectoryView(context, owner).apply {
          onDataReady = { directoryReady = true; checkContentReady() }
          onRowActionSink = { emit("row", it) }
          onControlActionSink = { emit("control", it) }
          setMode(tab)
        }
        content.addView(directory, LayoutParams(-1, 0, 1f))
      }
      "me" -> buildMe()
    }
    tabs.forEach { id ->
      val cell = LinearLayout(context).apply {
        orientation = VERTICAL
        gravity = Gravity.CENTER
        isFocusable = true
        setOnClickListener { if (id != tab) emit("tab", mapOf("action" to "tab", "id" to id)) }
      }
      val iconFrame = FrameLayout(context)
      val icon = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER }
      iconFrame.addView(icon, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER))
      val badge = TextView(context).apply {
        textSize = 9f; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
        visibility = GONE; minWidth = dp(16); minHeight = dp(16)
        setPadding(dp(3), 0, dp(3), 0)
      }
      iconFrame.addView(badge, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END))
      val label = TextView(context).apply {
        textSize = 11f; gravity = Gravity.CENTER; maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
      }
      cell.addView(iconFrame, LayoutParams(dp(38), dp(27)))
      cell.addView(label, LayoutParams(-1, dp(18)))
      bar.addView(cell, LayoutParams(0, -1, 1f))
      items[id] = icon to label
      badges[id] = badge
    }
  }

  private fun buildMe() {
    val header = LinearLayout(context).apply {
      RootTabHeaderStyle.header(this)
    }
    meHeader = header
    header.addView(TextView(context).apply {
      text = "Me"; RootTabHeaderStyle.title(this)
    }, LayoutParams(0, dp(RootTabHeaderStyle.HEIGHT), 1f))
    header.addView(TextView(context).apply {
      gravity = Gravity.CENTER; contentDescription = "Settings"
      isFocusable = true
      setOnClickListener { emit("me", mapOf("action" to "settings")) }
    }, LayoutParams(dp(RootTabHeaderStyle.ACTION), dp(RootTabHeaderStyle.ACTION)))
    content.addView(header, LayoutParams(-1, dp(RootTabHeaderStyle.HEIGHT)))
    val column = LinearLayout(context).apply {
      orientation = VERTICAL
      setPadding(dp(16), dp(8), dp(16), dp(24))
    }
    val scroll = ScrollView(context).apply { isFillViewport = false; addView(column) }
    content.addView(scroll, LayoutParams(-1, 0, 1f))
    fun summary() = NativeMeSummaryView(context, owner).apply {
      onActionSink = { emit("me", it) }
    }
    identity = summary()
    cohort = summary()
    banner = NativeSponsoredBannerView(context, owner).apply { onActionSink = { if (it["action"] == "close") confirmReward() else emit("banner", it) } }
        room = NativeRoomCardView(context, owner).apply {
          onActionSink = { emit("room", it) }
          onReadySink = { roomReady = true; checkContentReady() }
        }
    actions = NativeMeActionsView(context, owner).apply { onActionSink = { emit("me", it) } }
    fun add(view: View?, height: Int, top: Int = 12) {
      column.addView(view, LayoutParams(-1, height).apply { topMargin = dp(top) })
    }
    add(identity, -2, 0)
    add(banner, -2)
    add(cohort, -2)
    add(room, -2)
    add(actions, dp(160))
  }

  fun setModel(raw: String) {
    if (raw == lastModel) return
    lastModel = raw
    val model = runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
    NativeUiStrings.update(model.optJSONObject("nativeLabels"))
    directory?.refreshLabels()
    conversations?.refreshLabels()
    val palette = model.optJSONObject("palette") ?: JSONObject()
    fun color(key: String, fallback: String) = runCatching { Color.parseColor(palette.optString(key, fallback)) }.getOrDefault(Color.parseColor(fallback))
    val background = color("background", "#DDE7EF")
    val foreground = color("text", "#182334")
    val secondary = color("textSecondary", "#68788E")
    setBackgroundColor(background)
    bar.setBackgroundColor(background)
    val labels = model.optJSONObject("labels") ?: JSONObject()
    val counts = model.optJSONObject("badges") ?: JSONObject()
    val icons = mapOf("chats" to "message", "discover" to "discover", "contacts" to "contacts", "groups" to "groups", "me" to "profile")
    tabs.forEach { id ->
      val tone = if (id == tab) NativeUiStyle.textOn(color("tint", "#187A58"), background)
        else NativeUiStyle.textOn(secondary, background)
      items[id]?.let { (icon, label) ->
        if (iconTones[id] != tone) {
          iconTones[id] = tone
          icon.setImageDrawable(ProfileActionIconDrawable(icons.getValue(id), tone, dp(23)))
          label.setTextColor(tone)
          (icon.parent as? View)?.background = if (id == tab) android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(color("tintMuted", "#DCEEFF"))
          } else null
        }
        val title = labels.optString(id, id.replaceFirstChar { it.uppercase() })
        if (label.text != title) label.text = title
        (icon.parent?.parent as? View)?.contentDescription = label.text
      }
      badges[id]?.apply {
        val count = counts.optInt(id)
        val nextVisibility = if (count > 0) VISIBLE else GONE
        if (visibility != nextVisibility) visibility = nextVisibility
        val nextText = if (count > 99) "99+" else count.toString()
        if (text != nextText) text = nextText
        val tone = color("tint", "#187A58")
        // Each badge owns its drawable, but count changes need no new background.
        if (badgeTones[id] != tone) {
          badgeTones[id] = tone
          this.background = actionSurface(tone, Color.WHITE, dp(8))
          setTextColor(NativeUiStyle.onFill(tone))
        }
      }
    }
    val session = model.optJSONObject("session") ?: JSONObject()
    val paletteRaw = palette.toString()
    conversations?.apply { setPalette(paletteRaw); setSessionContext(session.toString()) }
    directory?.apply { setPalette(paletteRaw); setContext(session.toString()) }
    notices?.setModel(JSONObject().put("palette", palette).put("tab", tab)
      .put("collapseGroupJoinRequests", tab == "groups").toString())
    if (tab == "me") {
      (meHeader?.getChildAt(0) as? TextView)?.text = model.optJSONObject("labels")?.optString("me", "Me") ?: "Me"
      meHeader?.getChildAt(1)?.contentDescription = NativeUiStrings.get("settings", "Settings")
      (meHeader?.getChildAt(0) as? TextView)?.setTextColor(foreground)
      (meHeader?.getChildAt(1) as? TextView)?.setTextColor(foreground)
      if (settingsTone != foreground) {
        settingsTone = foreground
        (meHeader?.getChildAt(1) as? TextView)?.setCompoundDrawables(
          ProfileActionIconDrawable("settings", foreground, dp(24)), null, null, null)
      }
      val ownerId = model.optString("ownerId")
      identity?.setModel(JSONObject().put("palette", palette).put("mode", "identity").put("ownerId", ownerId)
        .put("nickname", model.optString("nickname")).put("avatar", model.optInt("avatar", 1)).toString())
      cohortModel = JSONObject().put("palette", palette).put("mode", "cohort").put("ownerId", ownerId).toString()
      updateCohortVisibility()
      val roomState = runCatching { org.json.JSONArray(model.optString("roomRevision")) }.getOrDefault(org.json.JSONArray())
      room?.setModel(JSONObject().put("palette", palette).put("ownerId", ownerId).put("title", NativeUiStrings.display("Room"))
        .put("localeVersion", NativeUiStrings.version)
        .put("revision", model.optString("roomRevision")).put("busy", roomState.optBoolean(2) || !roomState.optBoolean(3))
        .put("error", roomState.optString(4).takeUnless { it == "null" }.orEmpty()).toString())
      banner?.visibility = if (model.optBoolean("bannerHidden")) GONE else VISIBLE
      banner?.setModel(JSONObject().put("palette", palette).put("unitId", model.optString("bannerUnit")).toString())
      actions?.setPalette(paletteRaw)
      meModelReady = !model.optBoolean("bannerPending") && ownerId.isNotBlank()
      checkContentReady()
    }
  }

  override fun onVisibilityAggregated(isVisible: Boolean) {
    super.onVisibilityAggregated(isVisible)
    updateCohortVisibility()
  }

  private fun updateCohortVisibility() {
    if (cohortModel.isBlank()) return
    cohort?.setModel(JSONObject(cohortModel).put("active", isShown).toString())
  }

  private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()

}
