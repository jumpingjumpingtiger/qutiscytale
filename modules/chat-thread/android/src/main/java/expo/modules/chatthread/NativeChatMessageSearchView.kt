package expo.modules.chatthread

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.content.Context.INPUT_METHOD_SERVICE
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

/** Native, paged local message search screen for a single Android conversation. */
class NativeChatMessageSearchView(context: Context, private val owner: AppContext) : ExpoView(context, owner) {
  override val shouldUseAndroidLayout = true
  private val onAction by EventDispatcher()
  internal var onActionSink: ((Map<String, Any>) -> Unit)? = null
  private fun dispatchOnAction(event: Map<String, Any>) {
    onActionSink?.invoke(event) ?: onAction(event)
  }
  private var model = JSONObject()
  private var scopeKey = ""
  private var query = ""
  private var generation = 0
  private var busy = false
  private var pending: Pair<Int, Int>? = null
  private var hasMore = false
  private var failed = false
  private var rows = emptyList<JSONObject>()
  private var input: EditText? = null
  private var status: TextView? = null
  private var empty: TextView? = null
  private var list: RecyclerView? = null
  private val adapter = Results()
  private val debounce = Runnable { loadPage(0, generation) }
  private val pageSize = 40

  fun setModel(raw: String?) {
    val next = JSONObject(raw ?: "{}")
    val nextScope = "${next.optString("ownerId")}:${next.optString("conversationId")}"
    val needsInitialRebuild = scopeKey.isEmpty() && childCount > 0 && isAttachedToWindow
    if (scopeKey != nextScope) {
      scopeKey = nextScope
      query = ""
      rows = emptyList()
      hasMore = false
      failed = false
      pending = null
      generation++
      adapter.submit(rows)
      updateStatus("Search text and file names saved on this device")
      updateEmpty()
    }
    model = next
    if (needsInitialRebuild) removeAllViews()
    if (childCount == 0 && isAttachedToWindow) buildContent()
    input?.hint = "Search in ${model.optString("title", "Chat")}"
  }

