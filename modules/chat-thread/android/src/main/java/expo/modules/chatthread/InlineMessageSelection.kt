package expo.modules.chatthread

import android.graphics.Rect
import android.os.SystemClock
import android.text.Selection
import android.text.Spannable
import android.text.TextPaint
import android.util.TypedValue
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView

/** Hosts the platform selection toolbar and handles over a canvas-painted message. */
internal class InlineMessageSelection(private val host: FrameLayout) {
  private var child: TextView? = null
  private var mode: ActionMode? = null
  val active: Boolean get() = child != null

  fun start(value: String, paint: TextPaint, lineSpacing: Float): Boolean {
    if (value.isBlank() || !host.isAttachedToWindow || !host.isShown) return false
    finish()
    val view = TextView(host.context).apply {
      setTextIsSelectable(true)
      includeFontPadding = false
      setTextSize(TypedValue.COMPLEX_UNIT_PX, paint.textSize)
      setTextColor(paint.color)
      typeface = paint.typeface
      setPadding(0, 0, 0, 0)
      setLineSpacing(lineSpacing, 1f)
      if (android.os.Build.VERSION.SDK_INT >= 23) {
        breakStrategy = android.text.Layout.BREAK_STRATEGY_HIGH_QUALITY
        hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NONE
      }
      text = value
      isHapticFeedbackEnabled = false
    }
    view.customSelectionActionModeCallback = object : ActionMode.Callback {
      override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
        this@InlineMessageSelection.mode = mode
        return true
      }
      override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false
      override fun onActionItemClicked(mode: ActionMode, item: MenuItem) = false
      override fun onDestroyActionMode(mode: ActionMode) {
        if (this@InlineMessageSelection.mode === mode) this@InlineMessageSelection.mode = null
        host.post { if (child === view) finish() }
      }
    }
    child = view
    host.addView(view)
    host.requestLayout()
    host.invalidate()
    view.post {
      if (child !== view || !view.isAttachedToWindow) return@post
      view.requestFocus()
      val text = view.text as? Spannable
      if (text != null && text.isNotEmpty()) Selection.setSelection(text, 0, text.length)
      // TextView starts the toolbar when the long-press gesture is released.
      val now = SystemClock.uptimeMillis()
      val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 1f, view.lineHeight / 2f, 0)
      val up = MotionEvent.obtain(now, now, MotionEvent.ACTION_UP, 1f, view.lineHeight / 2f, 0)
      view.onTouchEvent(down)
      val handled = view.performLongClick()
      view.onTouchEvent(up)
      down.recycle(); up.recycle()
      if (handled && text != null && text.isNotEmpty()) Selection.setSelection(text, 0, text.length)
      if (!handled) finish()
    }
    return true
  }

  fun measure(width: Int, height: Int) {
    child?.measure(
      View.MeasureSpec.makeMeasureSpec(width.coerceAtLeast(1), View.MeasureSpec.EXACTLY),
      View.MeasureSpec.makeMeasureSpec(height.coerceAtLeast(1), View.MeasureSpec.EXACTLY),
    )
  }

  fun layout(x: Int, y: Int) {
    val view = child ?: return
    view.layout(x, y, x + view.measuredWidth, y + view.measuredHeight)
  }

  fun finish() {
    val view = child ?: return
    child = null
    val action = mode
    mode = null
    action?.finish()
    host.removeView(view)
    host.invalidate()
  }
}
