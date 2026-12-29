package expo.modules.chatthread

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.text.InputFilter
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import org.json.JSONObject

/** Native Android group/plaza creation form; route and permission handoffs stay in Expo. */
class NativeGroupCreateView(context: Context, appContext: AppContext) : ExpoView(context, appContext) {
  override val shouldUseAndroidLayout = true
  private val onAction by EventDispatcher()
  internal var onActionSink: ((Map<String, Any>) -> Unit)? = null
  private fun dispatchOnAction(event: Map<String, Any>) {
    onActionSink?.invoke(event) ?: onAction(event)
  }
  private val column = LinearLayout(context).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(dp(20), dp(24), dp(20), dp(28))
  }
  private val nameInput = EditText(context).apply {
    hint = "Group name"
    setSingleLine(true)
    filters = arrayOf(InputFilter.LengthFilter(80))
    textSize = 16f
    setPadding(dp(14), dp(12), dp(14), dp(12))
    imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
  }
  private val optionViews = linkedMapOf<String, TextView>()
  private val hintView = TextView(context).apply { textSize = 14f; visibility = GONE }
  private val submit = TextView(context).apply {
    text = "Create"
    textSize = 16f
    gravity = Gravity.CENTER
    minHeight = dp(52)
    setTypeface(null, Typeface.BOLD)
    isFocusable = true
  }
  private var selectedType = "lan_unbound"
  private var busy = false
  private var rawModel = ""
  private var palette = JSONObject()

  init {
    addView(android.widget.ScrollView(context).apply {
      isFillViewport = false
      addView(column)
    }, ViewGroup.LayoutParams(-1, -1))
    column.addView(TextView(context).apply {
      text = "Create a group"
      textSize = 26f
      setTypeface(null, Typeface.BOLD)
    }, LinearLayout.LayoutParams(-1, -2))
    column.addView(TextView(context).apply {
      text = "Choose who can discover and join this space."
      textSize = 14f
      setPadding(0, dp(6), 0, dp(18))
    }, LinearLayout.LayoutParams(-1, -2))
    column.addView(nameInput, LinearLayout.LayoutParams(-1, dp(54)).apply { bottomMargin = dp(18) })
    column.addView(TextView(context).apply {
      text = "Group type"
      textSize = 16f
      setTypeface(null, Typeface.BOLD)
      setPadding(0, 0, 0, dp(8))
    }, LinearLayout.LayoutParams(-1, -2))
    addOption("lan_unbound", "LAN unbound", "People on the same LAN can discover it")
    addOption("lan_bound", "LAN bound", "Only people on the same Wi-Fi access point")
    addOption("plaza", "Public plaza", "A public local feed with anonymous posts")
    column.addView(hintView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
    column.addView(submit, LinearLayout.LayoutParams(-1, dp(52)).apply { topMargin = dp(20) })
    submit.setOnClickListener {
      val name = nameInput.text?.toString()?.trim().orEmpty()
      if (!busy && name.isNotEmpty()) dispatchOnAction(mapOf("action" to "create", "name" to name, "groupType" to selectedType))
    }
    nameInput.addTextChangedListener(object : android.text.TextWatcher {
      override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
      override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { updateEnabled() }
      override fun afterTextChanged(s: android.text.Editable?) {}
    })
    applyPalette()
    renderOptions()
    updateEnabled()
  }

  fun setModel(raw: String?) {
    val value = raw ?: "{}"
    if (value == rawModel) return
    rawModel = value
    val model = runCatching { JSONObject(value) }.getOrDefault(JSONObject())
    palette = model.optJSONObject("palette") ?: JSONObject()
    busy = model.optBoolean("busy")
    val nextType = model.optString("groupType").takeIf { it in optionViews.keys }
    if (nextType != null && nextType != selectedType) selectedType = nextType
    hintView.text = model.optString("hint")
    hintView.visibility = if (hintView.text.isNullOrBlank()) GONE else VISIBLE
    applyPalette()
    renderOptions()
    updateEnabled()
  }

  private fun addOption(id: String, title: String, description: String) {
    val card = LinearLayout(context).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(14), dp(12), dp(14), dp(12))
      isFocusable = true
      contentDescription = "$title. $description"
    }
    card.addView(TextView(context).apply { text = title; textSize = 16f; setTypeface(null, Typeface.BOLD) })
    card.addView(TextView(context).apply { text = description; textSize = 13f; setPadding(0, dp(3), 0, 0) })
    card.setOnClickListener { if (!busy) { selectedType = id; renderOptions() } }
    optionViews[id] = card.getChildAt(0) as TextView
    card.tag = id
    column.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
  }

  private fun renderOptions() {
    val tint = color("tint", "#187A58")
    val foreground = color("text", "#182334")
    val secondary = color("textSecondary", "#68788E")
    val element = color("backgroundElement", "#F0F4F8")
    for (index in 0 until column.childCount) {
      val card = column.getChildAt(index) as? LinearLayout ?: continue
      val id = card.tag as? String ?: continue
      val selected = id == selectedType
      card.isSelected = selected
      card.contentDescription = "${(card.getChildAt(0) as? TextView)?.text}. ${if (selected) "Selected. " else ""}${(card.getChildAt(1) as? TextView)?.text}"
      val fill = if (selected) color("tintMuted", "#DCEFE8") else element
      val ink = NativeUiStyle.textOn(if (selected) tint else foreground, fill)
      card.background = actionSurface(fill, tint, dp(14))
      (card.getChildAt(0) as? TextView)?.apply {
        setTextColor(ink)
        setCompoundDrawables(null, null, if (selected) ProfileActionIconDrawable("check", ink, dp(20)) else null, null)
      }
      (card.getChildAt(1) as? TextView)?.setTextColor(NativeUiStyle.textOn(secondary, fill))
      card.isEnabled = !busy
      card.alpha = if (busy) 0.6f else 1f
    }
  }

  private fun applyPalette() {
    val background = color("background", "#DDE7F1")
    val foreground = color("text", "#182334")
    val secondary = color("textSecondary", "#68788E")
    val tint = color("tint", "#187A58")
    setBackgroundColor(background)
    fun walk(view: android.view.View) {
      when (view) {
        is TextView -> {
          view.setTextColor(if (view === hintView) color("danger", "#B42318") else if (view.text.toString().startsWith("Choose who") || view.text.toString().contains("People on the same") || view.text.toString().contains("Only people") || view.text.toString().contains("A public local")) secondary else foreground)
          if (view === submit) view.setTextColor(NativeUiStyle.onFill(tint))
        }
        is ViewGroup -> for (index in 0 until view.childCount) walk(view.getChildAt(index))
      }
    }
    walk(column)
    nameInput.setTextColor(foreground)
    nameInput.setHintTextColor(secondary)
    nameInput.background = GradientDrawable().apply {
      setColor(color("backgroundElement", "#F0F4F8")); cornerRadius = dp(12).toFloat()
    }
    submit.background = actionSurface(tint, Color.WHITE, dp(14))
  }

  private fun updateEnabled() {
    submit.isEnabled = !busy && !nameInput.text.isNullOrBlank()
    submit.alpha = if (submit.isEnabled) 1f else 0.55f
    submit.text = if (busy) "Creating…" else "Create"
    nameInput.isEnabled = !busy
    optionViews.values.forEach { it.isEnabled = !busy }
    renderOptions()
  }

  private fun color(key: String, fallback: String) = runCatching {
    Color.parseColor(palette.optString(key, fallback))
  }.getOrDefault(Color.parseColor(fallback))

  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
