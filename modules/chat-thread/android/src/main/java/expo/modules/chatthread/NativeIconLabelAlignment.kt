package expo.modules.chatthread

import android.view.Gravity
import android.widget.TextView
import kotlin.math.ceil

private val alignedLabels = java.util.WeakHashMap<TextView, Boolean>()

/** Center the icon and text as a unit within a vertical action tile. */
internal fun TextView.centerVerticalIconLabel() {
  if (alignedLabels.put(this, true) != null) return
  gravity = Gravity.CENTER
  includeFontPadding = false
  fun align() {
    val iconHeight = compoundDrawables[1]?.bounds?.height() ?: return
    val textHeight = ceil(paint.fontMetrics.descent - paint.fontMetrics.ascent).toInt()
    val inset = ((height - iconHeight - compoundDrawablePadding - textHeight) / 2).coerceAtLeast(0)
    if (paddingTop != inset || paddingBottom != inset) setPadding(paddingLeft, inset, paddingRight, inset)
  }
  addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> align() }
  post { align() }
}
