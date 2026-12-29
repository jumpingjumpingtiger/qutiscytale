package expo.modules.chatthread

import android.content.Context
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ImageView
import android.widget.TextView
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import expo.modules.lantransport.NativeRoomPresentation
import org.json.JSONObject

/** Room expand/share-pane state stays native; secrets are never logged or persisted here. */
class NativeRoomCardView(context: Context, appContext: AppContext) : ExpoView(context, appContext) {
  override val shouldUseAndroidLayout = true
  private val onAction by EventDispatcher()
  internal var onActionSink: ((Map<String, Any>) -> Unit)? = null
  internal var onReadySink: (() -> Unit)? = null
  private fun dispatchOnAction(event: Map<String, Any>) {
    onActionSink?.invoke(event) ?: onAction(event)
  }
  private val onContentSize by EventDispatcher()
  private val card = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), dp(12)) }
  private val header = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL; isFocusable = true }
  private val headerIcon = MeSectionStyle.icon(context)
  private val headerTitle = MeSectionStyle.title(context)
  private val headerArrow = TextView(context).apply {
    textSize = 24f; gravity = Gravity.CENTER
    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
  }
  private val hint = TextView(context).apply { textSize = 13f }
  private val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
  private val explanation = TextView(context).apply { textSize = 13f; setPadding(0, dp(8), 0, dp(8)) }
  private val panes = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
  private val qr = NativeQrCodeView(context, appContext)
  private val secret = TextView(context).apply { textSize = 20f; gravity = Gravity.CENTER; setTextIsSelectable(true); setPadding(dp(12), dp(12), dp(12), dp(12)) }
  private val stageAction = TextView(context).apply { gravity = Gravity.CENTER; minHeight = dp(44); isFocusable = true }
  private val paneToggle = TextView(context).apply { gravity = Gravity.CENTER; minHeight = dp(44); isFocusable = true }
  private val actions = LinearLayout(context)
  private val error = TextView(context).apply { textSize = 13f }
  private var model = JSONObject()
  private var lastModelRaw = ""
  private var expanded = false
  private var showSecret = false
  private var lastHeight = 0
  private var ownerId = ""
  private var record: JSONObject? = null
  private var copyFeedback = false
  private var modelGeneration = 0
  private var roomPrefix = "—"
  init {
    header.addView(headerIcon, MeSectionStyle.iconParams(context))
    header.addView(headerTitle, LinearLayout.LayoutParams(0, -1, 1f))
    header.addView(headerArrow, LinearLayout.LayoutParams(dp(48), -1))
    addView(card, ViewGroup.LayoutParams(-1, -2))
    card.addView(header, LinearLayout.LayoutParams(-1, dp(MeSectionStyle.HEIGHT))); card.addView(hint); card.addView(body)
    body.addView(actions, LinearLayout.LayoutParams(-1, dp(64)).apply { topMargin = dp(8) })
    body.addView(explanation); body.addView(panes, LinearLayout.LayoutParams(-1, -2))
    panes.addView(qr, LinearLayout.LayoutParams(dp(184), dp(184))); panes.addView(secret, LinearLayout.LayoutParams(-1, -2))
    val paneActions = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    paneActions.addView(stageAction, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(3) })
    paneActions.addView(paneToggle, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(3) })
    panes.addView(paneActions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
    for (button in listOf(stageAction, paneToggle)) {
      button.minHeight = dp(48)
      button.textSize = 13f
      button.setPadding(dp(6), dp(4), dp(6), dp(4))
    }
    body.addView(error)
    header.setOnClickListener { expanded = !expanded; render() }
    paneToggle.setOnClickListener { showSecret = !showSecret; render() }
    stageAction.setOnClickListener {
      if (showSecret && canRevealSecret()) {
        val value = record?.optString("secret").orEmpty()
        if (value.isNotBlank()) {
          (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
            .setPrimaryClip(ClipData.newPlainText("Room passphrase", value))
          copyFeedback = true
          render()
          postDelayed({ copyFeedback = false; render() }, 1000)
        }
      } else emit("share")
    }
  }
  fun setModel(raw: String?) {
    if (raw == lastModelRaw) return
    lastModelRaw = raw.orEmpty()
    val next = JSONObject(raw ?: "{}")
    if (next.optString("ownerId") != ownerId) { ownerId = next.optString("ownerId"); roomPrefix = "—"; expanded = false; showSecret = false }
    model = next
    val generation = ++modelGeneration
    var readReady = false
    var prefixReady = false
    fun notifyReady() { if (readReady && prefixReady) onReadySink?.invoke() }
    NativeRoomPresentation.read { rawRecord -> post {
      if (generation != modelGeneration) return@post
      val previousActive = isActive(record)
      record = rawRecord?.let { runCatching { JSONObject(it) }.getOrNull() }
      if (!previousActive && isActive(record)) expanded = true
      render()
      readReady = true
      notifyReady()
    } }
    NativeRoomPresentation.prefix { prefix -> post {
      if (generation != modelGeneration) return@post
      prefixReady = true
      if (roomPrefix == prefix) { notifyReady(); return@post }
      roomPrefix = prefix
      render()
      notifyReady()
    } }
  }
  private var renderedControls = ""
  private fun render() {
    val palette = model.optJSONObject("palette") ?: JSONObject()
    fun color(key: String, fallback: String) = runCatching { Color.parseColor(palette.optString(key, fallback)) }.getOrDefault(Color.parseColor(fallback))
    val foreground = color("text", "#182334"); val secondary = color("textSecondary", "#68788E"); val tint = color("tint", "#187A58")
    card.background = GradientDrawable().apply { setColor(color("backgroundElement", "#F0F4F8")); cornerRadius = dp(16).toFloat() }
    val state = roomState(); val active = state.startsWith("active_"); val canReveal = canRevealSecret()
    if (!canReveal) showSecret = false
    val baseTitle = model.optString("title", "Room").substringBefore(" · ")
    headerTitle.text = baseTitle
    headerTitle.setTextColor(foreground)
    headerIcon.setImageDrawable(ProfileActionIconDrawable("room", tint, dp(MeSectionStyle.ICON)))
    headerArrow.text = if (expanded) "⌄" else "›"
    headerArrow.setTextColor(secondary)
    header.contentDescription = "$baseTitle, ${if (expanded) "Collapse" else "Expand"}"
    hint.text = if (active) {
      "Active until ${expiryText()}" + if (roomPrefix != "—") " · $roomPrefix" else ""
    } else when (state) { "off" -> "Off · Default LAN cohort"; "expired" -> "Expired"; else -> "Off · Default LAN cohort" }
    hint.setTextColor(secondary); hint.visibility = VISIBLE
    body.visibility = if (expanded) VISIBLE else GONE
    explanation.text = NativeUiStrings.display(when (state) {
      "off" -> "Create a temporary room or scan a room QR."
      "expired" -> "Generate a new passphrase or scan another device’s QR."
      "active_imported" -> "Joined via QR."
      else -> "Share this QR with people on the same Wi-Fi."
    })
    explanation.setTextColor(secondary)
    panes.visibility = if (active) VISIBLE else GONE
    qr.setValue(qrPayload()); qr.visibility = if (showSecret) GONE else VISIBLE
    secret.text = if (canReveal) record?.optString("secret").orEmpty() else ""; secret.setTextColor(foreground); secret.visibility = if (showSecret) VISIBLE else GONE
    stageAction.text = NativeUiStrings.display(if (showSecret) if (copyFeedback) "Copied" else "Copy passphrase" else "Share QR")
    val actionFill = color("tintMuted", "#DCEEFF")
    stageAction.setTextColor(NativeUiStyle.textOn(tint, actionFill)); stageAction.compoundDrawablePadding = dp(1)
    stageAction.setCompoundDrawablesRelativeWithIntrinsicBounds(ProfileActionIconDrawable(if (showSecret) "copy" else "share", tint, dp(18)), null, null, null)
    stageAction.background = GradientDrawable().apply { setColor(color("tintMuted", "#DCEEFF")); cornerRadius = dp(10).toFloat() }
    paneToggle.text = NativeUiStrings.display(if (showSecret) "Show QR" else "Show passphrase")
    paneToggle.setTextColor(NativeUiStyle.textOn(tint, actionFill)); paneToggle.compoundDrawablePadding = dp(1)
    paneToggle.setCompoundDrawablesRelativeWithIntrinsicBounds(ProfileActionIconDrawable(if (showSecret) "qr" else "eye", tint, dp(18)), null, null, null)
    paneToggle.background = GradientDrawable().apply { setColor(color("tintMuted", "#DCEEFF")); cornerRadius = dp(10).toFloat() }
    paneToggle.visibility = if (canReveal) VISIBLE else GONE
    val choices = when { state == "off" -> listOf("enable" to "Enable", "scan" to "Scan"); state == "expired" -> listOf("new" to "New", "scan" to "Scan", "off" to "Off"); canReveal -> listOf("scan" to "Scan", "new" to "New", "off" to "Off"); else -> listOf("scan" to "Scan", "off" to "Off") }
    val controlKey = "$state:$palette:${NativeUiStrings.version}"
    val controlsChanged = renderedControls != controlKey
    renderedControls = controlKey
    while (actions.childCount > choices.size) actions.removeViewAt(actions.childCount - 1)
    choices.forEachIndexed { index, (id, label) ->
      val actionColor = if (id == "off") color("danger", "#BB3333") else tint
      val tile = actions.getChildAt(index) as? TextView ?: TextView(context).also {
        actions.addView(it, LinearLayout.LayoutParams(0, -1, 1f).apply { setMargins(dp(3), 0, dp(3), 0) })
      }
      tile.isEnabled = !model.optBoolean("busy")
      tile.alpha = if (tile.isEnabled) 1f else .55f
      if (!controlsChanged) return@forEachIndexed
      tile.apply {
        text = NativeUiStrings.display(label); textSize = 13f; gravity = Gravity.CENTER; compoundDrawablePadding = dp(3)
        setPadding(dp(6), dp(6), dp(6), dp(6))
        val icon = when (id) { "enable", "new" -> "refresh"; "scan" -> "scan"; else -> "close" }
        setCompoundDrawables(null, ProfileActionIconDrawable(icon, actionColor, dp(20)), null, null)
        centerVerticalIconLabel()
        val fill = if (id == "off") color("dangerSurface", "#FCE8E6") else color("tintMuted", "#DCEEFF")
        setTextColor(NativeUiStyle.textOn(actionColor, fill))
        background = actionSurface(fill, actionColor, dp(12))
        isFocusable = true
        setOnClickListener { emit(id) }
      }
    }
    error.text = model.optString("error"); error.setTextColor(color("danger", "#BB3333")); error.visibility = if (error.text.isBlank()) GONE else VISIBLE
    requestLayout()
  }
  override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
    super.onLayout(changed, l, t, r, b)
    card.measure(MeasureSpec.makeMeasureSpec(r - l, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)); val height = card.measuredHeight; card.layout(0, 0, r - l, height)
    if (height != lastHeight) { lastHeight = height; if (onActionSink == null) onContentSize(mapOf("height" to height / resources.displayMetrics.density)) }
  }
  private fun emit(action: String) { dispatchOnAction(mapOf("action" to action)) }
  private fun roomState(): String {
    val value = record ?: return "off"
    if (!value.optBoolean("enabled")) return "off"
    if (value.optLong("expiresAt") <= System.currentTimeMillis()) return "expired"
    return if (value.optString("origin") == "imported") "active_imported" else "active_local"
  }
  private fun isActive(value: JSONObject?): Boolean = value?.optBoolean("enabled") == true && value.optLong("expiresAt") > System.currentTimeMillis()
  private fun canRevealSecret(): Boolean = roomState() == "active_local"
  private fun expiryText(): String = java.text.DateFormat.getDateTimeInstance().format(java.util.Date(record?.optLong("expiresAt") ?: 0L))
  private fun qrPayload(): String {
    val value = record ?: return ""
    if (!isActive(value)) return ""
    return JSONObject().put("v", 1).put("kind", "room_passphrase").put("mode", value.optString("mode"))
      .put("secret", value.optString("secret")).put("expiresAt", value.optLong("expiresAt")).toString()
  }
  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
