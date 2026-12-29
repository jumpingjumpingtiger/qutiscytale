package expo.modules.chatthread

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import expo.modules.lantransport.NativeDiscoverySnapshot
import expo.modules.lantransport.LanFileIntents
import org.json.JSONArray
import org.json.JSONObject
import java.util.Date

class NativeFileListView(context: Context, appContext: AppContext) : ExpoView(context, appContext) {
  override val shouldUseAndroidLayout = true
  private val onAction by EventDispatcher()
  internal var onActionSink: ((Map<String, Any>) -> Unit)? = null
  private fun dispatchOnAction(event: Map<String, Any>) {
    onActionSink?.invoke(event) ?: onAction(event)
  }
  private var rows = emptyList<JSONObject>()
  private var textColor = Color.BLACK
  private var secondary = Color.GRAY
  private var tint = Color.BLUE
  private var tintMuted = Color.LTGRAY
  private var tileColor = Color.WHITE
  private var dialogPalette = JSONObject()
  private var expanded: String? = null
  private var busyId = ""
  private var actionBusyId = ""
  private var localActionBusyId = ""
  private var autoPullId = ""
  private var autoPullTriggeredId = ""
  private var lastExpandSequence = 0
  private var progressById = JSONObject()
  private var requestGeneration = 0
  private val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
  private val header = LinearLayout(context)
  private val empty = TextView(context).apply { text = "No files yet\nShare a file and show its QR, or scan someone else's QR. Downloads need the same Wi-Fi and the sender online."; gravity = Gravity.CENTER; setPadding(dp(20), dp(24), dp(20), dp(24)) }
  private val rowAdapter = Rows()
  private val discoveryListener: () -> Unit = { post { refreshAvailability() }; Unit }
  private fun refreshAvailability() {
    if (!isAttachedToWindow) return
    for (index in 0 until list.childCount) {
      val holder = list.getChildViewHolder(list.getChildAt(index)) as? Holder ?: continue
      val position = holder.bindingAdapterPosition
      val row = rows.getOrNull(position) ?: continue
      if (holder.downloadVisible != canPull(row)) rowAdapter.notifyItemChanged(position)
    }
    tryAutoPull()
  }
  private val list = RecyclerView(context).apply { layoutManager = LinearLayoutManager(context); adapter = rowAdapter; itemAnimator = null; clipToPadding = false; setPadding(0, 0, 0, dp(24)) }
  init {
    addView(root, ViewGroup.LayoutParams(-1, -1)); root.addView(header, LinearLayout.LayoutParams(-1, dp(56)))
    root.addView(empty, LinearLayout.LayoutParams(-1, -2)); root.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
    ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(0, ItemTouchHelper.LEFT) {
      override fun onMove(view: RecyclerView, from: RecyclerView.ViewHolder, to: RecyclerView.ViewHolder) = false
      override fun onSwiped(holder: RecyclerView.ViewHolder, direction: Int) {
        val position = holder.bindingAdapterPosition
        if (position in rows.indices) { val row = rows[position]; rowAdapter.notifyItemChanged(position); confirmDelete(row) }
      }
    }).attachToRecyclerView(list)
  }
  fun setModel(raw: String?) {
    val model = JSONObject(raw ?: "{}"); val palette = model.optJSONObject("palette") ?: JSONObject()
    dialogPalette = palette
    fun color(key: String, fallback: String) = runCatching { Color.parseColor(palette.optString(key, fallback)) }.getOrDefault(Color.parseColor(fallback))
    val nextText = color("text", "#182334"); val nextSecondary = color("textSecondary", "#68788E"); val nextTint = color("tint", "#187A58")
    val nextTintMuted = color("tintMuted", "#DCEEFF"); val nextTile = color("backgroundElement", "#F0F4F8")
    val paletteChanged = nextText != textColor || nextSecondary != secondary || nextTint != tint || nextTintMuted != tintMuted || nextTile != tileColor
    textColor = nextText; secondary = nextSecondary; tint = nextTint; tintMuted = nextTintMuted; tileColor = nextTile
    val base = color("background", "#DDE7F1")
    root.setBackgroundColor(base); empty.setTextColor(NativeUiStyle.textOn(secondary, base))
    empty.textSize = NativeUiStyle.SUPPORT
    empty.accessibilityLiveRegion = android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE
    if (paletteChanged || header.childCount == 0) {
      header.removeAllViews()
      header.addView(button("Share a file", true, "share") { emit("pick", "") }, LinearLayout.LayoutParams(0, -1, 1f).apply { marginEnd = dp(4) })
      header.addView(button("Scan QR", true, "scan") { emit("scan", "") }, LinearLayout.LayoutParams(0, -1, 1f).apply { marginStart = dp(4) })
    }
    val previousBusy = busyId
    val previousAction = actionBusyId
    val previousProgress = progressById
    val previousExpanded = expanded
    val nextAutoPullId = model.optString("autoPull").trim()
    if (nextAutoPullId != autoPullId) autoPullTriggeredId = ""
    autoPullId = nextAutoPullId
    busyId = model.optString("busyId")
    actionBusyId = model.optString("actionBusyId")
    progressById = model.optJSONObject("progressById") ?: JSONObject()
    val nextExpandSequence = model.optInt("expandSequence")
    if (nextExpandSequence > lastExpandSequence) {
      lastExpandSequence = nextExpandSequence
      expanded = model.optString("expandFileId").takeIf(String::isNotBlank)
    }
    rows.forEachIndexed { position, row ->
      val id = row.getString("id")
      if (paletteChanged || (previousExpanded == id) != (expanded == id) ||
          (previousBusy == id) != (busyId == id) || (previousAction == id) != (actionBusyId == id)) {
        rowAdapter.notifyItemChanged(position)
      } else if (previousProgress.optDouble(id, -1.0) != progressById.optDouble(id, -1.0)) {
        rowAdapter.notifyItemChanged(position, "progress")
      }
    }
    if (isAttachedToWindow) tryAutoPull()
  }

  private fun reloadNativeFiles() {
    if (!isAttachedToWindow) return
    val generation = ++requestGeneration
    NativeChatSessionStore.execute {
      val next = runCatching {
        val ownerId = NativeAppRepository.activeIdentityId(context).orEmpty().trim()
        val source = JSONArray(NativeChatSessionStore.fileAnnouncements(context))
        (0 until source.length()).mapNotNull { index ->
          source.optJSONObject(index)?.let { raw -> toDisplayRow(raw, ownerId) }
        }
      }.getOrElse { emptyList() }
      post {
        if (generation != requestGeneration || !isAttachedToWindow) return@post
        applyRows(next)
        tryAutoPull()
      }
    }
  }

  private fun toDisplayRow(raw: JSONObject, ownerId: String): JSONObject {
    val fileId = raw.optString("file_id").trim()
    val name = raw.optString("file_name").ifBlank { "File" }
    val senderId = raw.optString("sender_identity_id").trim()
    val status = raw.optString("status").ifBlank { "available" }
    val mine = ownerId.isNotBlank() && senderId == ownerId
    val localUri = raw.optString("local_uri").takeIf { it.isNotBlank() && it != "null" }
    val local = localUri != null && (status == "completed" || mine)
    val bytes = raw.optLong("file_size").coerceAtLeast(0L)
    val size = String.format(java.util.Locale.US, "%.1f KB", bytes / 1024.0)
    val subtitle = when {
      mine -> "Shared by you · $status · $size"
      status == "completed" && localUri != null -> "Downloaded · $size"
      status == "downloading" -> "Downloading · $size"
      status == "failed" -> "Failed · $size"
      status == "expired" -> "Expired · $size"
      else -> "Available · $status · $size"
    }
    val announcement = JSONObject()
      .put("fileId", fileId).put("fileName", name).put("fileSize", bytes)
      .put("fileHash", raw.optString("file_hash")).put("expiredAt", raw.optLong("expired_at"))
      .put("senderIdentityId", senderId).put("fileTicket", raw.optString("file_ticket"))
      .put("localUri", localUri ?: JSONObject.NULL)
      .put("conversationId", raw.optString("conversation_id").takeIf { it.isNotBlank() && it != "null" } ?: JSONObject.NULL)
      .put("groupId", raw.optString("group_id").takeIf { it.isNotBlank() && it != "null" } ?: JSONObject.NULL)
      .put("status", status).put("createdAt", raw.optLong("created_at"))
      .put("pullHost", raw.optString("pull_host").takeIf { it.isNotBlank() && it != "null" } ?: JSONObject.NULL)
      .put("pullPort", if (raw.isNull("pull_port")) JSONObject.NULL else raw.optInt("pull_port"))
      .put("pullQuicPort", if (raw.isNull("pull_quic_port")) JSONObject.NULL else raw.optInt("pull_quic_port"))
      .put("pullQuicCertFp", raw.optString("pull_quic_cert_fp").takeIf { it.isNotBlank() && it != "null" } ?: JSONObject.NULL)
    val pinned = !raw.optString("pull_host").isNullOrBlank() && raw.optInt("pull_quic_port") > 0 && raw.optString("pull_quic_cert_fp").isNotBlank()
    return JSONObject()
      .put("id", fileId).put("name", name).put("subtitle", subtitle)
      .put("expiry", "expires ${java.text.DateFormat.getDateTimeInstance().format(Date(raw.optLong("expired_at")))}")
      .put("senderIdentityId", senderId).put("status", status).put("mine", mine).put("local", local)
      .put("pullPinned", pinned).put("busy", status == "downloading")
      .put("announcementJson", announcement.toString())
  }

  private fun applyRows(next: List<JSONObject>) {
    val old = rows
    val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
      override fun getOldListSize() = old.size
      override fun getNewListSize() = next.size
      override fun areItemsTheSame(a: Int, b: Int) = old[a].getString("id") == next[b].getString("id")
      override fun areContentsTheSame(a: Int, b: Int) = old[a].toString() == next[b].toString()
    })
    rows = next; diff.dispatchUpdatesTo(rowAdapter); empty.visibility = if (rows.isEmpty()) VISIBLE else GONE
  }

  private fun canPull(row: JSONObject): Boolean {
    val senderId = row.optString("senderIdentityId").trim()
    val isLive = senderId.isNotBlank() && NativeDiscoverySnapshot.isPeerRecentlyLive(senderId, System.currentTimeMillis(), 5_000L, 8_000L)
    return NativeFileDownloadAvailability.shouldShowDownload(
      mine = row.optBoolean("mine"), status = row.optString("status"),
      endpointPinned = row.optBoolean("pullPinned"), senderOnline = isLive,
    )
  }

  private fun tryAutoPull() {
    val id = autoPullId
    if (id.isBlank() || id == autoPullTriggeredId) return
    val row = rows.firstOrNull { it.optString("id") == id } ?: return
    if (!canPull(row)) return
    autoPullTriggeredId = id
    emit("download", row)
  }
  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    NativeDiscoverySnapshot.subscribe(discoveryListener)
    NativeChatChanges.subscribe(this, context) { reloadNativeFiles() }
    reloadNativeFiles()
  }
  override fun onDetachedFromWindow() {
    requestGeneration++
    NativeDiscoverySnapshot.unsubscribe(discoveryListener)
    NativeChatChanges.unsubscribe(this)
    super.onDetachedFromWindow()
  }
  private inner class Rows : RecyclerView.Adapter<Holder>() {
    override fun getItemCount() = rows.size
    override fun onCreateViewHolder(parent: ViewGroup, type: Int) = Holder()
    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(rows[position])
    override fun onBindViewHolder(holder: Holder, position: Int, payloads: MutableList<Any>) {
      if (payloads.isNotEmpty() && payloads.all { it == "progress" }) holder.progress(rows[position].getString("id"))
      else holder.bind(rows[position])
    }
  }
  private inner class Holder : RecyclerView.ViewHolder(LinearLayout(context)) {
    private val body = itemView as LinearLayout
    var downloadVisible = false
    private val bar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000 }
    private val percent = TextView(context).apply { textSize = 12f }
    fun progress(id: String) {
      val progress = progressById.optDouble(id, -1.0)
      val show = progress.isFinite() && progress >= 0
      bar.visibility = if (show) VISIBLE else GONE
      percent.visibility = bar.visibility
      if (show) {
        bar.progress = (progress.coerceAtMost(1.0) * 1000).toInt()
        val label = "${bar.progress / 10}%"
        if (percent.text != label) percent.text = label
      }
    }
    init { body.orientation = LinearLayout.VERTICAL; body.setPadding(dp(16), dp(12), dp(16), dp(12)); body.layoutParams = RecyclerView.LayoutParams(-1, -2) }
    fun bind(row: JSONObject) {
      body.removeAllViews(); val id = row.getString("id")
      fun text(value: String, size: Float, color: Int) = TextView(context).apply { text = value; textSize = size; setTextColor(color) }
      body.addView(text(row.optString("name"), 16f, textColor)); body.addView(text(row.optString("subtitle"), 13f, secondary)); body.addView(text(row.optString("expiry"), 12f, secondary))
      body.setOnClickListener { if (row.optBoolean("local")) { val previous = expanded; expanded = if (expanded == id) null else id; val positions = rows.indices.filter { rows[it].getString("id") == previous || rows[it].getString("id") == id }; positions.forEach { rowAdapter.notifyItemChanged(it) } } }
      body.setOnLongClickListener { confirmDelete(row); true }
      val busy = row.optBoolean("busy") || busyId == id
      downloadVisible = canPull(row)
      if (downloadVisible) body.addView(button(if (busy) "Downloading…" else "Download", !busy, "files") { emit("download", row) })
      if (!row.optBoolean("local")) body.addView(button("QR", true, "qr") { emit("qr", row) })
      if (expanded == id && row.optBoolean("local")) {
        val actions = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        listOf("open" to "Open", "share" to "Share", "save" to "Save", "qr" to "QR").chunked(2).forEach { pair ->
          val line = LinearLayout(context)
          pair.forEach { (action, label) ->
          val localAction = action in setOf("open", "share", "save")
          line.addView(button(label, actionBusyId != id && localActionBusyId != id, when (action) { "open" -> "message"; "share" -> "share"; "save" -> "files"; else -> "qr" }) {
            if (localAction) performLocalFileAction(action, row) else emit(action, row)
          }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) })
          }
          actions.addView(line)
        }
        body.addView(actions)
      }
      percent.setTextColor(secondary)
      body.addView(bar); body.addView(percent)
      progress(id)
    }
  }
  private fun button(label: String, enabled: Boolean, icon: String, action: () -> Unit) = TextView(context).apply {
    val ink = NativeUiStyle.textOn(tint, tintMuted)
    text = label; textSize = NativeUiStyle.SUPPORT; gravity = Gravity.CENTER; minHeight = dp(48); setTextColor(ink); setPadding(dp(8), dp(4), dp(8), dp(4))
    compoundDrawablePadding = dp(6); setCompoundDrawables(ProfileActionIconDrawable(icon, ink, dp(20)), null, null, null)
    background = actionSurface(tintMuted, ink, dp(11))
    isEnabled = enabled; alpha = if (enabled) 1f else .5f; isFocusable = true; setOnClickListener { if (isEnabled) action() }
  }
  private fun performLocalFileAction(action: String, row: JSONObject) {
    val id = row.optString("id")
    val announcement = runCatching { JSONObject(row.optString("announcementJson")) }.getOrNull()
    val uri = announcement?.optString("localUri")?.takeIf { !it.isNullOrBlank() && it != "null" }
    val name = announcement?.optString("fileName")?.ifBlank { "file" } ?: "file"
    if (uri == null) {
      Toast.makeText(context, "File is no longer available", Toast.LENGTH_SHORT).show()
      return
    }
    val mime = runCatching { context.contentResolver.getType(Uri.parse(uri)) }.getOrNull()
      ?: android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
      ?: "application/octet-stream"
    if (action == "open") {
      try {
        LanFileIntents.open(context, uri, mime, name)
      } catch (_: Throwable) {
        performLocalFileAction("share", row)
      }
      return
    }
    localActionBusyId = id
    val actionPosition = rows.indexOfFirst { it.optString("id") == id }
    if (actionPosition >= 0) rowAdapter.notifyItemChanged(actionPosition)
    val finish = { error: Throwable? ->
      post {
        localActionBusyId = ""
        val position = rows.indexOfFirst { it.optString("id") == id }
        if (position >= 0) rowAdapter.notifyItemChanged(position)
        if (error != null) Toast.makeText(context, error.message ?: "File action failed", Toast.LENGTH_LONG).show()
      }
    }
    when (action) {
      "share" -> LanFileIntents.share(context, uri, mime, name, onOpened = { finish(null) }, onError = { finish(it) })
      "save" -> LanFileIntents.save(context, uri, mime, name, onSaved = {
        post { Toast.makeText(context, "Saved to Downloads or Gallery", Toast.LENGTH_SHORT).show() }
        finish(null)
      }, onError = { finish(it) })
    }
  }
  private fun confirmDelete(row: JSONObject) {
    val id = row.optString("id").trim()
    val name = row.optString("name").ifBlank { "file" }
    if (id.isBlank() || localActionBusyId == id) return
    val colors = NativeDialogs.colors(dialogPalette)
    val dialog = NativeDialogs.builder(context, colors)
      .setTitle("Delete file record")
      .setMessage("Remove ‘$name’ from this list?")
      .setNegativeButton("Cancel", null)
      .setPositiveButton("Delete") { _, _ ->
        localActionBusyId = id
        NativeChatMutations.deleteFileAnnouncementNative(context, id) { error ->
          post {
            localActionBusyId = ""
            if (error != null) Toast.makeText(context, error.message ?: "Delete failed", Toast.LENGTH_LONG).show()
            else Toast.makeText(context, "File removed", Toast.LENGTH_SHORT).show()
            reloadNativeFiles()
          }
        }
      }
      .create()
    dialog.show()
    NativeDialogs.style(dialog, colors, destructive = true)
  }
  private fun emit(action: String, id: String) { dispatchOnAction(mapOf("action" to action, "id" to id)) }
  private fun emit(action: String, row: JSONObject) { dispatchOnAction(mapOf("action" to action, "id" to row.optString("id"), "announcementJson" to row.optString("announcementJson"))) }
  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
