package expo.modules.chatthread

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

/** Native local profile search sheet for direct peers and groups. */
class NativeProfileSearchView(context: Context, private val owner: AppContext) : ExpoView(context, owner) {
  override val shouldUseAndroidLayout = true
  private val onAction by EventDispatcher()
  internal var hosted = false
  internal var onActionSink: ((Map<String, Any>) -> Unit)? = null
  private var inlineBody: LinearLayout? = null
  private fun dispatchAction(event: Map<String, Any>) { onActionSink?.invoke(event) ?: onAction(event) }
  private var model = JSONObject()
  private var dialog: Dialog? = null
  private var search: EditText? = null
  private var empty: TextView? = null
  private var count: TextView? = null
  private var list: RecyclerView? = null
  private var category = "all"
  private var query = ""
  private var generation = 0
  private var currentRows = emptyList<JSONObject>()
  private val tabs = LinkedHashMap<String, TextView>()
  private val adapter = Results()
  private val searchTask = Runnable { searchNow() }
  private var scopeKey = ""

  fun setModel(raw: String?) {
    val next = JSONObject(raw ?: "{}")
    val nextScopeKey = listOf(next.optString("scope"), next.optString("targetId"), next.optString("ownerId")).joinToString(":")
    if (scopeKey != nextScopeKey) { close(false); scopeKey = nextScopeKey; category = "all"; query = "" }
    model = next
    if (!next.optBoolean("visible")) { close(false); return }
    if (!isAttachedToWindow) return
    if (dialog == null && inlineBody == null) show()
  }

