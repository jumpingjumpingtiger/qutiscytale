package expo.modules.chatthread

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import expo.modules.lantransport.LanShell
import expo.modules.lantransport.LanWireMagic
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Identity/cohort masking and controls stay responsive independently of JS snapshots. */
class NativeMeSummaryView(context: Context, appContext: AppContext) : ExpoView(context, appContext) {
  override val shouldUseAndroidLayout = true
  private val onAction by EventDispatcher()
  internal var onActionSink: ((Map<String, Any>) -> Unit)? = null
  private fun dispatchOnAction(event: Map<String, Any>) {
    onActionSink?.invoke(event) ?: onAction(event)
  }
  private val onContentSize by EventDispatcher()
  private val card = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(12), dp(16), dp(16)) }
  private var model = JSONObject()
  private var renderedMode = ""
  private var renderedPalette = ""
  private var cohortValueViews = mutableMapOf<String, TextView>()
  private var cohortSlotView: TextView? = null
  private var maskActionView: ImageView? = null
  private var identityAvatar: ImageView? = null
  private var identityNicknameView: TextView? = null
  private var identityIdView: TextView? = null
  private var masked = true
  private var ownerId = ""
  private var lastHeight = 0
  private var modelGeneration = 0
  private var renderedLocaleVersion = -1
  private var refreshInFlight = AtomicBoolean(false)
  private val main = Handler(Looper.getMainLooper())
  private val cohortRefresh = object : Runnable {
    override fun run() {
      if (isAttachedToWindow && model.optString("mode") == "cohort" && model.optBoolean("active")) refreshCohortInfo()
      if (isAttachedToWindow && model.optString("mode") == "cohort" && model.optBoolean("active")) main.postDelayed(this, 5_000L)
    }
  }
  init { addView(card, ViewGroup.LayoutParams(-1, -2)) }
  fun setModel(raw: String?) {
    val next = JSONObject(raw ?: "{}")
    val nextOwner = next.optString("ownerId")
    val nextMode = next.optString("mode")
    val nextPalette = next.optJSONObject("palette")?.toString().orEmpty()
    if (renderedLocaleVersion == NativeUiStrings.version && nextMode == "identity" && renderedMode == nextMode && next.toString() == model.toString()) return
    if (renderedLocaleVersion == NativeUiStrings.version && nextMode == "identity" && renderedMode == nextMode && ownerId == nextOwner && renderedPalette == nextPalette) {
      if (next.optInt("avatar", 1) != model.optInt("avatar", 1)) {
        identityAvatar?.setImageBitmap(AvatarBitmapCache.get(resources, next.optInt("avatar", 1)))
      }
      model = next
      val nickname = mask(next.optString("nickname"))
      if (identityNicknameView?.text != nickname) identityNicknameView?.text = nickname
      return
    }
    val sameCohort = renderedLocaleVersion == NativeUiStrings.version && renderedMode == "cohort" && nextMode == "cohort" && ownerId == nextOwner && renderedPalette == nextPalette
    if (sameCohort) {
      listOf("previous", "current", "next", "slot").forEach { key ->
        if (model.has(key)) next.put(key, model.opt(key))
      }
    }
    if (ownerId != nextOwner) { ownerId = nextOwner; masked = true }
    model = next; modelGeneration++
    if (sameCohort) updateCohortValues() else render()
    main.removeCallbacks(cohortRefresh)
    if (model.optString("mode") == "cohort" && model.optBoolean("active") && isAttachedToWindow) main.post(cohortRefresh)
  }
  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    if (model.optString("mode") == "cohort" && model.optBoolean("active")) main.post(cohortRefresh)
  }
  override fun onDetachedFromWindow() {
    main.removeCallbacks(cohortRefresh)
    super.onDetachedFromWindow()
  }
  private fun refreshCohortInfo() {
    if (!refreshInFlight.compareAndSet(false, true)) return
    val generation = modelGeneration
    val owner = ownerId
    cohortWorker.execute {
      val info = runCatching {
        val appVersion = if (android.os.Build.VERSION.SDK_INT >= 33) {
          context.packageManager.getPackageInfo(context.packageName, android.content.pm.PackageManager.PackageInfoFlags.of(0)).versionName
        } else {
          @Suppress("DEPRECATION") context.packageManager.getPackageInfo(context.packageName, 0).versionName
        } ?: "1.0.0"
        LanWireMagic.bind(context.applicationContext, appVersion)
        LanShell.publicInfo(context.applicationContext, appVersion)
      }.getOrNull()
      main.post {
        refreshInFlight.set(false)
        if (info != null && generation == modelGeneration && owner == ownerId && model.optBoolean("active")) {
          model.put("previous", info.magicPrev).put("current", info.magicShort).put("next", info.magicNext).put("slot", info.slot.toString())
          updateCohortValues()
        }
      }
    }
  }
  private fun render() {
    renderedLocaleVersion = NativeUiStrings.version
    card.removeAllViews()
    cohortValueViews.clear(); cohortSlotView = null
    identityAvatar = null
    maskActionView = null; identityNicknameView = null; identityIdView = null
    val palette = model.optJSONObject("palette") ?: JSONObject()
    fun color(key: String, fallback: String) = runCatching { Color.parseColor(palette.optString(key, fallback)) }.getOrDefault(Color.parseColor(fallback))
    val foreground = color("text", "#182334"); val secondary = color("textSecondary", "#68788E"); val tint = color("tint", "#187A58")
    renderedMode = model.optString("mode")
    renderedPalette = palette.toString()
    val cohort = model.optString("mode") == "cohort"
    card.background = GradientDrawable().apply {
      setColor(color("backgroundElement", "#F0F4F8"))
      cornerRadius = dp(16).toFloat()
    }
    fun label(value: String, size: Float, tone: Int) = TextView(context).apply { text = NativeUiStrings.display(value); textSize = size; setTextColor(tone) }
    fun action(description: String, icon: String, callback: () -> Unit) = ImageView(context).apply {
      scaleType = ImageView.ScaleType.CENTER
      setImageDrawable(ProfileActionIconDrawable(icon, tint, dp(20)))
      background = actionSurface(color("tintMuted", "#DCEEFF"), tint, dp(14))
      contentDescription = description; isFocusable = true; setOnClickListener { callback() }
    }
    val header = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    header.addView(MeSectionStyle.icon(context).apply {
      if (cohort) setImageDrawable(ProfileActionIconDrawable("queue", tint, dp(22)))
      else setImageDrawable(ProfileActionIconDrawable("profile", tint, dp(MeSectionStyle.ICON)))
      importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }, MeSectionStyle.iconParams(context))
    header.addView(MeSectionStyle.title(context).apply {
      text = NativeUiStrings.display(if (cohort) "Cohort" else "Identity")
      setTextColor(foreground)
      if (cohort) {
      minimumHeight = dp(MeSectionStyle.HEIGHT)
      background = actionSurface(Color.TRANSPARENT, tint, dp(12))
      setOnClickListener { emit("cohort") }
    } }, LinearLayout.LayoutParams(0, -2, 1f))
    if (!cohort) header.addView(action("Show identity QR", "qr") { emit("qr") }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(6) })
    val maskButton = action(if (masked) "Reveal ${if (cohort) "cohort" else "identity"}" else "Mask ${if (cohort) "cohort" else "identity"}", if (masked) "eye" else "eyeoff") {
      masked = !masked
      updateMaskedContent()
    }
    maskActionView = maskButton
    header.addView(maskButton, LinearLayout.LayoutParams(dp(48), dp(48)))
    card.addView(header, LinearLayout.LayoutParams(-1, dp(MeSectionStyle.HEIGHT)))
    if (cohort) {
      val values = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
      listOf("T-10" to "previous", "T" to "current", "T+10" to "next").forEach { (title, key) ->
        val cell = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(dp(2), dp(8), dp(2), dp(8)) }
        cell.layoutDirection = LAYOUT_DIRECTION_LTR
        cell.addView(label(title, 12f, if (key == "current") tint else secondary).apply {
          textDirection = TEXT_DIRECTION_LTR; gravity = Gravity.CENTER
          if (key == "current") setTypeface(null, android.graphics.Typeface.BOLD)
        })
        val value = label(mask(model.optString(key, "-----")), 13f, if (key == "current") tint else foreground).apply {
          typeface = android.graphics.Typeface.MONOSPACE; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
          gravity = Gravity.CENTER
          setPadding(dp(3), dp(5), dp(3), dp(5))
          background = GradientDrawable().apply {
            setColor(Color.TRANSPARENT); cornerRadius = dp(6).toFloat()
            setStroke(dp(1).coerceAtLeast(1), if (key == "current") tint else secondary, dp(3).toFloat(), dp(2).toFloat())
          }
        }
        cohortValueViews[key] = value
        cell.addView(value, LinearLayout.LayoutParams(-1, -2))
        values.addView(cell, LinearLayout.LayoutParams(0, -2, 1f))
      }
      values.addView(action("Open cohort details", "forward") { emit("cohort") }, LinearLayout.LayoutParams(dp(48), dp(48)))
      card.addView(values, LinearLayout.LayoutParams(-1, -2)); cohortSlotView = label("", 12f, secondary).also { card.addView(it) }
      updateCohortValues()
    } else {
      val profile = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
      profile.addView(ImageView(context).apply {
        identityAvatar = this
        scaleType = ImageView.ScaleType.CENTER_CROP
        clipToOutline = true
        outlineProvider = object : android.view.ViewOutlineProvider() {
          override fun getOutline(view: android.view.View, outline: android.graphics.Outline) {
            outline.setOval(0, 0, view.width, view.height)
          }
        }
        setImageBitmap(AvatarBitmapCache.get(resources, model.optInt("avatar", 1)))
        contentDescription = "Change avatar"; isFocusable = true; setOnClickListener { emit("avatar") }
      }, LinearLayout.LayoutParams(dp(64), dp(64)).apply { marginEnd = dp(16) })
      val fields = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
      fields.addView(label("Nickname", 12f, secondary)); identityNicknameView = label(mask(model.optString("nickname")), 19f, foreground).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; setTypeface(null, 1) }; fields.addView(identityNicknameView)
      fields.addView(label("Identity ID", 12f, secondary)); identityIdView = label(mask(ownerId), 12f, secondary).apply { setTextIsSelectable(!masked) }; fields.addView(identityIdView)
      profile.addView(fields, LinearLayout.LayoutParams(0, -2, 1f)); card.addView(profile, LinearLayout.LayoutParams(-1, -2))
    }
    requestLayout()
  }
  private fun updateCohortValues() {
    if (renderedMode != "cohort") return
    cohortValueViews["previous"]?.text = mask(model.optString("previous", "-----"))
    cohortValueViews["current"]?.text = mask(model.optString("current", "-----"))
    cohortValueViews["next"]?.text = mask(model.optString("next", "-----"))
    cohortSlotView?.text = "${NativeUiStrings.display("Time slot")} · ${model.optString("slot", "—")} · 10 s"
  }
  private fun updateMaskedContent() {
    val cohort = model.optString("mode") == "cohort"
    if (cohort) updateCohortValues() else {
      identityNicknameView?.text = mask(model.optString("nickname"))
      identityIdView?.text = mask(ownerId)
      identityIdView?.setTextIsSelectable(!masked)
    }
    maskActionView?.apply {
      setImageDrawable(ProfileActionIconDrawable(if (masked) "eye" else "eyeoff", tintFromPalette(), dp(20)))
      contentDescription = if (masked) "Reveal ${if (cohort) "cohort" else "identity"}" else "Mask ${if (cohort) "cohort" else "identity"}"
    }
    card.requestLayout()
  }
  private fun tintFromPalette(): Int = runCatching {
    Color.parseColor((model.optJSONObject("palette") ?: JSONObject()).optString("tint", "#187A58"))
  }.getOrDefault(Color.parseColor("#187A58"))
  override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
    super.onLayout(changed, l, t, r, b)
    card.measure(MeasureSpec.makeMeasureSpec(r - l, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
    val height = card.measuredHeight
    card.layout(0, 0, r - l, height)
    if (height != lastHeight) { lastHeight = height; if (onActionSink == null) onContentSize(mapOf("height" to height / resources.displayMetrics.density)) }
  }
  private fun mask(value: String) = if (value.isBlank()) "—" else if (masked) "*".repeat(value.length.coerceIn(6, 20)) else value
  private fun emit(action: String) { dispatchOnAction(mapOf("action" to action)) }
  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
  companion object {
    private val cohortWorker = Executors.newSingleThreadExecutor { task -> Thread(task, "NativeMeCohortSummary").apply { isDaemon = true } }
  }
}
