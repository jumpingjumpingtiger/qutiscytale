package expo.modules.chatthread

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.text.TextUtils
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.Switch
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import org.json.JSONObject

/** Native controls render snapshots and dispatch asynchronous native permission/transport flows. */
internal class NativeDiscoveryControls(context: Context) : LinearLayout(context) {
  data class RadarTarget(val id: String, val kind: String, val name: String)
  private data class Marker(val x: Float, val y: Float, val title: String, val distance: Int, val icon: ProfileActionIconDrawable)
  var command: (Map<String, Any>) -> Unit = {}
  private var applying = false
  private var plazaBusy = false
  private var bssidValue = false
  private var plazaValue = false
  private val radar = Radar(context)
  private val radarSize = radarSizePx()
  private val wifi = TextView(context).apply {
    gravity = Gravity.CENTER
    textSize = 14f
    maxLines = 2
    setTypeface(typeface, android.graphics.Typeface.BOLD)
  }
  private val status = TextView(context).apply { gravity = Gravity.CENTER; textSize = 13f }
  private val distanceNote = TextView(context).apply {
    gravity = Gravity.CENTER; textSize = 11f; text = "Illustrative distance · % of radar radius"; visibility = GONE
  }
  private val bssid = Switch(context)
  private val plaza = Switch(context)
  private val discovery = Switch(context)
  private val rowIcons = mutableListOf<Pair<ImageView, String>>()
  private val bssidRow = toggleRow("wifi", "BSSID", bssid)
  private val plazaRow = toggleRow("plaza", NativeUiStrings.get("plaza", "Plaza"), plaza)
  private val discoveryRow = toggleRow("discover", NativeUiStrings.get("discover", "Discovery"), discovery)
  private val menu = LinearLayout(context).apply {
    orientation = VERTICAL
    setPadding(dp(12), dp(6), dp(12), dp(6))
    addView(discoveryRow, LayoutParams(-1, dp(NativeUiStyle.TOUCH)))
    addView(bssidRow, LayoutParams(-1, dp(NativeUiStyle.TOUCH)))
    addView(plazaRow, LayoutParams(-1, dp(NativeUiStyle.TOUCH)))
    addView(status, LayoutParams(-1, android.view.ViewGroup.LayoutParams.WRAP_CONTENT).apply {
      setMargins(0, 0, 0, dp(4))
    })
  }
  private val popup = PopupWindow(menu, dp(224), android.view.ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
    isOutsideTouchable = true
    elevation = dp(8).toFloat()
  }
  private var lastTint: Int? = null
  private var lastText: Int? = null
  private var lastSecondary: Int? = null

