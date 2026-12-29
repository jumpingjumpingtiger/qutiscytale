package expo.modules.chatthread

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.widget.FrameLayout
import org.telegram.ui.DialogsListController
import org.telegram.ui.recyclerview.ChatListItemAnimator

/** Keeps the swipe offset independent of RecyclerView's row animations. */
internal class SwipeDialogRow(context: Context) : FrameLayout(context), ChatListItemAnimator.Cell, DialogsListController.Preview {
  val content = CanvasDialogCell(context)
  var boundKey: String? = null
  private val actionWidth = 88f * resources.displayMetrics.density
  private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
  private val label = "Delete"

  init {
    setWillNotDraw(false)
    addView(content, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
  }

  fun setSwipeOffset(offset: Float) {
    if (content.translationX == offset) return
    content.translationX = offset
    invalidate()
  }

  override fun onDraw(canvas: Canvas) {
    super.onDraw(canvas)
    val offset = content.translationX
    if (offset >= 0f) return
    val right = width.toFloat()
    val save = canvas.save()
    canvas.clipRect(right + offset, 0f, right, height.toFloat())
    paint.color = 0xffc43e45.toInt()
    canvas.drawRect(right - actionWidth, 0f, right, height.toFloat(), paint)
    paint.color = Color.WHITE
    paint.textAlign = Paint.Align.CENTER
    paint.textSize = actionWidth * .148f
    canvas.drawText(label, right - actionWidth / 2, height / 2f - (paint.ascent() + paint.descent()) / 2, paint)
    canvas.restoreToCount(save)
  }

  override fun captureChange() = content.captureChange()
  override fun changeProgress(progress: Float) = content.changeProgress(progress)
  override fun freezePreview(value: Boolean) = content.freezePreview(value)
}
