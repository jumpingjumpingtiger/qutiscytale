package expo.modules.chatthread

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import expo.modules.lantransport.NativeDiscoverySnapshot
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/** Activity-owned sheet. A single dialog owns backdrop, keyboard, close and filtered recipients. */
class NativeProfileSheetView(context: Context, private val owner: AppContext) : ExpoView(context, owner) {
  private val onAction by EventDispatcher()
  internal var hosted = false
  internal var onActionSink: ((Map<String, Any>) -> Unit)? = null
  private var inlineBody: LinearLayout? = null
  private val presented get() = inlineBody != null || dialog?.isShowing == true
  private fun dispatchAction(event: Map<String, Any>) { onActionSink?.invoke(event) ?: onAction(event) }
  private var model = JSONObject()
  private var dialog: Dialog? = null
  private var input: EditText? = null
  private var results: RecyclerView? = null
  private var status: TextView? = null
  private var title: TextView? = null
  private var recipients = emptyList<JSONObject>()
  private var filtered = emptyList<JSONObject>()
  private var sendGeneration = 0
  private var pendingKey = ""
  private val pending get() = pendingKey.isNotBlank()
  private fun setSending(key: String) {
    if (key == pendingKey) return
    val previous = pendingKey
    pendingKey = key
    filtered.forEachIndexed { index, row ->
      val id = row.optString("key")
      if (id == previous || id == key) adapter.notifyItemChanged(index)
    }
  }
  private var scope = ""
  private var nativeRecipientKey = ""
  private var recipientGeneration = 0
  private var recipientLoading = false
  private var discoverySubscribed = false
  private val recipientRefresh = Runnable {
    if (isAttachedToWindow && presented && model.optBoolean("nativeRecipients")) {
      loadNativeRecipients(model.optString("ownerId"))
    }
  }
  private val discoveryListener: () -> Unit = {
    post {
      removeCallbacks(recipientRefresh)
      postDelayed(recipientRefresh, 180L)
    }
  }
  private var recipientKind = "peer"
  private val tabs = mutableMapOf<String, TextView>()
  private val adapter = Rows()
  fun setModel(raw: String?) {
    val next = JSONObject(raw ?: "{}")
    val nextScope = next.optString("scope")
    if (scope != nextScope) { close(false); scope = nextScope; recipientKind = "peer"; nativeRecipientKey = "" }
    model = next
    if (!next.optBoolean("visible")) { close(false); return }
    if (!isAttachedToWindow) return
    if (dialog == null && inlineBody == null) show()
    if (next.has("busyKey") && !next.optBoolean("nativeTextSend") && !next.optBoolean("nativeAttachmentSend") && next.optString("mode") != "group-invite") setSending(next.optString("busyKey"))
    title?.text = next.optString("title", "Share")
    if (next.optBoolean("nativeRecipients")) {
      val key = next.optString("ownerId")
      val recipientKey = if (next.optString("mode") == "group-invite") {
        listOf("group-invite", key, next.optString("sourceGroupId"), next.optString("targetType")).joinToString("|")
      } else key
      if (!discoverySubscribed) {
        NativeDiscoverySnapshot.subscribe(discoveryListener)
        discoverySubscribed = true
      }
      if (nativeRecipientKey != recipientKey) {
        nativeRecipientKey = recipientKey
        recipients = emptyList()
        recipientLoading = true
        loadNativeRecipients(key)
      }
    } else {
      nativeRecipientKey = ""
      recipientLoading = false
      val values = next.optJSONArray("rows") ?: org.json.JSONArray()
      recipients = (0 until values.length()).map { values.getJSONObject(it) }
    }
    filter()
  }
  private fun loadNativeRecipients(ownerId: String) {
    val token = ++recipientGeneration
    NativeChatSessionStore.execute {
      val result = runCatching {
        if (model.optString("mode") == "group-invite") {
          NativeGroupInviteRecipientRepository.rows(
            context,
            ownerId,
            model.optString("sourceGroupId"),
            model.optString("targetType"),
          )
        } else NativeShareRecipientRepository.recipients(context, ownerId)
      }
      post {
        if (token != recipientGeneration || !isAttachedToWindow || !model.optBoolean("nativeRecipients") ||
          model.optString("ownerId") != ownerId) return@post
        recipientLoading = false
        recipients = result.getOrDefault(emptyList())
        filter()
      }
    }
  }
  private fun show() {
    val activity = owner.currentActivity ?: return
    val created = Dialog(activity)
    if (!hosted) dialog = created
    val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(8), dp(12), dp(12)); background = GradientDrawable().apply { setColor(color("background", "#DDE7F1")); cornerRadius = dp(22).toFloat() } }
    val header = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
    title = TextView(activity).apply { textSize = 19f; setTextColor(color("text", "#182334")); setPadding(dp(8), dp(8), dp(8), dp(8)) }
    header.addView(title, LinearLayout.LayoutParams(0, dp(52), 1f))
    header.addView(TextView(activity).apply { text = "×"; textSize = 25f; gravity = Gravity.CENTER; setTextColor(color("textSecondary", "#68788E")); contentDescription = "Close share panel"; setOnClickListener { close(true) } }, LinearLayout.LayoutParams(dp(48), dp(48)))
    body.addView(header)
    if (model.optBoolean("tabs")) {
      val bar = LinearLayout(activity)
      listOf("peer" to "People", "group" to "Groups").forEach { (kind, label) ->
        val tab = TextView(activity).apply { text = label; gravity = Gravity.CENTER; minHeight = dp(44); isFocusable = true; setOnClickListener { recipientKind = kind; filter() } }
        tabs[kind] = tab; bar.addView(tab, LinearLayout.LayoutParams(0, -2, 1f))
      }
      body.addView(bar)
    }
    if (model.optString("mode") == "plaza-search") {
      body.addView(NativePlazaSearchView(activity, owner).apply {
        setModel(JSONObject().put("ownerId", model.optString("ownerId")).put("plazaId", model.optString("plazaId")).put("palette", model.optJSONObject("palette")).toString())
        onResult = { id -> close(false); dispatchAction(mapOf("action" to "result", "key" to id)) }
      }, LinearLayout.LayoutParams(-1, 0, 1f))
    } else {
    input = EditText(activity).apply { setSingleLine(); hint = "Search people and groups"; textSize = 16f
      styleSearchField(color("text", "#182334"), color("textSecondary", "#68788E"), color("backgroundSelected", "#E8EEF5"))
      addTextChangedListener(object : TextWatcher {
      override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
      override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { if (dialog === created || inlineBody === body) filter() }
      override fun afterTextChanged(s: Editable?) = Unit
    }) }
    body.addView(input, LinearLayout.LayoutParams(-1, dp(46)).apply { bottomMargin = dp(8) })
    status = TextView(activity).apply { gravity = Gravity.CENTER; textSize = 14f; setTextColor(color("textSecondary", "#68788E")) }
    body.addView(status, LinearLayout.LayoutParams(-1, dp(48)))
    results = RecyclerView(activity).apply { layoutManager = GridLayoutManager(activity, 3); adapter = this@NativeProfileSheetView.adapter; itemAnimator = null }
    body.addView(results, LinearLayout.LayoutParams(-1, 0, 1f))
    }
    if (hosted) {
      inlineBody = body
      addView(body, ViewGroup.LayoutParams(-1, -1))
      return
    }
    created.setContentView(body)
    created.setOnCancelListener { if (dialog === created) close(true) }
    created.setOnDismissListener { if (dialog === created) close(false) }
    created.window?.setBackgroundDrawableResource(android.R.color.transparent)
    created.window?.setGravity(Gravity.BOTTOM)
    created.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    created.show()
    created.window?.setLayout(-1, if (model.optBoolean("fullScreen")) -1 else (resources.displayMetrics.heightPixels * .618f).toInt())
  }
  private fun filter() {
    val needle = input?.text?.toString()?.trim().orEmpty()
    val old = filtered
    filtered = recipients.filter { (!model.optBoolean("tabs") || it.optString("kind") == recipientKind) && (needle.isEmpty() || it.optString("title").contains(needle, true)) }
    tabs.forEach { (kind, tab) ->
      tab.text = "${if (kind == "peer") "People" else "Groups"} · ${recipients.count { it.optString("kind") == kind }}"
      tab.isSelected = recipientKind == kind
      val ink = color(if (kind == recipientKind) "tint" else "textSecondary", "#68788E")
      tab.setTextColor(ink)
      tab.background = actionSurface(color(if (kind == recipientKind) "tintMuted" else "backgroundElement", "#DCEEFF"), ink, dp(14))
    }
    status?.text = if (filtered.isEmpty()) when {
      recipientLoading && model.optString("mode") == "group-invite" -> "Loading recipients…"
      recipientLoading -> "Loading recipients…"
      model.optString("mode") == "group-invite" && needle.isEmpty() -> "No eligible recipients"
      needle.isEmpty() -> "No recipients"
      else -> "No matches"
    } else ""
    status?.visibility = if (filtered.isEmpty()) VISIBLE else GONE
    val next = filtered
    androidx.recyclerview.widget.DiffUtil.calculateDiff(object : androidx.recyclerview.widget.DiffUtil.Callback() {
      override fun getOldListSize() = old.size
      override fun getNewListSize() = next.size
      override fun areItemsTheSame(a: Int, b: Int) = old[a].optString("key") == next[b].optString("key")
      override fun areContentsTheSame(a: Int, b: Int) = old[a].toString() == next[b].toString()
    }).dispatchUpdatesTo(adapter)
  }
  private fun close(notify: Boolean) {
    if (hosted && notify) { dispatchAction(mapOf("action" to "close")); return }
    sendGeneration++
    recipientGeneration++; recipientLoading = false
    removeCallbacks(recipientRefresh)
    if (discoverySubscribed) { NativeDiscoverySnapshot.unsubscribe(discoveryListener); discoverySubscribed = false }
    results?.adapter = null
    val previous = dialog
    dialog = null; input = null; results = null; title = null; status = null
    inlineBody?.let { removeView(it) }
    inlineBody = null
    previous?.dismiss()
    tabs.clear(); pendingKey = ""
    nativeRecipientKey = ""
    recipients = emptyList()
    filtered = emptyList()
    if (notify) dispatchAction(mapOf("action" to "close"))
  }
  override fun onAttachedToWindow() { super.onAttachedToWindow(); setModel(model.toString()) }
  override fun onDetachedFromWindow() { close(false); super.onDetachedFromWindow() }
  private inner class Rows : RecyclerView.Adapter<Row>() {
    override fun getItemCount() = filtered.size
    override fun onCreateViewHolder(parent: ViewGroup, type: Int) = Row(parent.context)
    override fun onBindViewHolder(holder: Row, position: Int) {
      val row = filtered[position]; val busy = row.optString("key") == pendingKey && pending
      val group = row.optString("kind") == "group"
      holder.title.text = if (busy) "Sending…" else row.optString("title")
      holder.title.setTextColor(color("text", "#182334"))
      holder.image.visibility = if (group) GONE else VISIBLE
      holder.group.visibility = if (group) VISIBLE else GONE
      holder.group.text = row.optString("title").trim().take(2).uppercase()
      holder.group.setTextColor(NativeUiStyle.onFill(color("tint", "#3390EC")))
      holder.group.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color("tint", "#3390EC")) }
      holder.image.setImageBitmap(AvatarBitmapCache.get(resources, row.optInt("avatarId", 1)))
      holder.itemView.alpha = if (busy) .6f else 1f
      holder.itemView.contentDescription = "${row.optString("title")}, ${if (group) "group" else "person"}"
      holder.itemView.setOnClickListener {
        if (!pending && model.optBoolean("enabled")) {
          if (model.optString("mode") == "group-invite") sendGroupInvite(row)
          else if (model.optBoolean("nativeTextSend") && model.optString("content").isNotBlank()) sendShareText(row)
          else if (model.optBoolean("nativeAttachmentSend")) sendShareAttachments(row)
          else { setSending(row.getString("key")); dispatchAction(mapOf("action" to "send", "key" to row.optString("key"))) }
        }
      }
    }
  }
  private fun sendGroupInvite(row: JSONObject) {
    val sourceGroupId = model.optString("sourceGroupId").trim()
    val targetType = row.optString("kind")
    val targetId = row.optString("id").trim()
    if (sourceGroupId.isBlank() || targetId.isBlank() || targetType !in setOf("peer", "group")) return
    val attempt = ++sendGeneration
    setSending(row.getString("key"))
    NativeGroupInviteSender.send(
      context.applicationContext,
      model.optString("ownerId"),
      sourceGroupId,
      targetType,
      targetId,
    ) { sent, error ->
      post {
        if (!isAttachedToWindow || attempt != sendGeneration || !presented) return@post
        setSending("")
        if (!sent || error != null) {
          val host = owner.currentActivity ?: return@post
          val colors = ThreadColors(
            background = color("background", "#EEF3F8"),
            composerField = color("backgroundElement", "#F5F8FB"),
            tint = color("tint", "#187A58"),
            text = color("text", "#182334"),
            textSecondary = color("textSecondary", "#68788E"),
            border = color("border", "#D5DFE9"),
          )
          val dialog = NativeDialogs.builder(host, colors)
            .setTitle("Invite failed")
            .setMessage(error?.message ?: "Could not queue the group invite.")
            .setPositiveButton("OK", null)
            .create()
          dialog.show(); NativeDialogs.style(dialog, colors)
          return@post
        }
        close(false)
        dispatchAction(mapOf("action" to "sent", "key" to row.optString("key"), "title" to row.optString("title")))
      }
    }
  }
  private fun sendShareText(row: JSONObject) {
    val expectedOwner = model.optString("ownerId").trim().takeIf { it.isNotBlank() } ?: return
    val recipientId = row.optString("id").trim()
    val text = model.optString("content")
    val kind = row.optString("kind")
    if (recipientId.isBlank() || text.isBlank() || kind !in setOf("peer", "group")) return
    val conversationId = if (kind == "group") "group:$recipientId" else {
      val ownerId = model.optString("ownerId").trim()
      if (ownerId.isBlank()) return
      val pair = listOf(ownerId, recipientId).sorted()
      "p2p:${pair[0]}:${pair[1]}"
    }
    val attempt = ++sendGeneration
    setSending(row.getString("key"))
    val complete: (String?, Throwable?) -> Unit = { messageId, error ->
      post {
        if (!isAttachedToWindow || attempt != sendGeneration || !presented) return@post
        setSending("")
        if (messageId.isNullOrBlank() || error != null) {
          val host = owner.currentActivity ?: return@post
          val colors = ThreadColors(
            background = color("background", "#EEF3F8"),
            composerField = color("backgroundElement", "#F5F8FB"),
            tint = color("tint", "#187A58"),
            text = color("text", "#182334"),
            textSecondary = color("textSecondary", "#68788E"),
            border = color("border", "#D5DFE9"),
          )
          val dialog = NativeDialogs.builder(host, colors)
            .setTitle("Could not share")
            .setMessage(error?.message ?: "The message could not be queued.")
            .setPositiveButton("OK", null)
            .create()
          dialog.show(); NativeDialogs.style(dialog, colors)
          return@post
        }
        close(false)
        dispatchAction(mapOf("action" to "sent", "key" to row.optString("key"), "title" to row.optString("title")))
      }
    }
    if (kind == "group") NativeChatMutations.sendGroupTextFromNativeSessionForOwner(context.applicationContext, expectedOwner, conversationId, text, null, complete)
    else NativeChatMutations.sendP2pTextFromNativeSessionForOwner(context.applicationContext, expectedOwner, conversationId, text, null, complete)
  }
  private fun sendShareAttachments(row: JSONObject) {
    val assets = model.optJSONArray("attachments") ?: return
    if (assets.length() !in 1..20) return
    val recipientId = row.optString("id").trim()
    val kind = row.optString("kind")
    if (recipientId.isBlank() || kind !in setOf("peer", "group")) return
    val conversationId = if (kind == "group") "group:$recipientId" else {
      val ownerId = model.optString("ownerId").trim()
      if (ownerId.isBlank()) return
      val pair = listOf(ownerId, recipientId).sorted()
      "p2p:${pair[0]}:${pair[1]}"
    }
    val attempt = ++sendGeneration
    setSending(row.getString("key"))
    val queued = AtomicBoolean(false)
    fun reportQueued() {
      if (!queued.compareAndSet(false, true)) return
      post {
        if (!isAttachedToWindow || attempt != sendGeneration || !presented) return@post
        setSending("")
        close(false)
        dispatchAction(mapOf(
          "action" to "queued",
          "key" to row.optString("key"),
          "title" to row.optString("title"),
          "count" to assets.length(),
        ))
      }
    }
    var started = false
    for (index in 0 until assets.length()) {
      val asset = assets.optJSONObject(index) ?: continue
      val sourceUri = asset.optString("uri").trim()
      val fileName = asset.optString("name").trim()
      val mime = asset.optString("mime", "application/octet-stream").trim()
      if (sourceUri.isBlank() || fileName.isBlank()) continue
      val request = JSONObject()
        .put("conversationId", conversationId)
        .put("expectedOwnerId", model.optString("ownerId").trim())
        .put("sourceUri", sourceUri)
        .put("fileName", fileName)
        .put("mime", mime)
        .put("fileSize", asset.optLong("size", 0L).coerceAtLeast(0L))
      val width = asset.optDouble("width", 0.0)
      val height = asset.optDouble("height", 0.0)
      if (width.isFinite() && height.isFinite() && width > 0 && height > 0) request.put("width", width).put("height", height)
      started = true
      NativeChatAttachmentSender.start(
        context.applicationContext,
        request.toString(),
        onDraftCreated = { reportQueued() },
        complete = { result, error ->
          if (result.isNullOrBlank() || error != null) post {
            if (!isAttachedToWindow || attempt != sendGeneration || !presented || queued.get()) return@post
            setSending("")
            val host = owner.currentActivity ?: return@post
            val colors = ThreadColors(
              background = color("background", "#EEF3F8"),
              composerField = color("backgroundElement", "#F5F8FB"),
              tint = color("tint", "#187A58"),
              text = color("text", "#182334"),
              textSecondary = color("textSecondary", "#68788E"),
              border = color("border", "#D5DFE9"),
            )
            val dialog = NativeDialogs.builder(host, colors)
              .setTitle("Could not forward attachment")
              .setMessage(error?.message ?: "The attachment could not be queued.")
              .setPositiveButton("OK", null)
              .create()
            dialog.show(); NativeDialogs.style(dialog, colors)
          }
        },
      )
    }
    if (!started) {
      setSending("")
      android.widget.Toast.makeText(context, "No available attachments", android.widget.Toast.LENGTH_SHORT).show()
    }
  }
  private inner class Row(context: Context) : RecyclerView.ViewHolder(LinearLayout(context)) {
    val image = ImageView(context).apply {
      scaleType = ImageView.ScaleType.CENTER_CROP
      clipToOutline = true
      outlineProvider = object : android.view.ViewOutlineProvider() {
        override fun getOutline(view: android.view.View, outline: android.graphics.Outline) { outline.setOval(0, 0, view.width, view.height) }
      }
    }
    val group = TextView(context).apply { gravity = Gravity.CENTER; textSize = 19f }
    val title = TextView(context).apply { gravity = Gravity.CENTER; textSize = 13f; maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
    init {
      (itemView as LinearLayout).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        layoutParams = RecyclerView.LayoutParams(-1, dp(100))
        setPadding(dp(4), dp(6), dp(4), dp(4))
        isFocusable = true
        background = actionSurface(Color.TRANSPARENT, color("tint", "#3390EC"), dp(12))
        val avatar = android.widget.FrameLayout(context).apply {
          addView(image, android.widget.FrameLayout.LayoutParams(-1, -1))
          addView(group, android.widget.FrameLayout.LayoutParams(-1, -1))
        }
        addView(avatar, LinearLayout.LayoutParams(dp(48), dp(48)))
        addView(title, LinearLayout.LayoutParams(-1, dp(36)).apply { topMargin = dp(4) })
      }
    }
  }
  private fun color(key: String, fallback: String) = runCatching { Color.parseColor(model.optJSONObject("palette")?.optString(key, fallback) ?: fallback) }.getOrDefault(Color.parseColor(fallback))
  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