  init {
    orientation = VERTICAL
    clipChildren = false
    clipToPadding = false
    val radarPad = FrameLayout(context).apply { clipChildren = false; clipToPadding = false }
    radarPad.addView(radar, FrameLayout.LayoutParams(-1, -1))
    radarPad.addView(wifi, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER).apply {
      leftMargin = dp(48)
      rightMargin = dp(48)
    })
    addView(radarPad, LayoutParams(-1, radarSize).apply {
      setMargins(dp(4), 0, dp(4), 0)
    })
    addView(distanceNote, LayoutParams(-1, -2))
    bssid.setOnCheckedChangeListener { _, enabled ->
      if (!applying) { applying = true; bssid.isChecked = bssidValue; applying = false; command(mapOf("action" to "bssid", "enabled" to enabled)) }
    }
    plaza.setOnCheckedChangeListener { _, enabled ->
      if (!applying) command(mapOf("action" to "plaza", "enabled" to enabled))
    }
    discovery.setOnCheckedChangeListener { _, enabled ->
      if (!applying) command(mapOf("action" to "scan", "enabled" to enabled))
    }
  }

  fun showMenu(anchor: View, surfaceColor: Int) {
    popup.setBackgroundDrawable(android.graphics.drawable.GradientDrawable().apply {
      setColor(surfaceColor)
      cornerRadius = dp(16).toFloat()
    })
    if (!popup.isShowing) popup.showAsDropDown(anchor, 0, 0, Gravity.END)
  }

  fun dismissMenu() = popup.dismiss()

  private fun toggleRow(icon: String, label: String, toggle: Switch): LinearLayout {
    val image = ImageView(context).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
    rowIcons.add(image to icon)
    toggle.contentDescription = label
    return LinearLayout(context).apply {
      gravity = Gravity.CENTER_VERTICAL
      setOnClickListener { if (toggle.isEnabled) toggle.toggle() }
      addView(image, LayoutParams(dp(24), dp(24)))
      addView(TextView(context).apply {
        text = label
        textSize = 16f
        setPadding(dp(12), 0, dp(8), 0)
      }, LayoutParams(0, -2, 1f))
      addView(toggle, LayoutParams(-2, dp(NativeUiStyle.TOUCH)))
    }
  }

  fun bind(config: JSONObject, text: Int, secondary: Int, tint: Int) {
    applying = true
    bssidValue = config.optBoolean("bssidOn")
    plazaValue = config.optBoolean("plazaOn")
    val scanning = config.optBoolean("scanning")
    if (discovery.isChecked != scanning) {
      discovery.isChecked = scanning
      discovery.jumpDrawablesToCurrentState()
    }
    discovery.isEnabled = !config.optBoolean("scanBusy")
    if (bssid.isChecked != bssidValue) {
      bssid.isChecked = bssidValue
      bssid.jumpDrawablesToCurrentState()
    }
    bssid.isEnabled = !config.optBoolean("bssidBusy")
    if (plaza.isChecked != plazaValue) {
      plaza.isChecked = plazaValue
      plaza.jumpDrawablesToCurrentState()
    }
    plaza.isEnabled = !plazaBusy && !config.optBoolean("plazaBusy")

    val wifiLabel = if (bssidValue) config.optString("wifiName").ifBlank { "Wi-Fi name unavailable" }
      else "Local discovery"
    if (wifi.text != wifiLabel) wifi.text = wifiLabel
    val address = if (bssidValue) config.optString("bssidShort") else ""
    bssid.contentDescription = if (address.isBlank()) "BSSID" else "BSSID, $address"
    val note = config.optString("plazaError").ifBlank {
      if (plazaValue && !config.optBoolean("plazaOnline")) "Plaza offline"
      else config.optString("note")
    }
      .takeUnless { it.contains("SSID/BSSID included when readable") }.orEmpty()
    if (status.text != note) status.text = note
    status.visibility = if (status.text.isBlank()) GONE else VISIBLE
    if (lastText != text) wifi.setTextColor(text)
    if (lastSecondary != secondary) status.setTextColor(secondary)
    distanceNote.setTextColor(secondary)
    if (lastText != text) {
      for (row in listOf(discoveryRow, bssidRow, plazaRow)) (row.getChildAt(1) as TextView).setTextColor(text)
      lastText = text
    }
    applying = false
    if (lastTint == tint && lastSecondary == secondary) return
    lastTint = tint
    lastSecondary = secondary
    rowIcons.forEach { (image, icon) -> image.setImageDrawable(ProfileActionIconDrawable(icon, tint, dp(24))) }
    val checkedState = intArrayOf(android.R.attr.state_checked)
    val uncheckedState = intArrayOf()
    val thumbColors = ColorStateList(arrayOf(checkedState, uncheckedState), intArrayOf(
      android.graphics.Color.WHITE, secondary,
    ))
    val trackColors = ColorStateList(arrayOf(checkedState, uncheckedState), intArrayOf(
      tint or 0xff000000.toInt(), ColorUtils.setAlphaComponent(secondary, 72),
    ))
    listOf(discovery, bssid, plaza).forEach { toggle ->
      toggle.thumbTintList = thumbColors
      toggle.trackTintList = trackColors
    }
    radar.tint = tint
    radar.invalidate()
  }

  fun setPlazaBusy(busy: Boolean) { plazaBusy = busy; plaza.isEnabled = !busy }
  fun setRadarTargets(targets: List<RadarTarget>) {
    radar.setTargets(targets)
    val visibility = if (targets.isEmpty()) GONE else VISIBLE
    if (distanceNote.visibility != visibility) distanceNote.visibility = visibility
  }

  private inner class Radar(context: Context) : View(context) {
    init { contentDescription = "Discovery radar. Positions and distances are illustrative." }
    private var targets = emptyList<RadarTarget>()
    private var markers = emptyList<Marker>()
    private var omitted = 0
    private val labelPaint = android.text.TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = dp(10).toFloat(); textAlign = Paint.Align.CENTER }
    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    fun setTargets(next: List<RadarTarget>) {
      val stable = next.distinctBy { it.kind + ":" + it.id }
        .sortedWith(compareBy<RadarTarget> { (it.kind + ":" + it.id).hashCode() }.thenBy { it.id })
      // Share the limited radar area across entity types before filling
      // remaining slots. The list still determines exactly which are eligible.
      val buckets = stable.groupBy { it.kind }
      val ordered = ArrayList<RadarTarget>(stable.size)
      val kinds = listOf("group", "plaza", "peer")
      for (index in 0 until (buckets.values.maxOfOrNull { it.size } ?: 0)) {
        for (kind in kinds) buckets[kind]?.getOrNull(index)?.let(ordered::add)
      }
      if (targets == ordered) return
      targets = ordered
      arrange()
      invalidate()
    }
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
      super.onSizeChanged(w, h, oldw, oldh)
      arrange()
    }
    // Positions are a stable visual arrangement, not measured physical distances.
    private fun arrange() {
      if (width == 0 || height == 0) return
      val cx = width / 2f; val cy = height / 2f
      val radius = minOf(cx, cy) - dp(5)
      val iconRadius = dp(10).toFloat()
      val labelWidth = dp(62).toFloat()
      val occupied = mutableListOf(RectF(cx - dp(48), cy - dp(20), cx + dp(48), cy + dp(20)))
      val placed = ArrayList<Marker>()
      for (target in targets) {
        val hash = (target.kind + ":" + target.id).hashCode().toLong() and 0xffffffffL
        for (attempt in 0 until 64) {
          val angle = (hash % 3600) * Math.PI / 1800 + attempt * 2.399963
          val distance = radius * (.32 + .62 * (((hash ushr 12) + attempt * 37L) % 101) / 100.0)
          val x = cx + (kotlin.math.cos(angle) * distance).toFloat()
          val y = cy + (kotlin.math.sin(angle) * distance).toFloat()
          val box = RectF(x - labelWidth / 2, y - iconRadius, x + labelWidth / 2, y + iconRadius + dp(26))
          if (box.left < 0 || box.right > width || box.top < 0 || box.bottom > height ||
            occupied.any { RectF.intersects(it, box) }) continue
          occupied.add(box)
          val title = TextUtils.ellipsize(target.name.replace('\n', ' '), labelPaint, labelWidth, TextUtils.TruncateAt.END).toString()
          val icon = ProfileActionIconDrawable(when (target.kind) { "group" -> "groups"; "plaza" -> "plaza"; else -> "members" }, android.graphics.Color.WHITE, dp(13))
          val relativeDistance = (kotlin.math.hypot((x - cx).toDouble(), (y - cy).toDouble()) / radius * 100).toInt()
          placed.add(Marker(x, y, title, relativeDistance, icon))
          break
        }
      }
      markers = placed
      omitted = targets.size - placed.size
    }
    var tint = 0
    var active = false
      set(value) {
        if (field == value) return
        field = value
        if (value) {
          if (animationStartedAt == 0L) animationStartedAt = SystemClock.uptimeMillis()
          removeCallbacks(frame)
          postOnAnimation(frame)
        } else {
          removeCallbacks(frame)
        }
        invalidate()
      }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var animationStartedAt = 0L
    private val frame = object : Runnable {
      override fun run() {
        if (!active || !isAttachedToWindow) return
        invalidate()
        postOnAnimation(this)
      }
    }

    override fun onAttachedToWindow() {
      super.onAttachedToWindow()
      removeCallbacks(frame)
      if (active) postOnAnimation(frame)
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
      super.onVisibilityAggregated(isVisible)
      active = isVisible
    }

    override fun onDetachedFromWindow() {
      removeCallbacks(frame)
      super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
      super.onDraw(canvas)
      val cx = width / 2f
      val cy = height / 2f
      // Keep the outer wave inside the canvas at every animation frame.
      val baseRadius = (minOf(width, height) / 2f - dp(3)).coerceAtLeast(0f)
      paint.color = tint
      paint.style = Paint.Style.STROKE
      paint.strokeWidth = dp(2).toFloat()
      if (active) {
        val cycle = 2_800L
        val elapsed = (SystemClock.uptimeMillis() - animationStartedAt).coerceAtLeast(0L)
        for (index in 0..3) {
          val phase = Math.floorMod(elapsed - index * 700L, cycle).toFloat() / cycle
          paint.alpha = (128f * (1f - phase)).toInt().coerceIn(0, 128)
          canvas.drawCircle(cx, cy, baseRadius * (.18f + phase * .82f), paint)
        }
      } else {
        for (index in 1..3) {
          paint.alpha = 50
          canvas.drawCircle(cx, cy, baseRadius * index / 3f, paint)
        }
      }
      paint.style = Paint.Style.FILL
      paint.alpha = 255
      canvas.drawCircle(cx, cy, dp(5).toFloat(), paint)
      for (marker in markers) {
        markerPaint.color = tint or 0xff000000.toInt()
        canvas.drawCircle(marker.x, marker.y, iconRadius(), markerPaint)
        val r = dp(7)
        marker.icon.setBounds(marker.x.toInt() - r, marker.y.toInt() - r, marker.x.toInt() + r, marker.y.toInt() + r)
        marker.icon.draw(canvas)
        labelPaint.color = tint or 0xff000000.toInt()
        canvas.drawText(marker.title, marker.x, marker.y + iconRadius() + dp(11), labelPaint)
        canvas.drawText("~${marker.distance}%", marker.x, marker.y + iconRadius() + dp(22), labelPaint)
      }
      if (omitted > 0) {
        labelPaint.color = tint or 0xff000000.toInt()
        canvas.drawText("+$omitted", width - dp(18).toFloat(), height - dp(3).toFloat(), labelPaint)
      }
    }
    private fun iconRadius() = dp(10).toFloat()
  }

  private fun radarSizePx(): Int {
    val density = resources.displayMetrics.density
    val width = (resources.displayMetrics.widthPixels / density).toInt() - 8
    val height = (resources.displayMetrics.heightPixels / density * .42f).toInt()
    return dp(minOf(width, height, 320).coerceAtLeast(128))
  }

  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
