package expo.modules.chatthread

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import org.json.JSONObject

/** Native local plaza search, including scoped SQLite reads and pagination. */
class NativePlazaSearchView(context: Context, owner: AppContext) : ExpoView(context, owner) {
  override val shouldUseAndroidLayout = true
  private val onOpen by EventDispatcher()
  internal var onOpenSink: ((Map<String, Any>) -> Unit)? = null
  private fun dispatchOnOpen(event: Map<String, Any>) {
    onOpenSink?.invoke(event) ?: onOpen(event)
  }
  internal var onResult: ((String) -> Unit)? = null
  private var category = "all"
  private val categoryButtons = mutableMapOf<String, TextView>()
  private var palette = JSONObject()
  private var rows = emptyList<JSONObject>()
  private var scope = ""
  private var ownerId = ""
  private var plazaId = ""
  private var generation = 0
  private var loading = false
  private var model = JSONObject()
  private val searchTask = Runnable { searchPage(false) }
  private val search = EditText(context).apply {
    setSingleLine(true); textSize = 16f; setPadding(dp(16), dp(8), dp(16), dp(8))
    imeOptions = EditorInfo.IME_ACTION_SEARCH; inputType = android.text.InputType.TYPE_CLASS_TEXT
  }
  private val manager = LinearLayoutManager(context)
  private val adapter = Results()
  private val list = RecyclerView(context).apply { layoutManager = manager; adapter = this@NativePlazaSearchView.adapter; itemAnimator = null; clipToPadding = false }
  private val empty = TextView(context).apply { gravity = Gravity.TOP; setPadding(dp(20), dp(18), dp(20), dp(20)) }
  private val footer = TextView(context).apply { gravity = Gravity.CENTER; minHeight = dp(48); setOnClickListener { if (isEnabled) searchPage(true) } }
  private var hasMore = false

