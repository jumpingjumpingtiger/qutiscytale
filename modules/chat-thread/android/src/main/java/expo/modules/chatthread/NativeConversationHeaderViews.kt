package expo.modules.chatthread

import android.content.Context
import android.view.Gravity
import android.view.View
import android.util.TypedValue
import android.widget.FrameLayout
import android.widget.ImageView

/** Shared geometry for conversation headers. The presence marker has its own gutter. */
internal object NativeConversationHeaderViews {
  private fun dp(context: Context, value: Int) =
    (value * context.resources.displayMetrics.density + .5f).toInt()

  fun back(context: Context, color: Int, action: () -> Unit) = ImageView(context).apply {
    scaleType = ImageView.ScaleType.CENTER
    contentDescription = "Back"
    setImageDrawable(ProfileActionIconDrawable("back", color, dp(context, 24)))
    isFocusable = true
    setOnClickListener { action() }
  }

  fun avatarSlot(context: Context, badge: NativeEntityBadge, vararg avatars: View) =
    FrameLayout(context).apply {
      // The badge sits outside the avatar circle.
      val size = avatarSize(context)
      avatars.forEach {
        addView(it, FrameLayout.LayoutParams(size, size, Gravity.START or Gravity.CENTER_VERTICAL))
      }
      foreground = badge
    }

  fun slotWidth(context: Context) = avatarSize(context) + dp(context, 20)
  /** Keep the touch target at least 48dp and accommodate scaled title text. */
  fun height(context: Context): Int {
    val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    fun line(sp: Float): Int {
      paint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, context.resources.displayMetrics)
      return kotlin.math.ceil((paint.descent() - paint.ascent()).toDouble()).toInt()
    }
    return maxOf(dp(context, 48), line(17f) + line(11f)) + dp(context, 8)
  }

  private fun avatarSize(context: Context) = height(context) - dp(context, 4)
}

