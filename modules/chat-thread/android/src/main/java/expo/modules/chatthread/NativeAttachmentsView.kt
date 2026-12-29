package expo.modules.chatthread

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import org.json.JSONObject

class NativeAttachmentsView(context: Context, private val owner: AppContext) : ExpoView(context, owner) {
  override val shouldUseAndroidLayout = true
  private val onAction by EventDispatcher()
  internal var onActionSink: ((Map<String, Any>) -> Unit)? = null
  private fun dispatchOnAction(event: Map<String, Any>) {
    onActionSink?.invoke(event) ?: onAction(event)
  }
  private var photoWindow: NativeAttachmentPhoto? = null
  private var actionDialog: android.app.AlertDialog? = null
  private var rows = emptyList<JSONObject>()
  private val selected = linkedSetOf<String>()
  private var grid = false
  private var textColor = Color.BLACK
  private var secondary = Color.GRAY
  private var tint = Color.BLUE
  private var tileColor = Color.LTGRAY
  private var baseColor = Color.WHITE
  private var nativeOwnerId = ""
  private var nativePlazaId = ""
  private var nativeCategory = ""
  private var requestedScope = ""
  private var plazaItems: List<JSONObject>? = null
  private var toolbarColors: Triple<Int, Int, Int>? = null
  private var showCategories = false
  private var requestGeneration = 0
  private val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
  private val toolbar = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
  private val categoryTabs = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
  private val empty = TextView(context).apply { gravity = Gravity.CENTER; setPadding(dp(12), dp(20), dp(12), dp(20)) }
  private val rowAdapter = Rows()
  private val list = RecyclerView(context).apply { layoutManager = LinearLayoutManager(context); adapter = rowAdapter; itemAnimator = null; clipToPadding = false }
  init { addView(root, ViewGroup.LayoutParams(-1, -1)); root.addView(toolbar, LinearLayout.LayoutParams(-1, dp(48))); root.addView(categoryTabs, LinearLayout.LayoutParams(-1, dp(48))); root.addView(empty); root.addView(list, LinearLayout.LayoutParams(-1, 0, 1f)); updateToolbar() }
  fun setModel(raw: String?) {
    val model = JSONObject(raw ?: "{}"); val palette = model.optJSONObject("palette") ?: JSONObject()
    fun color(key: String, fallback: String) = runCatching { Color.parseColor(palette.optString(key, fallback)) }.getOrDefault(Color.parseColor(fallback))
    val nextText = color("text", "#182334"); val nextSecondary = color("textSecondary", "#68788E"); val nextTint = color("tint", "#187A58"); val nextTile = color("backgroundElement", "#F0F4F8")
    baseColor = color("background", "#DDE7F1")
    val colorsChanged = textColor != nextText || secondary != nextSecondary || tint != nextTint || tileColor != nextTile
    textColor = nextText; secondary = nextSecondary; tint = nextTint; tileColor = nextTile
    showCategories = model.optBoolean("showCategories")
    val ownerId = model.optString("ownerId").trim(); val plazaId = model.optString("plazaId").trim()
    val requestedCategory = model.optString("category").trim()
    val category = if (showCategories && ownerId == nativeOwnerId && plazaId == nativePlazaId && nativeCategory.isNotBlank()) nativeCategory else requestedCategory
    val nextGrid = if (showCategories && category in setOf("photos", "media", "files")) category != "files" else model.optString("layout") == "grid"
    val layoutChanged = grid != nextGrid
    if (layoutChanged) { grid = nextGrid; list.layoutManager = if (grid) GridLayoutManager(context, 3) else LinearLayoutManager(context) }
    empty.text = model.optString("empty"); empty.setTextColor(secondary)
    categoryTabs.visibility = if (showCategories) VISIBLE else GONE
    if (ownerId.isNotBlank() && plazaId.isNotBlank() && category in setOf("photos", "media", "files")) {
      val scope = "$ownerId:$plazaId:$category"
      if (nativeOwnerId != ownerId || nativePlazaId != plazaId) plazaItems = null
      val changed = scope != requestedScope
      requestedScope = scope
      nativeOwnerId = ownerId; nativePlazaId = plazaId; nativeCategory = category
      if (showCategories) {
        empty.text = when (category) {
          "photos" -> "No plaza photos on this device."
          "media" -> "No plaza media on this device."
          else -> "No plaza files on this device."
        }
        renderCategoryTabs()
      }
      if (changed) {
        selected.clear(); photoWindow?.close(immediately = true); photoWindow = null; actionDialog?.dismiss(); actionDialog = null
        showCachedCategory(category, layoutChanged); reloadNativePlazaAttachments()
      }
      else if (colorsChanged || layoutChanged) applyRows(rows, colorsChanged, layoutChanged)
      return
    }
    requestedScope = ""
    plazaItems = null
    if (showCategories) renderCategoryTabs()
    requestGeneration++
    nativeOwnerId = ""; nativePlazaId = ""; nativeCategory = ""
    val values = model.optJSONArray("items") ?: org.json.JSONArray(); val next = (0 until values.length()).map { values.getJSONObject(it) }
    applyRows(next, colorsChanged, layoutChanged)
  }

