package expo.modules.chatthread

import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.Window
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import expo.modules.lantransport.NativeRoomPresentation
import org.json.JSONObject
import java.security.SecureRandom

/** Native temporary-room form. Only submit hands its explicit draft to the persistence service. */
class NativeRoomSetupView(context: Context, private val owner: AppContext) : ExpoView(context, owner) {
  private val onAction by EventDispatcher()
  private var dialog: Dialog? = null
  private var createButton: TextView? = null
  private var cancelButton: TextView? = null
  private var busy = false
  private var mode = "phrase"
  private var phrase = ""
  private var pin = ""
  private var secret: EditText? = null
  private var amount: RoomDurationPicker? = null
  private var units: View? = null
  private var unitIndex = 1
  private var unitPopup: android.widget.PopupWindow? = null
  private var error: TextView? = null
  private val controls = mutableListOf<View>()
  private var model = JSONObject()
  private val random = SecureRandom()
  fun setModel(raw: String?) {
    model = JSONObject(raw ?: "{}"); busy = model.optBoolean("busy")
    if (!model.optBoolean("visible")) { close(); return }
    if (dialog == null) create()
    error?.text = model.optString("error")
    updateEnabled()
  }
  private fun create() {
    val host = owner.currentActivity ?: return
    if (host.isFinishing || host.isDestroyed) return
    val palette = model.optJSONObject("palette") ?: JSONObject()
    fun color(key: String, fallback: String) = runCatching { Color.parseColor(palette.optString(key, fallback)) }.getOrDefault(Color.parseColor(fallback))
    val foreground = color("text", "#182334"); val tint = color("tint", "#187A58")
    mode = model.optString("mode", "phrase"); phrase = ""; pin = ""
    val secondary = color("textSecondary", "#68788E")
    val surface = color("backgroundElement", "#F0F4F8")
    val muted = color("tintMuted", "#DCEEFF")
    val ink = NativeUiStyle.textOn(tint, muted)
    val control = NativeUiStyle.controlFill(surface, tint)
    val controlInk = NativeUiStyle.textOn(foreground, control)
    fun fill(color: Int, radius: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }
    val body = LinearLayout(host).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(20), dp(20), dp(20), dp(16))
    }
    fun label(value: String, size: Float, tone: Int) = TextView(host).apply {
      text = value; textSize = size; setTextColor(tone)
    }
    fun space(height: Int) { body.addView(View(host), LinearLayout.LayoutParams(1, dp(height))) }
    fun spinner(values: List<String>) = Spinner(host, Spinner.MODE_DROPDOWN).apply {
      adapter = object : ArrayAdapter<String>(host, android.R.layout.simple_spinner_item, values) {
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
          LinearLayout(host).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), 0, dp(8), 0)
            addView(label(getItem(position).orEmpty(), 16f, foreground), LinearLayout.LayoutParams(0, -2, 1f))
            addView(label("⌄", 18f, secondary))
          }
        override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View =
          LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(control)
            addView(label(getItem(position).orEmpty(), 16f, controlInk).apply {
              gravity = Gravity.CENTER_VERTICAL
              setPadding(dp(16), 0, dp(16), 0)
            }, LinearLayout.LayoutParams(-1, dp(47)))
            addView(View(host).apply { setBackgroundColor(NativeUiStyle.raisedSurface(control, .3f)) },
              LinearLayout.LayoutParams(-1, dp(1)))
          }
      }
      setPopupBackgroundDrawable(GradientDrawable().apply {
        setColor(control); cornerRadius = dp(12).toFloat()
      })
      backgroundTintList = null
      background = fill(control, 12)
      setPadding(dp(8), 0, dp(12), 0)
      minimumHeight = dp(48)
    }
    body.addView(label("Create room passphrase", 20f, foreground).apply {
      typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    })
    space(12)
    val modes = spinner(listOf("Phrase", "Quick PIN (6)")).apply {
      setSelection(if (mode == "pin6") 1 else 0)
    }
    body.addView(modes, LinearLayout.LayoutParams(-1, dp(48)))
    space(8)
    secret = EditText(host).apply {
      textSize = 17f; hint = "Phrase (at least 4 characters)"
      setTextColor(foreground); setHintTextColor(secondary)
      background = fill(control, 12)
      setPadding(dp(12), dp(8), dp(12), dp(8))
      inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
      gravity = Gravity.TOP or Gravity.START
      minLines = 3; maxLines = 3
      isVerticalScrollBarEnabled = true
      setHorizontallyScrolling(false)
      setOnTouchListener { view, event ->
        if (mode == "phrase" && canScrollVertically(1) || mode == "phrase" && canScrollVertically(-1)) {
          view.parent?.requestDisallowInterceptTouchEvent(event.actionMasked != android.view.MotionEvent.ACTION_UP &&
            event.actionMasked != android.view.MotionEvent.ACTION_CANCEL)
        }
        false
      }
    }
    val inputHeight = (secret!!.lineHeight * 3 + dp(16)).coerceAtLeast(dp(76))
    val pinCells = LinearLayout(host).apply {
      gravity = Gravity.CENTER
      importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
      visibility = View.GONE
    }
    val cells = (0 until 6).map {
      label("", 22f, foreground).apply {
        gravity = Gravity.CENTER
        background = fill(control, 10)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        pinCells.addView(this, LinearLayout.LayoutParams(0, -1, 1f).apply { setMargins(dp(2), 0, dp(2), 0) })
      }
    }
    val inputFrame = android.widget.FrameLayout(host).apply {
      addView(secret, android.widget.FrameLayout.LayoutParams(-1, -1))
      addView(pinCells, android.widget.FrameLayout.LayoutParams(-1, dp(48), Gravity.CENTER))
    }
    body.addView(inputFrame, LinearLayout.LayoutParams(-1, inputHeight))
    var invalidPin = false
    val danger = color("danger", "#BB3333")
    fun renderPin() {
      val value = secret?.text?.toString().orEmpty()
      cells.forEachIndexed { index, cell ->
        cell.text = value.getOrNull(index)?.toString().orEmpty()
        cell.background = fill(if (invalidPin) androidx.core.graphics.ColorUtils.blendARGB(control, danger, .25f) else control, 10)
        cell.setTextColor(if (invalidPin) danger else foreground)
      }
    }
    val clearPinError = Runnable { invalidPin = false; renderPin() }
    fun rejectPinCharacter() {
      invalidPin = true
      secret?.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
      renderPin()
      inputFrame.removeCallbacks(clearPinError)
      inputFrame.postDelayed(clearPinError, 450)
    }
    val pinFilter = android.text.InputFilter { source, start, end, dest, dstart, dend ->
      val original = source.subSequence(start, end).toString()
      val normalized = original.mapNotNull {
        when (it) {
          in 'A'..'Z', in '0'..'9' -> it
          in 'a'..'z' -> it.uppercaseChar()
          else -> null
        }
      }.joinToString("")
      if (normalized.length != original.length) rejectPinCharacter()
      if (normalized.isEmpty() && original.isNotEmpty()) dest.subSequence(dstart, dend)
      else if (normalized == original) null else normalized
    }
    fun applyInputMode() {
      val pinMode = mode == "pin6"
      pinCells.visibility = if (pinMode) View.VISIBLE else View.GONE
      secret?.apply {
        inputType = if (pinMode) android.text.InputType.TYPE_CLASS_TEXT or
          android.text.InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
          else android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
        setSingleLine(pinMode)
        minLines = if (pinMode) 1 else 3
        maxLines = if (pinMode) 1 else 3
        setHorizontallyScrolling(pinMode)
        gravity = if (pinMode) Gravity.CENTER else Gravity.TOP or Gravity.START
        filters = if (pinMode) arrayOf(pinFilter, android.text.InputFilter.LengthFilter(6)) else emptyArray()
        setTextColor(if (pinMode) Color.TRANSPARENT else foreground)
        isCursorVisible = !pinMode
        hint = if (pinMode) "" else "Phrase (at least 4 characters)"
        background = if (pinMode) fill(surface, 12) else fill(control, 12)
        contentDescription = if (pinMode) "Six character PIN" else "Room passphrase"
      }
      invalidPin = false
      renderPin()
    }
    secret?.addTextChangedListener(object : android.text.TextWatcher {
      override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
      override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { if (mode == "pin6") renderPin() }
      override fun afterTextChanged(s: android.text.Editable?) {}
    })
    applyInputMode()
    modes.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
      override fun onNothingSelected(parent: AdapterView<*>?) {}
      override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
        val next = if (position == 1) "pin6" else "phrase"
        if (next == mode) return
        if (mode == "pin6") pin = secret?.text?.toString().orEmpty() else phrase = secret?.text?.toString().orEmpty()
        mode = next
        applyInputMode()
        secret?.apply {
          setText(if (mode == "pin6") pin else phrase)
          setSelection(length())
        }
      }
    }
    val tools = LinearLayout(host).apply { gravity = Gravity.CENTER_VERTICAL }
    fun tool(title: String, icon: String, primary: Boolean, action: () -> Unit): LinearLayout {
      val fill = if (primary) muted else control
      val tone = if (primary) ink else NativeUiStyle.textOn(tint, control)
      return LinearLayout(host).apply {
        gravity = Gravity.CENTER
        background = actionSurface(fill, tint, dp(12))
        addView(ImageView(host).apply {
          setImageDrawable(ProfileActionIconDrawable(icon, tone, dp(18)))
          importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(4) })
        addView(label(title, 14f, tone))
        isFocusable = true; setOnClickListener { action() }; controls.add(this)
      }
    }
    fun addTool(view: View) { tools.addView(view, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(4) }) }
    addTool(tool("Random", "refresh", true) { secret?.setText(if (mode == "pin6") (1..6).map { PIN[random.nextInt(PIN.length)] }.joinToString("") else (1..(6 + random.nextInt(7))).map { WORDS[random.nextInt(WORDS.size)] }.joinToString(" ")) })
    addTool(tool("Clear", "delete", false) { secret?.setText("") })
    addTool(tool("Copy", "copy", false) {
      val value = secret?.text?.toString()?.trim().orEmpty()
      if (value.isNotEmpty()) (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Room passphrase", value))
    })
    space(8); body.addView(tools, LinearLayout.LayoutParams(-1, -2))
    space(16)
    amount = RoomDurationPicker(host, foreground, secondary, tint).apply {
      maxValue = 168; value = 12
      background = fill(control, 12)
    }
    val unitValues = listOf("min", "hour", "day")
    val unitLabels = listOf("min", "hr", "day")
    unitIndex = 1
    fun unitRow(index: Int, popup: Boolean): LinearLayout = LinearLayout(host).apply {
      gravity = Gravity.CENTER_VERTICAL
      setPadding(dp(8), 0, dp(8), 0)
      addView(object : View(host) {
        private val icon = RoomUnitIcon(unitValues[index], foreground)
        override fun onDraw(canvas: android.graphics.Canvas) {
          val size = minOf(width, height)
          icon.setBounds((width - size) / 2, (height - size) / 2, (width + size) / 2, (height + size) / 2)
          icon.draw(canvas)
        }
      }.apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO },
        LinearLayout.LayoutParams(dp(20), dp(20)))
      addView(label(if (popup) unitValues[index] else unitLabels[index], 14f, foreground).apply {
        setPadding(dp(4), 0, 0, 0)
      })
      if (!popup) addView(label("⌄", 14f, secondary))
    }
    val selector = LinearLayout(host).apply {
      gravity = Gravity.CENTER
      background = actionSurface(muted, tint, dp(12))
      isFocusable = true
    }
    fun renderUnit() {
      selector.removeAllViews()
      selector.addView(unitRow(unitIndex, false))
      selector.contentDescription = "Expiry unit: ${unitValues[unitIndex]}"
    }
    renderUnit()
    selector.setOnClickListener {
      if (!busy) {
        val rows = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
        // Keep the editor and IME focused while choosing a unit. A focusable
        // popup changes IME ownership on MIUI and resizes the dialog twice.
        val popup = android.widget.PopupWindow(rows, dp(132), -2, false).apply {
          setBackgroundDrawable(fill(control, 12))
          elevation = dp(8).toFloat()
          isOutsideTouchable = true
          inputMethodMode = android.widget.PopupWindow.INPUT_METHOD_NEEDED
          softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        }
        unitValues.indices.forEach { index ->
          val row = unitRow(index, true).apply {
            background = fill(if (index == unitIndex) muted else control, 8)
            if (index != unitIndex) {
              // Separate options even when the theme has very similar surface colors.
              this.foreground = android.graphics.drawable.LayerDrawable(arrayOf(
                android.graphics.drawable.ColorDrawable(Color.TRANSPARENT),
                android.graphics.drawable.ColorDrawable(NativeUiStyle.raisedSurface(control, .3f))
              )).apply { setLayerHeight(1, dp(1)); setLayerGravity(1, Gravity.BOTTOM or Gravity.FILL_HORIZONTAL) }
            }
            setOnClickListener {
              if (unitIndex != index) {
                unitIndex = index
                amount?.apply { maxValue = listOf(10080, 168, 7)[index]; value = listOf(60, 12, 7)[index] }
                renderUnit()
              }
              popup.dismiss()
            }
          }
          rows.addView(row, LinearLayout.LayoutParams(-1, dp(44)))
        }
        unitPopup = popup
        popup.setOnDismissListener { unitPopup = null }
        popup.showAsDropDown(selector, 0, dp(4), Gravity.END)
      }
    }
    units = selector
    val expiry = LinearLayout(host).apply {
      gravity = Gravity.CENTER_VERTICAL
      addView(LinearLayout(host).apply {
        orientation = LinearLayout.VERTICAL
        addView(label("Expires after", 16f, foreground).apply {
          typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        addView(label("Maximum 7 days", 12f, secondary))
      }, LinearLayout.LayoutParams(-2, -2))
      addView(amount, LinearLayout.LayoutParams(dp(56), dp(64)).apply { marginStart = dp(8) })
      addView(units, LinearLayout.LayoutParams(dp(76), dp(48)).apply { marginStart = dp(12) })
      addView(View(host), LinearLayout.LayoutParams(0, 1, 1f))
    }
    body.addView(expiry, LinearLayout.LayoutParams(-1, -2))
    error = label("", 13f, color("danger", "#BB3333")).apply { visibility = View.GONE }
    body.addView(error)
    space(12)
    val footer = LinearLayout(host).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
    fun button(title: String, primary: Boolean) = label(title, 14f, if (primary) NativeUiStyle.onFill(tint) else NativeUiStyle.textOn(tint, surface)).apply {
      typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
      gravity = Gravity.CENTER
      background = actionSurface(if (primary) tint else Color.TRANSPARENT, tint, dp(12))
      setPadding(dp(16), 0, dp(16), 0); isFocusable = true
    }
    cancelButton = button("Cancel", false)
    createButton = button("Create", true)
    footer.addView(cancelButton, LinearLayout.LayoutParams(-2, dp(48)))
    footer.addView(createButton, LinearLayout.LayoutParams(-2, dp(48)).apply { marginStart = dp(4) })
    body.addView(footer)
    val created = Dialog(host)
    created.requestWindowFeature(Window.FEATURE_NO_TITLE)
    created.setContentView(ScrollView(host).apply {
      isFillViewport = false
      background = GradientDrawable().apply { setColor(surface); cornerRadius = dp(22).toFloat() }
      clipToOutline = true
      addView(body)
    })
    dialog = created
    created.setOnCancelListener { if (!busy) onAction(mapOf("action" to "cancel")) }
    cancelButton?.setOnClickListener { if (!busy) onAction(mapOf("action" to "cancel")) }
    createButton?.setOnClickListener {
      if (!busy) {
        val value = secret?.text?.toString()?.trim().orEmpty()
        val count = amount?.value; val unit = unitValues[unitIndex]
        val durationMs = (count ?: 0).toLong() * when (unit) { "min" -> 60_000L; "day" -> 86_400_000L; else -> 3_600_000L }
        val hours = durationMs / 3_600_000.0
        val invalid = if (mode == "pin6" && (value.length != 6 || value.any { !PIN.contains(it) })) "Enter a valid 6-character quick PIN." else if (mode == "phrase" && value.length < 4) "Enter a phrase of at least 4 characters." else if (count == null || count < 1 || hours > 168) "Enter a whole expiry duration from 1 minute to 7 days." else null
        if (invalid != null) {
          error?.text = invalid; error?.visibility = View.VISIBLE
        } else {
          error?.visibility = View.GONE
          busy = true; updateEnabled()
          NativeRoomPresentation.save(mode, value, System.currentTimeMillis() + durationMs) { saved, message -> post {
            if (saved) onAction(mapOf("action" to "created"))
            else { busy = false; error?.text = message ?: "Could not save Room passphrase."; error?.visibility = View.VISIBLE; updateEnabled(); onAction(mapOf("action" to "error", "message" to error?.text.toString())) }
          } }
        }
      }
    }
    created.show()
    created.window?.apply {
      setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
      addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
      setDimAmount(.45f)
      setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
      setLayout(minOf((host.resources.displayMetrics.widthPixels * .92f).toInt(), dp(480)), ViewGroup.LayoutParams.WRAP_CONTENT)
    }
    controls.add(modes); controls.add(secret!!); controls.add(amount!!); controls.add(units!!)
    updateEnabled()
  }
  private fun updateEnabled() {
    controls.forEach { it.isEnabled = !busy }
    dialog?.setCancelable(!busy); dialog?.setCanceledOnTouchOutside(!busy)
    createButton?.apply { isEnabled = !busy; text = if (busy) "Creating…" else "Create" }
    cancelButton?.isEnabled = !busy
    error?.visibility = if (error?.text.isNullOrBlank()) View.GONE else View.VISIBLE
  }
  private fun close() { unitPopup?.dismiss(); unitPopup = null; dialog?.setOnCancelListener(null); dialog?.dismiss(); dialog = null; createButton = null; cancelButton = null; secret = null; amount = null; units = null; error = null; controls.clear(); phrase = ""; pin = "" }
  override fun onDetachedFromWindow() { close(); super.onDetachedFromWindow() }
  override fun onAttachedToWindow() { super.onAttachedToWindow(); if (model.optBoolean("visible")) setModel(model.toString()) }
  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
  companion object {
    private const val PIN = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
    private val WORDS = "amber anchor atlas beacon bridge cedar cipher coral delta ember falcon forest garden harbor ivory jade kernel lantern meadow mirror nebula orbit pilot prism quartz river signal summit tunnel vertex willow zenith".split(" ")
  }
}


