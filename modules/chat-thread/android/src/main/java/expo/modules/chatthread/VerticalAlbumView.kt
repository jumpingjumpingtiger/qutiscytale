package expo.modules.chatthread

import android.content.Context
import android.graphics.Canvas
import android.graphics.RectF
import org.telegram.ui.recyclerview.ChatListItemAnimator
import android.graphics.Paint
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView

/** A single list row with independently interactive media cells. */
internal class VerticalAlbumView(context: Context) : ViewGroup(context), ChatListItemAnimator.Cell {
  private var origins: Map<String, RectF> = emptyMap()
  private var local = false

  fun collectTiles(out: MutableMap<String, RectF>) {
    for (i in 0 until childCount) {
      val cell = getChildAt(i) as CanvasMediaMessageCell
      val id = cell.boundMessageId() ?: continue
      val l = x + cell.x
      val t = y + cell.y
      out[id] = RectF(l, t, l + cell.width * cell.scaleX, t + cell.height * cell.scaleY)
    }
  }

  fun stageTiles(from: Map<String, RectF>, animator: ChatListItemAnimator) {
    val members = message?.albumMembers ?: return
    if (members.none { from.containsKey(it.id) }) return
    origins = members.mapNotNull { member -> from[member.id]?.let { member.id to RectF(it) } }.toMap()
    animator.captureChange(this)
  }

  override fun captureChange() { local = false }

  override fun changeProgress(progress: Float) {
    if (origins.isEmpty()) return
    if (!local) {
      for (rect in origins.values) rect.offset(-x, -y)
      local = true
    }
    val remaining = 1f - progress
    for (i in 0 until childCount) {
      val child = getChildAt(i) as CanvasMediaMessageCell
      val start = origins[child.boundMessageId()]
      child.pivotX = 0f
      child.pivotY = 0f
      child.alpha = if (start == null) progress else 1f
      child.translationX = ((start?.left ?: child.left.toFloat()) - child.left) * remaining
      child.translationY = ((start?.top ?: child.top.toFloat()) - child.top) * remaining
      child.scaleX = 1f + ((start?.width() ?: child.width.toFloat()) / child.width.coerceAtLeast(1) - 1f) * remaining
      child.scaleY = 1f + ((start?.height() ?: child.height.toFloat()) / child.height.coerceAtLeast(1) - 1f) * remaining
    }
    if (progress >= 1f) origins = emptyMap()
  }

  override fun onDetachedFromWindow() {
    changeProgress(1f)
    super.onDetachedFromWindow()
  }

  private var message: ChatThreadMessage? = null
  fun hasDifferentTiles(next: ChatThreadMessage): Boolean {
    val previous = message ?: return true
    return previous.verticalAlbum != next.verticalAlbum ||
      previous.albumMembers.orEmpty().map { it.id } != next.albumMembers.orEmpty().map { it.id }
  }
  private var colors = ThreadColors()
  private val label = TextPaint(Paint.ANTI_ALIAS_FLAG)
  private val footerRenderer = StableMetaRenderer()
  private val bounds = ArrayList<android.graphics.Rect>()
  private var headerHeight = 0
  private var footerHeight = 0
  private var transitioning = false

  init {
    setWillNotDraw(false)
    layoutParams = RecyclerView.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
  }

