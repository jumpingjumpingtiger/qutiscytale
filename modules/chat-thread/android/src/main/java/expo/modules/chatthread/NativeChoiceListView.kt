package expo.modules.chatthread

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import org.json.JSONObject

/** Native radio list; persistence is acknowledged by an updated model from the owner. */
class NativeChoiceListView(context: Context, appContext: AppContext) : ExpoView(context, appContext) {
  override val shouldUseAndroidLayout = true
  private val onSelect by EventDispatcher()
  internal var onSelectSink: ((Map<String, Any>) -> Unit)? = null
  private fun select(event: Map<String, Any>) { onSelectSink?.invoke(event) ?: onSelect(event) }
  private val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(12), dp(12), dp(20)) }
  private val scroll = ScrollView(context).apply { addView(column) }
  private var lastModel: String? = null
  private var generation = 0
  private var structure = ""
  private val detailValues = mutableMapOf<String, TextView>()

  private fun bindDetail(view: TextView, item: JSONObject) {
    val value = item.optString("value")
    val selectable = item.optBoolean("selectable")
    if (!selectable && view.isTextSelectable) view.setTextIsSelectable(false)
    if (view.text.toString() != value) view.text = value
    if (selectable && !view.isTextSelectable) view.setTextIsSelectable(true)
  }

  private val choices = mutableListOf<(String, Boolean) -> Unit>()
  private fun registerChoice(id: String, label: String, row: android.view.View, title: TextView, style: (Boolean) -> Unit = {}) {
    choices.add { selected, busy ->
      val checked = selected == id
      row.isEnabled = !busy
      if (row.isSelected != checked) {
        row.isSelected = checked
        title.text = if (checked) "$label   ✓" else label
        row.contentDescription = if (checked) "$label, selected" else label
        style(checked)
      }
    }
  }
  init { addView(scroll, ViewGroup.LayoutParams(-1, -1)) }
  fun setModel(raw: String?) {
    if (raw == lastModel) return
    val previousY = scroll.scrollY; val token = ++generation
    val model = JSONObject(raw ?: "{}")
    lastModel = raw
    // Install and Cohort refresh while visible. Values and masking can change
    // without replacing the rows, scroll position or text selection.
    val shape = JSONObject(model.toString()).apply {
      remove("selected")
      remove("busy")
      if (optString("headerAction") == "mask") {
        remove("masked")
        remove("maskLabel")
        optJSONArray("items")?.let { fields ->
          for (i in 0 until fields.length()) {
            fields.getJSONObject(i).remove("value")
            fields.getJSONObject(i).remove("selectable")
          }
        }
      }
    }.toString()
    if (structure == shape) {
      if (detailValues.isNotEmpty()) model.optJSONArray("items")?.let { fields ->
        for (i in 0 until fields.length()) {
          val item = fields.getJSONObject(i)
          detailValues[item.getString("id")]?.let { bindDetail(it, item) }
        }
      }
      choices.forEach { it(model.optString("selected"), model.optBoolean("busy")) }
      return
    }
    structure = shape
    choices.clear()
    detailValues.clear()
    scroll.post { if (token == generation) scroll.scrollTo(0, previousY) }
    val palette = model.optJSONObject("palette") ?: JSONObject()
    fun color(key: String, fallback: String) = runCatching { Color.parseColor(palette.optString(key, fallback)) }.getOrDefault(Color.parseColor(fallback))
    setBackgroundColor(color("background", "#DDE7F1")); column.removeAllViews()
    val values = model.optJSONArray("items") ?: return
    for (i in 0 until values.length()) {
      val item = values.getJSONObject(i); val id = item.getString("id"); val selected = id == model.optString("selected")
      if (item.has("value")) {
        val detail = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(10), dp(16), dp(10)) }
        val current = item.optBoolean("current")
        val backgroundColor = color("background", "#DDE7F1")
        val accent = NativeUiStyle.textOn(color("tint", "#3390EC"), backgroundColor)
        detail.addView(TextView(context).apply {
          text = item.getString("label")
          textSize = NativeUiStyle.SUPPORT
          setTextColor(if (current) accent else NativeUiStyle.textOn(color("textSecondary", "#68788E"), backgroundColor))
          if (current) setTypeface(null, android.graphics.Typeface.BOLD)
        })
        val field = TextView(context).apply {
          textSize = 13f
          typeface = android.graphics.Typeface.MONOSPACE
          setTextColor(if (current) accent else color("text", "#182334"))
        }
        bindDetail(field, item)
        detailValues[id] = field
        detail.addView(field, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(5) })
        column.addView(detail, LinearLayout.LayoutParams(-1, -2))
        continue
      }
      val preview = item.optJSONObject("preview")
      if (preview != null) {
        fun tone(key: String, fallback: String) = runCatching { Color.parseColor(preview.optString(key, fallback)) }.getOrDefault(Color.parseColor(fallback))
        fun shape(value: Int, radius: Int) = GradientDrawable().apply { setColor(value); cornerRadius = dp(radius).toFloat() }
        val card = LinearLayout(context).apply {
          orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(14), dp(14), dp(14))
          background = shape(color(if (selected) "tint" else "background", if (selected) "#3390EC" else "#DDE7F1"), 18)
          isEnabled = !model.optBoolean("busy"); isSelected = selected; isFocusable = true
          contentDescription = item.getString("label") + if (selected) ", selected" else ""
          setOnClickListener { select(mapOf("id" to id)) }
        }
        val cardFill = color(if (selected) "tint" else "background", if (selected) "#3390EC" else "#DDE7F1")
        card.addView(TextView(context).apply { text = item.getString("label") + if (selected) "   ✓" else ""; textSize = 16f; setTypeface(null, 1); setTextColor(if (selected) NativeUiStyle.onFill(cardFill) else NativeUiStyle.textOn(color("text", "#182334"), cardFill)) })
        card.addView(TextView(context).apply { text = item.optString("description"); textSize = 13f; setTextColor(if (selected) NativeUiStyle.onFill(cardFill) else NativeUiStyle.textOn(color("textSecondary", "#68788E"), cardFill)) }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        val samples = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(9), dp(9), dp(9), dp(9)); background = shape(tone("background", "#DDE7F1"), 12) }
        fun bubble(label: String, backgroundKey: String, textKey: String) = TextView(context).apply { text = label; textSize = 11f; setTextColor(tone(textKey, "#182334")); background = shape(tone(backgroundKey, "#FFFFFF"), 12); setPadding(dp(11), dp(7), dp(11), dp(7)) }
        samples.addView(bubble("Hello", "bubbleTheirs", "bubbleTheirsText"))
        samples.addView(android.view.View(context), LinearLayout.LayoutParams(0, 1, 1f))
        samples.addView(bubble("Hi", "bubbleMine", "bubbleMineText"))
        listOf("background", "backgroundElement", "backgroundRecord", "tint").forEach { key -> samples.addView(android.view.View(context).apply { background = shape(tone(key, "#68788E"), 7) }, LinearLayout.LayoutParams(dp(13), dp(13)).apply { marginStart = dp(4) }) }
        card.addView(samples, LinearLayout.LayoutParams(-1, dp(70)).apply { topMargin = dp(10) })
        registerChoice(id, item.getString("label"), card, card.getChildAt(0) as TextView)
        column.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        continue
      }
      column.addView(TextView(context).apply {
        val row = this
        fun style(checked: Boolean) {
          val fill = if (checked) color("tint", "#3390EC") else Color.TRANSPARENT
          val ink = if (checked) NativeUiStyle.onFill(fill)
            else NativeUiStyle.textOn(color("text", "#182334"), color("background", "#DDE7F1"))
          row.setTextColor(ink); row.background = actionSurface(fill, ink, dp(12))
        }
        registerChoice(id, item.getString("label"), this, this) { style(it) }
        text = item.getString("label") + if (selected) "   ✓" else ""
        textSize = 16f; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), 0, dp(16), 0)
        style(selected)
        isEnabled = !model.optBoolean("busy"); isSelected = selected; isFocusable = true
        contentDescription = item.getString("label") + if (selected) ", selected" else ""
        setOnClickListener { select(mapOf("id" to id)) }
      }, LinearLayout.LayoutParams(-1, dp(58)).apply { bottomMargin = dp(4) })
    }
    val hint = model.optString("hint")
    if (hint.isNotBlank()) column.addView(TextView(context).apply { text = hint; textSize = 13f; setTextColor(color("textSecondary", "#68788E")); setPadding(dp(4), dp(12), dp(4), 0) })
  }
  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
