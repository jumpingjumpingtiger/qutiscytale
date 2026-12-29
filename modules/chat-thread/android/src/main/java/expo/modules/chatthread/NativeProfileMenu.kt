package expo.modules.chatthread

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView

internal data class ProfileMenuItem(val label: String, val icon: String, val action: () -> Unit)

/** Palette-owned menu shared by all profile toolbars. */
internal fun showProfileMenu(anchor: View, colors: ThreadColors, items: List<ProfileMenuItem>) {
  val context = anchor.context
  fun dp(n: Int) = (n * context.resources.displayMetrics.density + .5f).toInt()
  val card = LinearLayout(context).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(dp(6), dp(6), dp(6), dp(6))
    background = GradientDrawable().apply { cornerRadius = dp(18).toFloat(); setColor(colors.composerField) }
  }
  val popup = PopupWindow(card, dp(208), -2, true).apply {
    setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
    isOutsideTouchable = true
    elevation = dp(8).toFloat()
  }
  items.forEach { item ->
    val row = LinearLayout(context).apply {
      gravity = Gravity.CENTER_VERTICAL
      setPadding(dp(12), 0, dp(12), 0)
      background = actionSurface(Color.TRANSPARENT, colors.tint, dp(12))
      isFocusable = true
      setOnClickListener { popup.dismiss(); item.action() }
    }
    row.addView(ImageView(context).apply {
      scaleType = ImageView.ScaleType.CENTER
      setImageDrawable(ProfileActionIconDrawable(item.icon, colors.textSecondary, dp(22)))
      importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }, LinearLayout.LayoutParams(dp(28), dp(28)))
    row.addView(TextView(context).apply {
      text = item.label; textSize = 15f; setTextColor(colors.text); gravity = Gravity.CENTER_VERTICAL
    }, LinearLayout.LayoutParams(0, -1, 1f).apply { marginStart = dp(10) })
    card.addView(row, LinearLayout.LayoutParams(-1, dp(48)))
  }
  popup.showAsDropDown(anchor, 0, 0, Gravity.END)
}