  init {
    val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    addView(column, android.view.ViewGroup.LayoutParams(-1, -1))
    setBackgroundColor(Color.TRANSPARENT)
    column.addView(search, LinearLayout.LayoutParams(-1, dp(56)))
    val tabs = LinearLayout(context)
    listOf("all" to "All", "messages" to "Posts", "photos" to "Photos", "media" to "Media", "files" to "Files").forEach { (key, label) ->
      val tab = TextView(context).apply {
        text = label; textSize = NativeUiStyle.SUPPORT; gravity = Gravity.CENTER; minHeight = dp(48); isFocusable = true
        val icon = when (key) { "all" -> "all"; "messages" -> "message"; "photos" -> "photo"; "media" -> "media"; else -> "files" }
        setCompoundDrawables(null, ProfileActionIconDrawable(icon, color("textSecondary", "#68788E"), dp(14)), null, null)
        setPadding(dp(2), 0, dp(2), 0)
        centerVerticalIconLabel()
        setOnClickListener { category = key; generation++; loading = false; searchPage(false) }
      }
      categoryButtons[key] = tab
      tabs.addView(tab, LinearLayout.LayoutParams(-2, dp(48)).apply { setMargins(dp(2), 0, dp(2), 0) })
    }
    column.addView(android.widget.HorizontalScrollView(context).apply {
      isHorizontalScrollBarEnabled = false
      addView(tabs)
    }, LinearLayout.LayoutParams(-1, dp(52)))
    val body = android.widget.FrameLayout(context)
    body.addView(list, android.widget.FrameLayout.LayoutParams(-1, -1))
    body.addView(empty, android.widget.FrameLayout.LayoutParams(-1, -1))
    column.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
    column.addView(footer, LinearLayout.LayoutParams(-1, -2))
    search.addTextChangedListener(object : TextWatcher {
      override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
      override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
        generation++; loading = false
        renderResults(emptyList(), false, s?.isNotBlank() == true)
        removeCallbacks(searchTask); postDelayed(searchTask, 200)
      }
      override fun afterTextChanged(s: Editable?) = Unit
    })
  }

  fun setModel(raw: String?) {
    model = JSONObject(raw ?: "{}")
    val nextOwner = model.optString("ownerId")
    val nextPlaza = model.optString("plazaId")
    val nextScope = "$nextOwner:$nextPlaza"
    if (nextScope != scope) {
      scope = nextScope; ownerId = nextOwner; plazaId = nextPlaza
      generation++; loading = false; category = "all"; search.setText("")
      removeCallbacks(searchTask)
      model.put("rows", org.json.JSONArray()).put("hasMore", false).put("loading", false).put("error", "")
    } else model.put("rows", org.json.JSONArray(rows)).put("hasMore", hasMore).put("loading", loading)
    renderModel()
  }
  private fun renderModel() {
    val nextPalette = model.optJSONObject("palette") ?: JSONObject()
    val paletteChanged = palette.toString() != nextPalette.toString()
    palette = nextPalette
    categoryButtons.forEach { (key, button) ->
      val active = key == category
      val fill = color(if (active) "tintMuted" else "background", if (active) "#DCEEFF" else "#DDE7F1")
      val foreground = NativeUiStyle.textOn(color(if (active) "tint" else "textSecondary", "#68788E"), fill)
      val icon = when (key) { "all" -> "all"; "messages" -> "message"; "photos" -> "photo"; "media" -> "media"; else -> "files" }
      button.isSelected = active; button.setTextColor(foreground); button.setTypeface(null, if (active) 1 else 0)
      button.setPadding(dp(12), 0, dp(12), 0); button.compoundDrawablePadding = dp(6)
      button.setCompoundDrawables(ProfileActionIconDrawable(icon, foreground, dp(18)), null, null, null)
      button.background = actionSurface(if (active) fill else Color.TRANSPARENT, foreground, dp(12))
    }
    search.hint = model.optString("placeholder", "Search local messages / files")
    search.setTextColor(color("text", "#182334")); search.setHintTextColor(color("textSecondary", "#68788E"))
    search.background = rounded(color("backgroundElement", "#F0F4F8"), 18)
    val values = model.optJSONArray("rows") ?: org.json.JSONArray()
    val next = ArrayList<JSONObject>(values.length())
    for (i in 0 until values.length()) next.add(values.getJSONObject(i))
    val old = rows
    val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
      override fun getOldListSize() = old.size
      override fun getNewListSize() = next.size
      override fun areItemsTheSame(a: Int, b: Int) = old[a].optString("id") == next[b].optString("id")
      override fun areContentsTheSame(a: Int, b: Int) = !paletteChanged && old[a].toString() == next[b].toString()
    })
    rows = next; diff.dispatchUpdatesTo(adapter)
    empty.text = when {
      model.optString("error").isNotBlank() -> model.optString("error")
      model.optBoolean("loading") && next.isEmpty() -> "Searching this device…"
      else -> model.optString("empty", "Search messages received on this phone.")
    }
    empty.setTextColor(if (model.optString("error").isNotBlank()) color("danger", "#B42318") else color("textSecondary", "#68788E"))
    empty.visibility = if (next.isEmpty()) VISIBLE else GONE
    hasMore = model.optBoolean("hasMore")
    footer.text = when { !hasMore -> ""; model.optBoolean("loading") -> "Loading…"; else -> "Load more" }
    val footerTint = color("tint", "#187A58")
    footer.setTextColor(footerTint); footer.visibility = if (hasMore) VISIBLE else GONE
    footer.setCompoundDrawablesRelative(null, null, ProfileActionIconDrawable("forward", footerTint, dp(16)), null)
    footer.background = rounded(color("tintMuted", "#DCEEFF"), 10)
    footer.isEnabled = !model.optBoolean("loading")
    list.setBackgroundColor(color("background", "#DDE7F1"))
  }

  private fun renderResults(next: List<JSONObject>, more: Boolean, pending: Boolean, error: String = "") {
    loading = pending
    model.put("rows", org.json.JSONArray(next)).put("hasMore", more).put("loading", pending).put("error", error)
      .put("empty", if (search.text.isNullOrBlank()) "Search messages received on this phone." else "No local matches")
    renderModel()
  }
  private fun searchPage(append: Boolean) {
    if (append && (loading || !hasMore)) return
    val query = search.text.toString().trim()
    if (query.isBlank() || ownerId.isBlank() || plazaId.isBlank()) { renderResults(emptyList(), false, false); return }
    val token = ++generation
    val owner = ownerId; val plaza = plazaId
    val filter = category
    val existing = if (append) rows else emptyList()
    renderResults(existing, if (append) hasMore else false, true)
    NativeChatSessionStore.execute {
      val result = runCatching { NativePlazaSearchRepository.search(context, owner, plaza, query, if (append) existing.lastOrNull() else null, filter) }
      post {
        if (token == generation && isAttachedToWindow) {
          result.fold({ found -> renderResults(existing + found.take(40), found.size > 40, false) },
            { renderResults(existing, append && hasMore, false, "Could not search local messages.") })
        }
      }
    }
  }
  override fun onDetachedFromWindow() { generation++; removeCallbacks(searchTask); super.onDetachedFromWindow() }
  override fun onAttachedToWindow() { super.onAttachedToWindow(); if (search.text.isNotBlank()) post(searchTask) }

  private inner class Results : RecyclerView.Adapter<Row>() {
    override fun getItemCount() = rows.size
    override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int) = Row()
    override fun onBindViewHolder(holder: Row, position: Int) = holder.bind(rows[position])
  }
  private inner class Row : RecyclerView.ViewHolder(LinearLayout(context)) {
    private val card = itemView as LinearLayout
    fun bind(row: JSONObject) {
      card.orientation = LinearLayout.VERTICAL; card.setPadding(dp(16), dp(12), dp(16), dp(12))
      card.background = GradientDrawable().apply { setColor(color("background", "#DDE7F1")) }
      card.removeAllViews()
      fun text(value: String, size: Float, foreground: Int) = TextView(context).apply { this.text = value; textSize = size; setTextColor(foreground); maxLines = if (size > 15f) 2 else 1 }
      card.addView(text(row.optString("nickname"), 16f, color("text", "#182334")))
      card.addView(text(row.optString("preview"), 14f, color("textSecondary", "#68788E")))
      card.addView(text(row.optString("time"), 12f, color("textSecondary", "#68788E")))
      card.setOnClickListener { val id = row.optString("id"); onResult?.invoke(id) ?: dispatchOnOpen(mapOf("id" to id)) }
      card.isFocusable = true
      card.layoutParams = RecyclerView.LayoutParams(-1, -2)
    }
  }
  private fun color(key: String, fallback: String) = runCatching { Color.parseColor(palette.optString(key, fallback)) }.getOrDefault(Color.parseColor(fallback))
  private fun rounded(color: Int, radius: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }
  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