  fun bind(
    next: ChatThreadMessage, colors: ThreadColors, group: Boolean,
    onLongPress: (String, String, Float, Float, Float, Float) -> Unit,
    onImage: (String, String, Float, Float, Float, Float) -> Unit,
    onFile: (String, String, String?, String?, Boolean) -> Unit,
    onAvatar: (AvatarTap) -> Unit, onQuote: (String) -> Unit,
  ) {
    changeProgress(1f)
    message = next
    this.colors = colors.copy()
    val members = next.albumMembers.orEmpty()
    while (childCount > members.size) removeViewAt(childCount - 1)
    while (childCount < members.size) {
      addView(CanvasMediaMessageCell(context), LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
    }
    members.forEachIndexed { index, member ->
      val cell = getChildAt(index) as CanvasMediaMessageCell
      cell.setCompositeGeometry(1, 0)
      cell.setVisualTransitionInProgress(transitioning)
      cell.bind(member, colors, group, onImage, onFile, onAvatar, onQuote)
      cell.setOnLongClickListener {
        val loc = IntArray(2)
        cell.getLocationOnScreen(loc)
        val rect = cell.bubbleBounds()
        onLongPress(member.id, "open", loc[0] + rect.left, loc[1] + rect.top,
          rect.width().coerceAtLeast(1f), rect.height().coerceAtLeast(1f))
        true
      }
    }
    requestLayout()
    invalidate()
  }

  fun tile(id: String): CanvasMediaMessageCell? =
    (0 until childCount).mapNotNull { getChildAt(it) as? CanvasMediaMessageCell }
      .firstOrNull { it.boundMessageId() == id }

  fun setTransitioning(value: Boolean) {
    transitioning = value
    for (i in 0 until childCount) (getChildAt(i) as? CanvasMediaMessageCell)?.setVisualTransitionInProgress(value)
  }

  fun hasOpeningFrames(visibleTop: Int, visibleBottom: Int): Boolean {
    for (i in 0 until childCount) {
      val tile = getChildAt(i) as CanvasMediaMessageCell
      if (tile.bottom > visibleTop && tile.top < visibleBottom && !tile.hasOpeningFrame()) return false
    }
    return true
  }

  override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
    val width = MeasureSpec.getSize(widthMeasureSpec)
    val album = message
    val layout = album?.verticalAlbum
    if (layout == null) { setMeasuredDimension(width, 0); return }
    val side = dp(12)
    val mediaWidth = (width - side * 2).coerceAtLeast(1)
    val mediaHeight = (mediaWidth * layout.height).toInt().coerceIn(dp(100), dp(1400))
    headerHeight = if (album.senderHeaderVisible && !album.mine && !album.sender.isNullOrBlank()) dp(22) else 0
    footerHeight = if (messageMeta(album).isNotEmpty()) dp(20) else 0
    bounds.clear()
    layout.tiles.forEachIndexed { index, rect ->
      val gap = dp(2)
      val left = side + (rect.left * mediaWidth).toInt() + if (rect.left > 0f) gap else 0
      val right = side + (rect.right * mediaWidth).toInt() - if (rect.right < 1f) gap else 0
      val top = headerHeight + (rect.top * mediaHeight).toInt() + if (rect.top > 0f) gap else 0
      val bottom = headerHeight + (rect.bottom * mediaHeight).toInt() - if (rect.bottom < 1f) gap else 0
      val box = android.graphics.Rect(left, top, maxOf(left + 1, right), maxOf(top + 1, bottom))
      bounds += box
      val corners = (if (rect.left == 0f && rect.top == 0f) 1 else 0) or
        (if (rect.right == 1f && rect.top == 0f) 2 else 0) or
        (if (rect.right == 1f && rect.bottom == 1f) 4 else 0) or
        (if (rect.left == 0f && rect.bottom == 1f) 8 else 0)
      val cell = getChildAt(index) as CanvasMediaMessageCell
      cell.setCompositeGeometry(box.height(), corners)
      cell.measure(MeasureSpec.makeMeasureSpec(box.width(), MeasureSpec.EXACTLY),
        MeasureSpec.makeMeasureSpec(box.height(), MeasureSpec.EXACTLY))
    }
    setMeasuredDimension(width, headerHeight + mediaHeight + footerHeight + dp(2))
  }

  override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
    bounds.forEachIndexed { i, rect -> getChildAt(i).layout(rect.left, rect.top, rect.right, rect.bottom) }
  }

  override fun onDraw(canvas: Canvas) {
    super.onDraw(canvas)
    val album = message ?: return
    if (headerHeight > 0) {
      label.color = colors.sender
      label.textSize = sp(12f)
      label.isFakeBoldText = true
      val title = TextUtils.ellipsize(album.sender.orEmpty(), label, (width - dp(24)).toFloat(), TextUtils.TruncateAt.END)
      canvas.drawText(title.toString(), dp(12).toFloat(), dp(16).toFloat(), label)
    }
    if (footerHeight > 0) {
      label.color = colors.textSecondary
      label.textSize = sp(12f)
      label.isFakeBoldText = false
      val meta = messageMeta(album)
      val x = if (album.mine) width - dp(12) - footerRenderer.width(meta, label).toFloat() else dp(12).toFloat()
      footerRenderer.draw(canvas, meta, label, x, height - dp(5).toFloat())
    }
  }

  private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()
  private fun sp(value: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)
}