/** Compact, theme-aware vertical duration wheel. Swipe up/down or tap the neighboring values. */
private class RoomDurationPicker(
  context: Context,
  private val foreground: Int,
  private val secondary: Int,
  private val accent: Int,
) : View(context) {
  private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
  private val density = resources.displayMetrics.density
  var maxValue = 168
    set(value) { field = value.coerceAtLeast(1); this.value = this.value.coerceIn(1, field) }
  var value = 12
    set(value) {
      field = value.coerceIn(1, maxValue)
      contentDescription = "Expiry duration: $field"
      invalidate()
    }
  private var lastY = 0f
  private var downY = 0f
  private var sound: android.media.SoundPool? = null
  private var tickId = 0
  @Volatile private var soundReady = false
  private var lastTickTime = 0L

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    val pool = android.media.SoundPool.Builder().setMaxStreams(2)
      .setAudioAttributes(android.media.AudioAttributes.Builder()
        .setUsage(android.media.AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION).build()).build()
    sound = pool
    pool.setOnLoadCompleteListener { _, sample, status -> if (sample == tickId && status == 0) soundReady = true }
    tickId = pool.load(context, R.raw.room_dial_tick, 1)
  }

  override fun onDetachedFromWindow() {
    soundReady = false
    sound?.release(); sound = null
    super.onDetachedFromWindow()
  }

  private fun step(delta: Int) {
    val next = (value + delta).coerceIn(1, maxValue)
    if (next == value) return
    value = next
    val now = android.os.SystemClock.uptimeMillis()
    if (now - lastTickTime < 35) return
    lastTickTime = now
    performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
    val enabled = runCatching {
      android.provider.Settings.System.getInt(context.contentResolver, android.provider.Settings.System.SOUND_EFFECTS_ENABLED, 1) != 0
    }.getOrDefault(false)
    if (soundReady && enabled) sound?.play(tickId, .22f, .22f, 0, 0, 1f)
  }
  init {
    isFocusable = true
    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    contentDescription = "Expiry duration: $value"
  }

  override fun onDraw(canvas: android.graphics.Canvas) {
    super.onDraw(canvas)
    val cx = width / 2f
    val cy = height / 2f
    fun number(number: Int, y: Float, size: Float, color: Int) {
      if (number !in 1..maxValue) return
      paint.color = color
      paint.textAlign = android.graphics.Paint.Align.CENTER
      paint.textSize = size * density
      canvas.drawText(number.toString(), cx, y - (paint.ascent() + paint.descent()) / 2f, paint)
    }
    number(value - 1, cy - 25 * density, 12f, secondary)
    number(value, cy, 18f, foreground)
    number(value + 1, cy + 25 * density, 12f, secondary)
    paint.color = accent
    paint.alpha = 100
    paint.strokeWidth = density
    val inset = 5 * density
    canvas.drawLine(inset, cy - 14 * density, width - inset, cy - 14 * density, paint)
    canvas.drawLine(inset, cy + 14 * density, width - inset, cy + 14 * density, paint)
    paint.alpha = 255
  }

  override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
    when (event.actionMasked) {
      android.view.MotionEvent.ACTION_DOWN -> {
        parent?.requestDisallowInterceptTouchEvent(true)
        lastY = event.y; downY = event.y
      }
      android.view.MotionEvent.ACTION_MOVE -> {
        val step = 20 * density
        val delta = ((lastY - event.y) / step).toInt()
        if (delta != 0) { step(delta); lastY -= delta * step }
      }
      android.view.MotionEvent.ACTION_UP -> {
        parent?.requestDisallowInterceptTouchEvent(false)
        if (kotlin.math.abs(event.y - downY) < 8 * density) {
          if (event.y < height / 3f) step(-1)
          else if (event.y > height * 2 / 3f) step(1)
          performClick()
        }
      }
      android.view.MotionEvent.ACTION_CANCEL -> parent?.requestDisallowInterceptTouchEvent(false)
    }
    return true
  }

  override fun performClick(): Boolean { super.performClick(); return true }
  override fun onInitializeAccessibilityNodeInfo(info: android.view.accessibility.AccessibilityNodeInfo) {
    super.onInitializeAccessibilityNodeInfo(info)
    info.className = "android.widget.NumberPicker"
    info.isScrollable = true
    if (value < maxValue) info.addAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
    if (value > 1) info.addAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
  }
  override fun performAccessibilityAction(action: Int, arguments: android.os.Bundle?): Boolean {
    when (action) {
      android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> { if (value < maxValue) { value++; return true } }
      android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> { if (value > 1) { value--; return true } }
    }
    return super.performAccessibilityAction(action, arguments)
  }
}

