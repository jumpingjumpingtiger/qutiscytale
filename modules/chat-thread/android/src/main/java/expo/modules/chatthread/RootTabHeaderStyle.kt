package expo.modules.chatthread

import android.graphics.Typeface
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView

internal object RootTabHeaderStyle {
  const val HEIGHT = 56
  const val ACTION = 48

  fun header(view: LinearLayout) {
    val density = view.resources.displayMetrics.density
    fun dp(value: Int) = (value * density + .5f).toInt()
    view.orientation = LinearLayout.HORIZONTAL
    view.gravity = Gravity.CENTER_VERTICAL
    view.setPadding(dp(20), 0, dp(16), 0)
  }

  fun title(view: TextView) {
    view.textSize = 20f
    view.setTypeface(view.typeface, Typeface.BOLD)
    view.includeFontPadding = false
    view.gravity = Gravity.START or Gravity.CENTER_VERTICAL
    view.setPadding(0, 0, 0, 0)
  }
}
