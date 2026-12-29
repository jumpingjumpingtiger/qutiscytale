package expo.modules.chatthread

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.json.JSONObject
import org.telegram.ui.Components.ChatAttachAlert
import org.telegram.ui.Components.ChatAttachAlertGallery
import org.telegram.ui.Components.GalleryAsset
import java.util.concurrent.Executors

/** Shared Activity overlay for chat and Plaza. Callers own the eventual send or draft. */
internal class NativeChatAttachmentPanel(
  private val host: ViewGroup,
  private val requestPermissions: (Array<String>, () -> Unit) -> Unit,
  private val onAssets: (List<GalleryAsset>) -> Unit,
  private val onAction: (String) -> Unit,
  private val onDismiss: (Boolean) -> Unit = {},
) {
  private val context = host.context
  private fun dp(n: Int) = (n * context.resources.displayMetrics.density).toInt()
  private var palette = JSONObject()
  private fun color(key: String, fallback: String) =
    runCatching { Color.parseColor(palette.optString(key, fallback)) }.getOrDefault(Color.parseColor(fallback))
  private fun rounded(fill: Int, radius: Int) = GradientDrawable().apply {
    setColor(fill); cornerRadius = dp(radius).toFloat()
  }
  private val gallery = ChatAttachAlertGallery(context, executor)
  private val panel = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
  private val selected = linkedMapOf<String, GalleryAsset>()
  private var assets = emptyList<GalleryAsset>()
  private var mode = "image"
  private var requesting = false
  private var album: String? = null
  private var showAlbums = false
  private val header = FrameLayout(context)
  private val notice = TextView(context).apply {
    gravity = Gravity.CENTER_VERTICAL
    setPadding(dp(12), 0, dp(12), 0)
  }
  private val grid = RecyclerView(context).apply {
    layoutManager = GridLayoutManager(context, 3)
    itemAnimator = null
    overScrollMode = View.OVER_SCROLL_NEVER
  }
  private val albumBar = HorizontalScrollView(context).apply {
    isHorizontalScrollBarEnabled = false
    visibility = View.GONE
  }
  private val albumRow = LinearLayout(context)
  private val actions = LinearLayout(context).apply {
    gravity = Gravity.CENTER_VERTICAL
    setPadding(dp(8), dp(4), dp(8), dp(6))
  }
  private val selectionBar = LinearLayout(context).apply {
    gravity = Gravity.CENTER_VERTICAL
    setPadding(dp(12), 0, dp(12), 0)
    visibility = View.GONE
  }
  private val alert = ChatAttachAlert(host, panel) { restore ->
    gallery.cancel()
    selected.clear()
    assets = emptyList()
    onDismiss(restore)
  }
  val visible get() = alert.visible
  val closing get() = alert.closing

  init {
    header.addView(TextView(context).apply {
      text = "×"; textSize = 26f; gravity = Gravity.CENTER
      contentDescription = "Close"; setOnClickListener { dismiss() }
    }, FrameLayout.LayoutParams(dp(36), dp(36), Gravity.END or Gravity.CENTER_VERTICAL))
    albumBar.addView(albumRow)
    panel.addView(header, LinearLayout.LayoutParams(-1, dp(28)))
    panel.addView(notice, LinearLayout.LayoutParams(-1, dp(40)))
    panel.addView(grid, LinearLayout.LayoutParams(-1, 0, 1f))
    panel.addView(albumBar, LinearLayout.LayoutParams(-1, -2))
    panel.addView(actions, LinearLayout.LayoutParams(-1, -2))
    panel.addView(selectionBar, LinearLayout.LayoutParams(-1, dp(54)))
  }

  fun show(colors: JSONObject, beforeFocus: () -> Unit): Boolean {
    palette = colors
    if (!alert.show(beforeFocus)) return false
    grid.adapter = tiles
    mode = "image"; album = null; showAlbums = false; selected.clear()
    val surface = color("composerBackground", colorHex("backgroundElement", "#FFFFFF"))
    panel.setBackgroundColor(surface)
    header.background = rounded(surface, 12)
    (header.getChildAt(0) as TextView).setTextColor(color("text", "#17212B"))
    updateChrome()
    load(true)
    return true
  }

  private fun colorHex(key: String, fallback: String) = palette.optString(key, fallback)

  fun dismiss(animated: Boolean = true, restore: Boolean = false, after: () -> Unit = {}): Boolean {
    if (!visible && !closing) return false
    alert.dismiss(animated, restore, after)
    return true
  }

  fun refreshPermissions() {
    if (visible && !requesting) load(false)
  }

  private fun updateChrome() {
    actions.removeAllViews()
    for ((key, label, glyph) in listOf(
      Triple("image", "Gallery", "▧"), Triple("audio", "Audio", "♫"),
      Triple("video", "Video", "▶"), Triple("file", "File", "▤"),
    )) {
      val active = key == mode
      actions.addView(TextView(context).apply {
        text = glyph; textSize = 22f; gravity = Gravity.CENTER
        contentDescription = label
        setTextColor(color("tint", "#3390EC"))
        alpha = if (active) 1f else .72f
        if (active) background = rounded(color("tintMuted", "#DCEEFF"), 22)
        setOnClickListener {
          if (key == "file") dismiss(false) { onAction("file") }
          else {
            if (key == "image" && mode == key) {
              showAlbums = !showAlbums
              updateAlbums()
            } else {
              mode = key; album = null; showAlbums = false; selected.clear()
              updateChrome(); load(true)
            }
          }
        }
        setOnLongClickListener {
          if (key == "image") {
            mode = key; showAlbums = !showAlbums; updateChrome(); load(true); true
          } else false
        }
      }, LinearLayout.LayoutParams(0, dp(44), 1f))
    }
    actions.visibility = if (selected.isEmpty()) View.VISIBLE else View.GONE
    selectionBar.removeAllViews()
    selectionBar.visibility = if (selected.isEmpty()) View.GONE else View.VISIBLE
    selectionBar.addView(TextView(context).apply {
      text = "${selected.size} selected"; gravity = Gravity.CENTER_VERTICAL
      setTextColor(color("text", "#17212B"))
    }, LinearLayout.LayoutParams(0, -1, 1f))
    selectionBar.addView(TextView(context).apply {
      text = "Cancel"; gravity = Gravity.CENTER; setPadding(dp(12), 0, dp(12), 0)
      setTextColor(color("tint", "#3390EC"))
      setOnClickListener { selected.clear(); updateChrome(); tiles.notifyDataSetChanged() }
    })
    selectionBar.addView(TextView(context).apply {
      text = "Send"; gravity = Gravity.CENTER
      setPadding(dp(18), 0, dp(18), 0)
      setTextColor(Color.WHITE); background = rounded(color("tint", "#3390EC"), 22)
      setOnClickListener { commit(selected.values.toList()) }
    }, LinearLayout.LayoutParams(-2, dp(40)))
    updateAlbums()
  }

  private fun updateAlbums() {
    albumBar.visibility = if (showAlbums && mode == "image") View.VISIBLE else View.GONE
    albumRow.removeAllViews()
    if (albumBar.visibility != View.VISIBLE) return
    val albums = listOf<String?>(null) + assets.mapNotNull { it.album?.takeIf(String::isNotBlank) }.distinct()
    for (name in albums) albumRow.addView(TextView(context).apply {
      text = name ?: "Recent"; gravity = Gravity.CENTER
      setPadding(dp(12), 0, dp(12), 0)
      setTextColor(color("text", "#17212B"))
      background = rounded(color(if (name == album) "tintMuted" else "backgroundSelected", "#DCEEFF"), 18)
      setOnClickListener { album = name; tiles.notifyDataSetChanged(); updateAlbums() }
    }, LinearLayout.LayoutParams(-2, dp(30)).apply { marginEnd = dp(8) })
  }

  private fun permissions(): Array<String> = when {
    Build.VERSION.SDK_INT < 33 -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    mode == "audio" -> arrayOf(Manifest.permission.READ_MEDIA_AUDIO)
    Build.VERSION.SDK_INT >= 34 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
    else -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
  }
  private fun allowed(): Boolean {
    val permission = when {
      Build.VERSION.SDK_INT < 33 -> Manifest.permission.READ_EXTERNAL_STORAGE
      mode == "audio" -> Manifest.permission.READ_MEDIA_AUDIO
      mode == "video" -> Manifest.permission.READ_MEDIA_VIDEO
      else -> Manifest.permission.READ_MEDIA_IMAGES
    }
    return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED ||
      (Build.VERSION.SDK_INT >= 34 && mode != "audio" &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED)
  }
  private fun load(requestIfMissing: Boolean) {
    gallery.cancel()
    assets = emptyList(); tiles.notifyDataSetChanged()
    if (!allowed()) {
      notice.visibility = View.VISIBLE
      notice.text = "Allow media access"
      notice.setTextColor(color("tint", "#3390EC"))
      val ask = {
        if (!requesting) {
          requesting = true
          requestPermissions(permissions()) { host.post { requesting = false; if (visible) load(false) } }
        }
      }
      notice.setOnClickListener { ask() }
      val key = if (Build.VERSION.SDK_INT < 33) "storage" else if (mode == "audio") "audio" else "visual"
      val history = context.getSharedPreferences("chat-media-permission-requests", android.content.Context.MODE_PRIVATE)
      if (requestIfMissing && !history.getBoolean(key, false)) {
        history.edit().putBoolean(key, true).apply()
        ask()
      }
      return
    }
    notice.visibility = View.GONE
    val requestedMode = mode
    gallery.load(requestedMode, preview = true) { rows ->
      if (!visible || mode != requestedMode) return@load
      assets = rows; tiles.notifyDataSetChanged(); updateAlbums()
      if (rows.isEmpty()) {
        notice.visibility = View.VISIBLE; notice.text = "No media found"; notice.setOnClickListener(null)
      }
    }
  }

  private fun displayed() = if (album == null) assets else assets.filter { it.album == album }
  private inner class Tile(val root: FrameLayout) : RecyclerView.ViewHolder(root) {
    val image = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
    val badge = TextView(context).apply { gravity = Gravity.CENTER; textSize = 22f }
    val check = TextView(context).apply {
      text = "✓"; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
    }
    init {
      root.addView(image, FrameLayout.LayoutParams(-1, -1))
      root.addView(badge, FrameLayout.LayoutParams(-1, -1))
      root.addView(check, FrameLayout.LayoutParams(dp(28), dp(28), Gravity.TOP or Gravity.END).apply {
        topMargin = dp(6); marginEnd = dp(6)
      })
    }
  }
  private val tiles = object : RecyclerView.Adapter<Tile>() {
    override fun getItemCount() = displayed().size + if (mode == "image") 1 else 0
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Tile {
      val side = (parent.resources.displayMetrics.widthPixels / 3).coerceAtLeast(dp(88))
      return Tile(FrameLayout(context).apply { layoutParams = RecyclerView.LayoutParams(side, side); setPadding(dp(1), dp(1), dp(1), dp(1)) })
    }
    override fun onBindViewHolder(holder: Tile, position: Int) {
      val camera = mode == "image" && position == 0
      val asset = if (camera) null else displayed().getOrNull(position - if (mode == "image") 1 else 0)
      val key = asset?.uri?.toString()
      holder.image.tag = key
      holder.image.setImageDrawable(null)
      holder.root.setBackgroundColor(color("backgroundSelected", "#E8EEF5"))
      holder.badge.text = when { camera -> "📷\nCamera"; asset?.isVideo == true -> "▶"; asset?.isAudio == true -> "♫\n${asset.name}"; else -> "" }
      holder.badge.setTextColor(if (asset?.isVideo == true) Color.WHITE else color("tint", "#3390EC"))
      holder.check.background = rounded(color("tint", "#3390EC"), 20)
      holder.check.visibility = if (key != null && key in selected) View.VISIBLE else View.GONE
      holder.root.contentDescription = if (camera) "Camera" else asset?.name
      if (asset != null && !asset.isAudio && key != null) {
        MediaBitmapLoader.request(context, key, asset.isVideo) { bitmap, _ ->
          if (holder.image.tag == key && bitmap != null) holder.image.setImageBitmap(bitmap)
        }
      }
      holder.root.setOnClickListener {
        if (camera) dismiss(false) { onAction("camera") }
        else if (asset != null) {
          if (selected.isEmpty()) commit(listOf(asset)) else toggle(asset)
        }
      }
      holder.root.setOnLongClickListener {
        if (asset == null) false else { toggle(asset); true }
      }
    }
  }
  private fun toggle(asset: GalleryAsset) {
    val key = asset.uri.toString()
    if (selected.remove(key) == null) selected[key] = asset
    updateChrome(); tiles.notifyDataSetChanged()
  }
  private fun commit(rows: List<GalleryAsset>) {
    if (rows.isEmpty()) return
    dismiss(false) { onAssets(rows) }
  }
  companion object {
    private val executor = Executors.newSingleThreadExecutor()
  }
}
