package expo.modules.chatthread

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable

/** Shared entity and reachability marker for avatar corners. */
internal class NativeEntityBadge(private val density: Float, private val sizeDp: Int = 18) : Drawable() {
  private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
  private var kind = "p2p"
  private var online = false

  @Suppress("UNUSED_PARAMETER")
  fun update(kind: String, online: Boolean, surround: Int) {
    if (this.kind == kind && this.online == online) return
    this.kind = kind
    this.online = online
    invalidateSelf()
  }

  override fun draw(canvas: Canvas) {
    if (bounds.isEmpty) return
    val diameter = (sizeDp * density).coerceAtMost(minOf(bounds.width(), bounds.height()).toFloat())
    val radius = diameter / 2
    // The marker has a transparent surround so the page surface remains visible.
    val x = bounds.right - radius
    val y = bounds.bottom - radius
    val inset = (3f * density).coerceAtMost(radius / 3)
    paint.color = if (online) Color.parseColor("#239B59") else Color.parseColor("#808080")
    canvas.drawCircle(x, y, radius - inset, paint)
    val iconSize = diameter * .62f
    val icon = ProfileActionIconDrawable(when (kind) {
      "group" -> "groups"
      "plaza" -> "plaza"
      else -> "members"
    }, Color.WHITE, iconSize.toInt())
    val half = iconSize / 2
    icon.setBounds((x - half).toInt(), (y - half).toInt(), (x + half).toInt(), (y + half).toInt())
    icon.draw(canvas)
  }

  override fun setAlpha(alpha: Int) {}
  override fun setColorFilter(colorFilter: ColorFilter?) {}
  @Suppress("DEPRECATION")
  override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** Leave a separate gutter below and beside the avatar for its badge. */
internal fun android.view.View.reserveEntityBadgeCorner() {
  val inset = (12 * resources.displayMetrics.density + .5f).toInt()
  setPadding(0, 0, inset, inset)
}
