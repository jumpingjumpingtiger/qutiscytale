package expo.modules.chatthread

import android.graphics.Canvas
import android.graphics.Paint
import androidx.recyclerview.widget.RecyclerView

/** Hairline separators do not change row measurement or scroll anchors. */
internal class NativeListDivider(
  private val inset: Int,
  private val firstItem: Int = 0,
  private val color: () -> Int,
) : RecyclerView.ItemDecoration() {
  private val paint = Paint()
  override fun onDraw(canvas: Canvas, parent: RecyclerView, state: RecyclerView.State) {
    paint.color = color()
    val rtl = parent.layoutDirection == android.view.View.LAYOUT_DIRECTION_RTL
    val start = if (rtl) 0f else inset.toFloat()
    val end = if (rtl) parent.width - inset.toFloat() else parent.width.toFloat()
    for (i in 0 until parent.childCount) {
      val child = parent.getChildAt(i)
      val position = parent.getChildAdapterPosition(child)
      if (position < firstItem || position >= state.itemCount - 1) continue
      val bottom = child.bottom + child.translationY
      canvas.drawRect(start, bottom - 1f, end, bottom, paint)
    }
  }
}
