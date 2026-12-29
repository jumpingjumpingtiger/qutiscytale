package expo.modules.chatthread

import android.content.Context
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/** Shared metrics for the headings and actions on the Me page. */
internal object MeSectionStyle {
  const val INSET = 16
  const val ICON = 22
  const val GAP = 10
  const val HEIGHT = 48
  const val TITLE = 16f

  fun dp(context: Context, value: Int) = (value * context.resources.displayMetrics.density).toInt()

  fun icon(context: Context) = ImageView(context).apply {
    importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
    scaleType = ImageView.ScaleType.CENTER
  }

  fun iconParams(context: Context) = LinearLayout.LayoutParams(dp(context, ICON), dp(context, ICON)).apply {
    marginEnd = dp(context, GAP)
  }

  fun title(context: Context) = TextView(context).apply {
    textSize = TITLE
    gravity = Gravity.CENTER_VERTICAL
    setTypeface(null, android.graphics.Typeface.BOLD)
  }
}