  private fun show() {
    val activity = owner.currentActivity ?: return
    val created = Dialog(activity)
    if (!hosted) dialog = created
    val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(8), dp(12), dp(10)); background = rounded(color("background", "#DDE7F1"), 22) }
    val header = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
    val heading = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL }
    val title = TextView(activity).apply { text = "Search"; textSize = 19f; setTypeface(typeface, Typeface.BOLD); setTextColor(color("text", "#182334")) }
    val subtitle = TextView(activity).apply { text = model.optString("title", "Chat"); textSize = 13f; setTextColor(color("textSecondary", "#68788E")); maxLines = 1 }
    heading.addView(title); heading.addView(subtitle)
    header.addView(heading, LinearLayout.LayoutParams(0, dp(54), 1f))
    header.addView(TextView(activity).apply { text = "×"; textSize = 25f; gravity = Gravity.CENTER; minWidth = dp(46); minHeight = dp(46); isFocusable = true; contentDescription = "Close search"; setTextColor(color("textSecondary", "#68788E")); setOnClickListener { close(true) } })
    body.addView(header)
    val input = EditText(activity).apply {
      setSingleLine(true); textSize = 16f; hint = "Search ${model.optString("title", "chat")}"; imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
      setPadding(dp(14), dp(8), dp(14), dp(8)); setTextColor(color("text", "#182334")); setHintTextColor(color("textSecondary", "#68788E")); background = rounded(color("backgroundElement", "#F0F4F8"), 14)
    }
    search = input
    body.addView(input, LinearLayout.LayoutParams(-1, dp(50)).apply { topMargin = dp(4) })
    val tabRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
    val tabBar = android.widget.HorizontalScrollView(activity).apply { isHorizontalScrollBarEnabled = false; addView(tabRow, ViewGroup.LayoutParams(-2, -2)) }
    val available = buildList {
      add("all" to "All"); add("messages" to "Messages"); add("photos" to "Photos"); add("media" to "Media"); add("files" to "Files")
      if (model.optString("scope") == "group") add("members" to "Members")
      if (model.optString("scope") == "peer") add("groups" to "Groups")
    }
    available.forEach { (key, label) ->
      val tab = TextView(activity).apply {
        text = label; textSize = NativeUiStyle.SUPPORT; gravity = Gravity.CENTER; minHeight = dp(48); isFocusable = true
        val icon = when (key) { "all" -> "all"; "messages" -> "message"; "photos" -> "photo"; "media" -> "media"; "files" -> "files"; "members", "groups" -> "members"; else -> "search" }
        setCompoundDrawables(null, ProfileActionIconDrawable(icon, color("textSecondary", "#68788E"), dp(14)), null, null)
        setPadding(dp(2), 0, dp(2), 0)
        centerVerticalIconLabel()
        setOnClickListener { category = key; updateTabs(); scheduleSearch(0) }
      }
      tabs[key] = tab
      tabRow.addView(tab, LinearLayout.LayoutParams(-2, dp(48)).apply { setMargins(dp(2), 0, dp(2), 0) })
    }
    body.addView(tabBar, LinearLayout.LayoutParams(-1, dp(50)))
    count = TextView(activity).apply { textSize = 12f; setTextColor(color("textSecondary", "#68788E")); setPadding(dp(4), dp(2), dp(4), dp(6)) }
    body.addView(count)
    val frame = FrameLayout(activity)
    val recycler = RecyclerView(activity).apply { layoutManager = LinearLayoutManager(activity); adapter = this@NativeProfileSearchView.adapter; itemAnimator = null; clipToPadding = false }
    list = recycler
    val emptyView = TextView(activity).apply {
      textSize = NativeUiStyle.SUPPORT; gravity = Gravity.CENTER
      accessibilityLiveRegion = android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE
      setPadding(dp(24), dp(18), dp(24), dp(18))
      setTextColor(NativeUiStyle.textOn(color("textSecondary", "#68788E"), color("background", "#DDE7F1")))
    }
    empty = emptyView
    frame.addView(recycler, FrameLayout.LayoutParams(-1, -1)); frame.addView(emptyView, FrameLayout.LayoutParams(-1, -1))
    body.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))
    updateTabs(); updateEmpty()
    input.setText(query)
    input.addTextChangedListener(object : TextWatcher {
      override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
      override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { query = s?.toString().orEmpty(); scheduleSearch(180) }
      override fun afterTextChanged(s: Editable?) = Unit
    })
    if (hosted) {
      inlineBody = body
      addView(body, ViewGroup.LayoutParams(-1, -1))
      return
    }
    created.setContentView(body)
    created.setOnCancelListener { onAction(mapOf("action" to "close")) }
    created.setOnDismissListener { if (dialog === created) { generation++; dialog = null; search = null; list = null; empty = null; count = null; tabs.clear() } }
    created.window?.setBackgroundDrawableResource(android.R.color.transparent)
    created.window?.setGravity(Gravity.BOTTOM)
    created.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    created.show()
    created.window?.setLayout(-1, (resources.displayMetrics.heightPixels * .618f).toInt())
  }

  private fun scheduleSearch(delay: Long) {
    generation++
    val term = query.trim()
    currentRows = emptyList(); adapter.submit(emptyList()); updateEmpty()
    count?.text = if (term.isBlank()) "Search local messages and related people or groups" else "Searching local data…"
    search?.removeCallbacks(searchTask)
    if (term.isNotBlank()) search?.postDelayed(searchTask, delay)
  }

  private fun searchNow() {
    val token = generation
    val term = query.trim()
    val identity = model.optString("ownerId")
    val target = model.optString("targetId")
    val searchScope = model.optString("scope")
    val filter = category
    NativeChatSessionStore.execute {
      val result = runCatching { NativeProfileSearchRepository.search(context, identity, target, searchScope, term, filter) }
      post {
        if (token != generation || (dialog == null && inlineBody == null)) return@post
        currentRows = result.getOrDefault(emptyList())
        adapter.submit(currentRows)
        count?.text = if (result.isSuccess) "${currentRows.size} local results" else "Search failed. Try again."
        count?.setTextColor(color(if (result.isSuccess) "textSecondary" else "danger", "#68788E"))
        updateEmpty(result.isFailure)
      }
    }
  }

  private fun updateTabs() {
    tabs.forEach { (key, view) ->
      view.isSelected = key == category
      val active = key == category
      val fill = color(if (active) "tintMuted" else "background", if (active) "#DCEEFF" else "#DDE7F1")
      val foreground = NativeUiStyle.textOn(color(if (active) "tint" else "textSecondary", "#68788E"), fill)
      view.setTextColor(foreground)
      val icon = when (key) { "all" -> "all"; "messages" -> "message"; "photos" -> "photo"; "media" -> "media"; "files" -> "files"; "members", "groups" -> "members"; else -> "search" }
      view.setPadding(dp(12), 0, dp(12), 0)
      view.setCompoundDrawables(ProfileActionIconDrawable(icon, foreground, dp(18)), null, null, null)
      view.compoundDrawablePadding = dp(6)
      view.background = actionSurface(if (active) fill else Color.TRANSPARENT, foreground, dp(12))
    }
  }
  private fun updateEmpty(failed: Boolean = false) {
    val show = currentRows.isEmpty()
    empty?.visibility = if (show) VISIBLE else GONE
    empty?.text = if (failed) "Search failed. Try again." else if (query.isBlank()) "Enter a keyword to search" else "No matching results"
    if (!show) return
    list?.visibility = VISIBLE
  }
  private fun close(notify: Boolean) {
    if (hosted && notify) { dispatchAction(mapOf("action" to "close")); return }
    search?.removeCallbacks(searchTask)
    generation++
    dialog?.dismiss(); dialog = null; tabs.clear()
    inlineBody?.let { removeView(it) }; inlineBody = null
    if (notify) dispatchAction(mapOf("action" to "close"))
  }
  override fun onAttachedToWindow() { super.onAttachedToWindow(); setModel(model.toString()) }
  override fun onDetachedFromWindow() { close(false); super.onDetachedFromWindow() }

  private inner class Results : RecyclerView.Adapter<ResultRow>() {
    private var rows = emptyList<JSONObject>()
    fun submit(next: List<JSONObject>) {
      val old = rows
      val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
        override fun getOldListSize() = old.size
        override fun getNewListSize() = next.size
        override fun areItemsTheSame(a: Int, b: Int) = old[a].optString("kind") == next[b].optString("kind") && old[a].optString("id") == next[b].optString("id")
        override fun areContentsTheSame(a: Int, b: Int) = old[a].toString() == next[b].toString()
      })
      rows = next; diff.dispatchUpdatesTo(this)
    }
    override fun getItemCount() = rows.size
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = ResultRow(LinearLayout(parent.context))
    override fun onBindViewHolder(holder: ResultRow, position: Int) {
      val row = rows[position]
      holder.title.text = row.optString("title")
      holder.subtitle.text = when (row.optString("kind")) {
        "message" -> DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(row.optLong("timestamp")))
        else -> row.optString("subtitle")
      }
      holder.root.setOnClickListener {
        val event = mapOf("action" to "select", "kind" to row.optString("kind"), "id" to row.optString("id"), "conversationId" to row.optString("conversationId"))
        close(false); dispatchAction(event)
      }
    }
  }
  private inner class ResultRow(val root: LinearLayout) : RecyclerView.ViewHolder(root) {
    val title = TextView(root.context).apply { textSize = 15f; setTypeface(typeface, Typeface.BOLD); setTextColor(color("text", "#182334")); maxLines = 2 }
    val subtitle = TextView(root.context).apply { textSize = 12f; setTextColor(color("textSecondary", "#68788E")); maxLines = 1 }
    init {
      root.orientation = LinearLayout.VERTICAL; root.gravity = Gravity.CENTER_VERTICAL; root.setPadding(dp(12), dp(8), dp(12), dp(8)); root.layoutParams = RecyclerView.LayoutParams(-1, dp(66)); root.isFocusable = true
      root.addView(title); root.addView(subtitle)
    }
  }

  private fun color(key: String, fallback: String) = runCatching { Color.parseColor(model.optJSONObject("palette")?.optString(key, fallback) ?: fallback) }.getOrDefault(Color.parseColor(fallback))
  private fun rounded(color: Int, radius: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }
  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