/** Distinct clock, timer and calendar symbols for the expiry unit selector. */
private class RoomUnitIcon(private val unit: String, private val ink: Int) : android.graphics.drawable.Drawable() {
  private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
    style = android.graphics.Paint.Style.STROKE
    strokeWidth = 1.8f
    strokeCap = android.graphics.Paint.Cap.ROUND
    strokeJoin = android.graphics.Paint.Join.ROUND
  }
  override fun draw(canvas: android.graphics.Canvas) {
    val save = canvas.save()
    canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
    canvas.scale(bounds.width() / 24f, bounds.height() / 24f)
    paint.color = ink
    if (unit == "day") {
      canvas.drawRoundRect(4f, 5f, 20f, 21f, 3f, 3f, paint)
      canvas.drawLine(4f, 10f, 20f, 10f, paint)
      canvas.drawLine(8f, 3f, 8f, 7f, paint); canvas.drawLine(16f, 3f, 16f, 7f, paint)
    } else {
      val cy = if (unit == "min") 14f else 12f
      canvas.drawCircle(12f, cy, 8f, paint)
      canvas.drawLine(12f, cy, 12f, cy - 4f, paint)
      canvas.drawLine(12f, cy, 15f, cy + 1f, paint)
      if (unit == "min") {
        canvas.drawLine(9f, 3f, 15f, 3f, paint); canvas.drawLine(12f, 3f, 12f, 6f, paint)
      }
    }
    canvas.restoreToCount(save)
  }
  override fun setAlpha(alpha: Int) {}
  override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {}
  @Suppress("DEPRECATION")
  override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}