  private fun buildContent() {
    val body = LinearLayout(context).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(16), dp(12), dp(16), dp(8))
      setBackgroundColor(color("background", "#FFFFFF"))
    }
    val searchInput = EditText(context).apply {
      setSingleLine(true)
      textSize = 16f
      hint = "Search in ${model.optString("title", "Chat")}"
      imeOptions = EditorInfo.IME_ACTION_SEARCH
      setPadding(dp(14), dp(8), dp(14), dp(8))
      setTextColor(color("text", "#182334"))
      setHintTextColor(color("textSecondary", "#68788E"))
      background = rounded(color("backgroundElement", "#F0F4F8"), 14)
    }
    input = searchInput
    body.addView(searchInput, LinearLayout.LayoutParams(-1, dp(50)))
    val helper = TextView(context).apply {
      textSize = NativeUiStyle.SUPPORT
      accessibilityLiveRegion = android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE
      setPadding(dp(2), dp(8), dp(2), dp(8))
      setTextColor(color("textSecondary", "#68788E"))
      text = "Search text and file names saved on this device"
    }
    status = helper
    body.addView(helper)
    val frame = FrameLayout(context)
    val recycler = RecyclerView(context).apply {
      layoutManager = LinearLayoutManager(context)
      adapter = this@NativeChatMessageSearchView.adapter
      itemAnimator = null
      clipToPadding = false
      overScrollMode = OVER_SCROLL_NEVER
    }
    list = recycler
    recycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
      override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
        if (dy <= 0 || !hasMore || busy) return
        val manager = recyclerView.layoutManager as? LinearLayoutManager ?: return
        if (manager.findLastVisibleItemPosition() >= adapter.itemCount - 4) loadPage(rows.size, generation)
      }
    })
    val emptyView = TextView(context).apply {
      textSize = NativeUiStyle.SUPPORT
      accessibilityLiveRegion = android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE
      gravity = Gravity.CENTER
      setPadding(dp(24), dp(18), dp(24), dp(18))
      setTextColor(color("textSecondary", "#68788E"))
      text = "Enter a keyword to find a message"
    }
    empty = emptyView
    frame.addView(recycler, FrameLayout.LayoutParams(-1, -1))
    frame.addView(emptyView, FrameLayout.LayoutParams(-1, -1))
    body.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))
    addView(body, LayoutParams(-1, -1))
    searchInput.addTextChangedListener(object : TextWatcher {
      override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
      override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
        query = s?.toString().orEmpty()
        scheduleSearch()
      }
      override fun afterTextChanged(s: Editable?) = Unit
    })
    searchInput.setOnEditorActionListener { _, action, _ ->
      if (action == EditorInfo.IME_ACTION_SEARCH) { searchInput.removeCallbacks(debounce); loadPage(0, generation); true } else false
    }
    adapter.onSelect = { row ->
      val id = row.optString("message_id")
      if (id.isNotBlank()) {
        (context.getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
          ?.hideSoftInputFromWindow(searchInput.windowToken, 0)
        dispatchOnAction(mapOf("action" to "select", "id" to id))
      }
    }
    updateEmpty()
  }

  private fun scheduleSearch() {
    generation++
    pending = null
    hasMore = false
    failed = false
    rows = emptyList()
    adapter.submit(rows)
    val term = query.trim()
    updateStatus(if (term.isBlank()) "Search text and file names saved on this device" else "Searching this conversation…")
    updateEmpty()
    input?.removeCallbacks(debounce)
    if (term.isNotBlank()) input?.postDelayed(debounce, 200)
  }

  private fun loadPage(offset: Int, token: Int) {
    if (token != generation || query.trim().isBlank()) return
    if (busy) { pending = token to offset; return }
    busy = true
    failed = false
    updateStatus("Searching this conversation…")
    updateEmpty()
    val ownerId = model.optString("ownerId")
    val conversationId = model.optString("conversationId")
    val term = query.trim()
    NativeChatSessionStore.execute {
      val result = runCatching {
        NativeAppRepository.searchConversationMessages(context, ownerId, conversationId, term, pageSize + 1, offset)
      }
      post {
        busy = false
        if (token == generation) {
          if (result.isSuccess) {
            val page = runCatching { org.json.JSONArray(result.getOrThrow()) }.getOrNull()
            if (page == null) {
              failed = true
              updateStatus("Search failed. Tap to retry.", true)
              updateEmpty()
            } else {
              hasMore = page.length() > pageSize
              failed = false
              val pageRows = (0 until minOf(page.length(), pageSize)).map { page.getJSONObject(it) }
              rows = if (offset == 0) pageRows else rows + pageRows.filter { row -> rows.none { it.optString("message_id") == row.optString("message_id") } }
              adapter.submit(rows)
              updateStatus("${rows.size}${if (hasMore) "+" else ""} results · On this device")
              updateEmpty()
            }
          } else {
            failed = true
            updateStatus("Search failed. Tap to retry.", true)
            updateEmpty()
          }
        }
        val queued = pending
        pending = null
        if (queued != null && queued.first == generation) loadPage(queued.second, queued.first)
      }
    }
  }

  private fun updateStatus(text: String, failed: Boolean = false) {
    status?.text = text
    status?.setTextColor(color(if (failed) "danger" else "textSecondary", if (failed) "#C0392B" else "#68788E"))
    status?.isClickable = failed
    status?.setOnClickListener(if (failed) android.view.View.OnClickListener {
      loadPage(if (rows.isEmpty()) 0 else rows.size, generation)
    } else null)
  }

  private fun updateEmpty() {
    val show = rows.isEmpty()
    empty?.visibility = if (show) VISIBLE else GONE
    empty?.text = if (query.isBlank()) "Enter a keyword to find a message"
      else if (busy) "Searching…" else if (failed) "Search failed. Tap to retry." else "No matching messages"
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    if (childCount == 0) buildContent()
    else if (query.isNotBlank()) {
      val resumeOffset = if (rows.isEmpty()) 0 else rows.size
      val interrupted = rows.isEmpty() || (hasMore && status?.text?.toString()?.startsWith("Searching") == true)
      if (interrupted) {
        if (busy) pending = generation to resumeOffset else loadPage(resumeOffset, generation)
      } else {
        updateStatus("${rows.size}${if (hasMore) "+" else ""} results · On this device")
      }
    }
  }

  override fun onDetachedFromWindow() {
    generation++
    pending = null
    input?.removeCallbacks(debounce)
    super.onDetachedFromWindow()
  }

  private inner class Results : RecyclerView.Adapter<ResultRow>() {
    private var items = emptyList<JSONObject>()
    var onSelect: ((JSONObject) -> Unit)? = null
    fun submit(next: List<JSONObject>) {
      val old = items
      val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
        override fun getOldListSize() = old.size
        override fun getNewListSize() = next.size
        override fun areItemsTheSame(a: Int, b: Int) = old[a].optString("message_id") == next[b].optString("message_id")
        override fun areContentsTheSame(a: Int, b: Int) = old[a].toString() == next[b].toString()
      })
      items = next
      diff.dispatchUpdatesTo(this)
    }
    override fun getItemCount() = items.size
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = ResultRow(LinearLayout(parent.context))
    override fun onBindViewHolder(holder: ResultRow, position: Int) {
      val row = items[position]
      val senderId = row.optString("sender_identity_id")
      val outgoing = row.optInt("is_outgoing") != 0
      val sender = if (outgoing) "You" else senderId.take(10)
      val timestamp = row.optLong("created_at")
      holder.meta.text = "$sender · ${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(timestamp))}"
      holder.message.text = snippet(searchableText(row), query)
      holder.root.setOnClickListener { onSelect?.invoke(row) }
    }
  }

  private inner class ResultRow(val root: LinearLayout) : RecyclerView.ViewHolder(root) {
    val meta = TextView(root.context).apply { textSize = 12f; setTextColor(color("textSecondary", "#68788E")); maxLines = 1 }
    val message = TextView(root.context).apply { textSize = 16f; setTextColor(color("text", "#182334")); maxLines = 3 }
    init {
      root.orientation = LinearLayout.VERTICAL
      root.gravity = Gravity.CENTER_VERTICAL
      root.setPadding(dp(4), dp(12), dp(4), dp(12))
      root.isFocusable = true
      root.addView(meta)
      root.addView(message, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
      root.addView(android.view.View(root.context).apply { setBackgroundColor(color("border", "#DDE4EC")) }, LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(10) })
    }
  }

  private fun searchableText(row: JSONObject): String {
    val plaintext = row.optString("plaintext")
    if (row.optString("message_type") == "file") return runCatching { JSONObject(plaintext).optString("fileName") }.getOrDefault("Attachment").ifBlank { "Attachment" }
    val prefix = "qc:chat_reply:"
    if (plaintext.startsWith(prefix)) return runCatching { JSONObject(plaintext.removePrefix(prefix)).optString("text") }.getOrDefault(plaintext)
    return plaintext
  }

  private fun snippet(value: String, term: String): String {
    val index = value.indexOf(term.trim(), ignoreCase = true).coerceAtLeast(0)
    val start = (index - 45).coerceAtLeast(0)
    val end = (index + term.trim().length + 100).coerceAtMost(value.length)
    return (if (start > 0) "…" else "") + value.substring(start, end) + if (end < value.length) "…" else ""
  }

  private fun color(key: String, fallback: String): Int = runCatching {
    Color.parseColor(model.optJSONObject("palette")?.optString(key, fallback) ?: fallback)
  }.getOrDefault(Color.parseColor(fallback))
  private fun rounded(value: Int, radius: Int) = GradientDrawable().apply { setColor(value); cornerRadius = dp(radius).toFloat() }
  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