  private fun applyRows(next: List<JSONObject>, colorsChanged: Boolean, layoutChanged: Boolean) {
    val old = rows
    val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
      override fun getOldListSize() = old.size
      override fun getNewListSize() = next.size
      override fun areItemsTheSame(a: Int, b: Int) = old[a].optString("messageId") == next[b].optString("messageId")
      override fun areContentsTheSame(a: Int, b: Int) = !colorsChanged && !layoutChanged && old[a].toString() == next[b].toString()
    })
    rows = next; selected.retainAll(next.map { it.optString("messageId") }.toSet()); diff.dispatchUpdatesTo(rowAdapter)
    empty.visibility = if (rows.isEmpty()) VISIBLE else GONE; list.visibility = if (rows.isEmpty()) GONE else VISIBLE; updateToolbar()
  }

  private fun showCachedCategory(category: String, layoutChanged: Boolean) {
    val snapshot = plazaItems
    applyRows(snapshot.orEmpty().filter { NativePlazaAttachmentCategory.includes(category, it.optString("mime")) }, true, layoutChanged)
    if (snapshot == null) empty.visibility = GONE
    list.scrollToPosition(0)
  }

  private fun reloadNativePlazaAttachments(colorsChanged: Boolean = false, layoutChanged: Boolean = false) {
    val expectedOwner = nativeOwnerId; val plazaId = nativePlazaId; val category = nativeCategory
    if (expectedOwner.isBlank() || plazaId.isBlank()) return
    val generation = ++requestGeneration
    NativeChatSessionStore.execute {
      val result = runCatching {
        val source = org.json.JSONArray(NativePlazaRepository.attachments(context, expectedOwner, plazaId))
        (0 until source.length()).mapNotNull { source.optJSONObject(it)?.let { row -> JSONObject(row.toString()) } }
      }.getOrNull()
      post {
        if (generation == requestGeneration && expectedOwner == nativeOwnerId && plazaId == nativePlazaId && category == nativeCategory) {
          if (result == null) {
            if (plazaItems == null) { empty.text = "Could not load attachments"; empty.visibility = VISIBLE }
            return@post
          }
          plazaItems = result
          applyRows(result.filter { NativePlazaAttachmentCategory.includes(category, it.optString("mime")) }, colorsChanged, layoutChanged)
        }
      }
    }
  }

  private fun renderCategoryTabs() {
    listOf("photos" to "Photos", "media" to "Media", "files" to "Files").forEachIndexed { index, (key, title) ->
      val active = key == nativeCategory
      val tile = categoryTabs.getChildAt(index) as? TextView ?: TextView(context).also {
        categoryTabs.addView(it, LinearLayout.LayoutParams(0, -1, 1f).apply { setMargins(dp(2), 0, dp(2), 0) })
      }
      tile.apply {
        isSelected = active
        val fill = if (active) androidx.core.graphics.ColorUtils.blendARGB(baseColor, tint, .23f)
          else NativeUiStyle.raisedSurface(baseColor, .38f)
        val ink = NativeUiStyle.textOn(if (active) tint else secondary, fill)
        text = title; gravity = Gravity.CENTER; textSize = NativeUiStyle.SUPPORT; isFocusable = true; isClickable = true
        setTextColor(ink)
        setTypeface(null, if (active) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        val glyph = ProfileActionIconDrawable(when (key) { "photos" -> "photo"; "media" -> "media"; else -> "files" }, ink, dp(18))
        text = centeredIconCaption(glyph, title, dp(4))
        setCompoundDrawables(null, null, null, null)
        background = actionSurface(fill, ink, dp(12))
        setOnClickListener { selectNativeCategory(key) }
      }
    }
  }

  private fun selectNativeCategory(category: String) {
    if (category !in setOf("photos", "media", "files") || category == nativeCategory) return
    nativeCategory = category
    val nextGrid = category != "files"
    val layoutChanged = nextGrid != grid
    grid = nextGrid
    if (layoutChanged) list.layoutManager = if (grid) GridLayoutManager(context, 3) else LinearLayoutManager(context)
    selected.clear(); photoWindow?.close(immediately = true); photoWindow = null; actionDialog?.dismiss(); actionDialog = null
    requestedScope = "${nativeOwnerId}:${nativePlazaId}:$category"
    empty.text = when (category) {
      "photos" -> "No plaza photos on this device."
      "media" -> "No plaza media on this device."
      else -> "No plaza files on this device."
    }
    renderCategoryTabs()
    showCachedCategory(category, layoutChanged)
    reloadNativePlazaAttachments()
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    if (nativeOwnerId.isNotBlank() && nativePlazaId.isNotBlank()) {
      NativeChatChanges.subscribe(this, context) { reloadNativePlazaAttachments() }
      reloadNativePlazaAttachments()
    }
  }
  private fun updateToolbar() {
    toolbar.visibility = if (selected.isEmpty()) GONE else VISIBLE
    if (selected.isEmpty()) return
    val colors = Triple(textColor, tint, tileColor)
    if (toolbarColors == colors) {
      (toolbar.getChildAt(1) as TextView).text = "${selected.size} selected"
      return
    }
    toolbarColors = colors
    toolbar.removeAllViews()
    fun action(label: String, icon: String, callback: () -> Unit) = LinearLayout(context).apply {
      orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; minimumHeight = dp(44); isClickable = true; isFocusable = true
      setPadding(dp(8), 0, dp(8), 0)
      addView(ImageView(context).apply { setImageDrawable(ProfileActionIconDrawable(icon, tint, dp(18))) }, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(6) })
      addView(TextView(context).apply { text = label; gravity = Gravity.CENTER_VERTICAL; setTextColor(tint); textSize = 13f })
      background = GradientDrawable().apply { setColor(tileColor); cornerRadius = dp(10).toFloat() }
      setOnClickListener { callback() }
    }
    toolbar.addView(action("Cancel", "close") { selected.clear(); updateToolbar(); rowAdapter.notifyItemRangeChanged(0, rows.size, "selection") }, LinearLayout.LayoutParams(0, -1, 1f).apply { setMargins(dp(3), 0, dp(3), 0) })
    toolbar.addView(TextView(context).apply { text = "${selected.size} selected"; setTextColor(textColor); gravity = Gravity.CENTER }, LinearLayout.LayoutParams(0, -1, 1f))
    toolbar.addView(action("Forward", "forward") { dispatchOnAction(mapOf("action" to "forward", "ids" to selected.toList(), "items" to selectedRows())); selected.clear(); updateToolbar(); rowAdapter.notifyItemRangeChanged(0, rows.size, "selection") }, LinearLayout.LayoutParams(0, -1, 1f).apply { setMargins(dp(3), 0, dp(3), 0) })
  }
  private fun selectedRows(): List<Map<String, Any>> = rows.filter { selected.contains(it.optString("messageId")) }.map(::shareRow)
  private fun shareRow(row: JSONObject): Map<String, Any> = mapOf(
    "uri" to row.optString("uri").takeIf { it.isNotBlank() && it != "null" }.orEmpty(),
    "name" to row.optString("name"), "mime" to row.optString("mime"), "size" to row.optLong("size").coerceAtLeast(0L),
    "width" to row.optInt("width").coerceAtLeast(0), "height" to row.optInt("height").coerceAtLeast(0),
  )
  private fun actionRow(action: String, row: JSONObject): Map<String, Any> = shareRow(row) + mapOf("action" to action, "id" to row.optString("messageId"))
  private fun showActions(row: JSONObject) {
    if (actionDialog != null) return
    val host = owner.currentActivity ?: return
    if (host.isFinishing || host.isDestroyed) return
    val colors = ThreadColors(background = tileColor, composerField = tileColor, text = textColor, textSecondary = secondary, tint = tint)
    val dialog = NativeDialogs.builder(host, colors).setTitle(row.optString("name"))
      .setItems(arrayOf("Open", "Forward", "Share…")) { current, index ->
        current.dismiss()
        dispatchOnAction(actionRow(listOf("open", "forward-one", "share")[index], row))
      }.create()
    actionDialog = dialog; dialog.setOnDismissListener { actionDialog = null }; dialog.show(); NativeDialogs.style(dialog, colors)
  }
  override fun onDetachedFromWindow() { requestGeneration++; NativeChatChanges.unsubscribe(this); photoWindow?.close(immediately = true); photoWindow = null; actionDialog?.dismiss(); actionDialog = null; super.onDetachedFromWindow() }
  private fun toggle(row: JSONObject) {
    val id = row.getString("messageId")
    if (row.optString("uri").isBlank() || row.optString("uri") == "null") { dispatchOnAction(actionRow("unavailable", row)); return }
    val wasEmpty = selected.isEmpty()
    if (!selected.add(id)) selected.remove(id)
    updateToolbar()
    if (wasEmpty || selected.isEmpty()) rowAdapter.notifyItemRangeChanged(0, rows.size, "selection")
    else rows.indexOfFirst { it.optString("messageId") == id }.takeIf { it >= 0 }?.let { rowAdapter.notifyItemChanged(it, "selection") }
  }
  private inner class Rows : RecyclerView.Adapter<Holder>() {
    override fun getItemCount() = rows.size
    override fun onCreateViewHolder(parent: ViewGroup, type: Int) = Holder()
    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(rows[position])
    override fun onBindViewHolder(holder: Holder, position: Int, payloads: MutableList<Any>) {
      if (payloads.isNotEmpty() && payloads.all { it == "selection" }) holder.updateSelection(rows[position])
      else holder.bind(rows[position])
    }
    override fun onViewRecycled(holder: Holder) { holder.clear() }
  }
  private inner class Holder : RecyclerView.ViewHolder(FrameLayout(context)) {
    private val tile = itemView as FrameLayout
    private val image = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
    private val caption = TextView(context).apply { gravity = Gravity.CENTER; textSize = 12f; setPadding(dp(8), dp(8), dp(8), dp(8)) }
    private val badge = TextView(context).apply { gravity = Gravity.CENTER; textSize = 14f }
    private var generation = 0
    private var source = ""
    init { tile.addView(image, FrameLayout.LayoutParams(-1, -1)); tile.addView(caption, FrameLayout.LayoutParams(-1, -1)); tile.addView(badge, FrameLayout.LayoutParams(dp(28), dp(28), Gravity.TOP or Gravity.END)) }
    fun updateSelection(row: JSONObject) {
      val picked = selected.contains(row.optString("messageId"))
      tile.isSelected = picked
      tile.background = actionSurface(if (picked) androidx.core.graphics.ColorUtils.blendARGB(tileColor, tint, .2f) else tileColor, tint, dp(10))
      badge.text = if (picked) "✓" else if (selected.isNotEmpty()) "○" else if (row.optString("mime").startsWith("video/")) "▶" else ""
      badge.setTextColor(tint)
      tile.contentDescription = "${if (selected.isNotEmpty()) if (picked) "Deselect" else "Select" else "Open"} ${row.optString("name")}"
    }
    fun bind(row: JSONObject) {
      val token = ++generation; val id = row.getString("messageId"); val mime = row.optString("mime"); val video = mime.startsWith("video/")
      val width = ((list.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels) / 3).coerceAtLeast(dp(50))
      val ratio = if (row.optDouble("width", 0.0) > 0 && row.optDouble("height", 0.0) > 0) (row.optDouble("width") / row.optDouble("height")).coerceIn(.62, 1.65) else 1.0
      tile.layoutParams = RecyclerView.LayoutParams(-1, if (grid) (width / ratio).toInt() else dp(78)).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) }
      updateSelection(row)
      caption.text = if (grid) if (video) "▶" else "Photo" else row.optString("name"); caption.setTextColor(secondary)
      val uri = row.optString("uri").takeIf { it.isNotBlank() && it != "null" }
      val preview = if (!grid) row.optString("posterUri").takeIf { it.isNotBlank() && it != "null" } else uri
      val key = "$grid:$preview:$video"
      if (grid && source == key && image.drawable != null) caption.text = ""
      if (source != key) { source = key; image.setImageDrawable(null) }
      val supported = grid && (mime.startsWith("image/") || video) || !grid && preview != null
      caption.setPadding(if (grid) dp(8) else dp(60), dp(8), dp(8), dp(8))
      if (!grid) { image.layoutParams = FrameLayout.LayoutParams(dp(48), -1, Gravity.START); if (preview == null) image.setImageResource(android.R.drawable.ic_menu_save) }
      if (preview != null && supported && image.drawable == null) {
        if (!grid) image.layoutParams = FrameLayout.LayoutParams(dp(48), -1, Gravity.START)
        else image.layoutParams = FrameLayout.LayoutParams(-1, -1)
        if (!grid) caption.setPadding(dp(60), dp(8), dp(8), dp(8)) else caption.setPadding(dp(8), dp(8), dp(8), dp(8))
        MediaBitmapLoader.request(context, preview, video && grid) { bitmap, _ -> if (token == generation && bitmap != null) { image.setImageBitmap(bitmap); if (grid) caption.text = "" } }
      }
      tile.setOnLongClickListener { toggle(row); true }
      tile.setOnClickListener {
        if (selected.isNotEmpty()) toggle(row)
        else {
          val xy = IntArray(2); tile.getLocationOnScreen(xy); val density = resources.displayMetrics.density
          if (grid && mime.startsWith("image/") && (android.os.Build.VERSION.SDK_INT >= 28 || mime != "image/gif" && !row.optString("name").endsWith(".gif", true))) {
            if (uri == null) dispatchOnAction(actionRow("unavailable", row))
            else if (photoWindow == null) {
              val host = owner.currentActivity ?: return@setOnClickListener
              val origin = android.graphics.RectF(0f, 0f, image.width.toFloat(), image.height.toFloat())
              image.drawable?.let { drawable -> origin.set(0f, 0f, drawable.intrinsicWidth.toFloat(), drawable.intrinsicHeight.toFloat()); image.imageMatrix.mapRect(origin) }
              val location = IntArray(2); image.getLocationOnScreen(location); origin.offset(location[0].toFloat(), location[1].toFloat())
              photoWindow = NativeAttachmentPhoto(host, uri, row.optString("name"), origin, { action -> dispatchOnAction(actionRow(action, row)) }, { photoWindow = null }).also { it.show() }
            }
          } else if (grid && mime.startsWith("image/")) dispatchOnAction(actionRow("image", row) + mapOf("x" to xy[0] / density, "y" to xy[1] / density, "width" to tile.width / density, "height" to tile.height / density))
          else showActions(row)
        }
      }
    }
    fun clear() { generation++; source = ""; image.setImageDrawable(null) }
  }
  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
