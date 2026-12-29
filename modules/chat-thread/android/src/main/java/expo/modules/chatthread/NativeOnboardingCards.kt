package expo.modules.chatthread

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.ImageView
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToInt

/** Swipeable setup steps. Actions use the existing identity creation flow. */
internal class NativeOnboardingCards(
  context: Context, private val palette: JSONObject, private val action: (String) -> Unit,
) : LinearLayout(context) {
  private fun dp(n: Int) = (n * resources.displayMetrics.density).roundToInt()
  private fun color(key: String, fallback: String) =
    runCatching { Color.parseColor(palette.optString(key, fallback)) }.getOrDefault(Color.parseColor(fallback))
  private val tint = color("tint", "#187A58")
  private val ink = color("text", "#182334")
  private val secondary = color("textSecondary", "#68788E")
  private val pages = LinearLayout(context)
  private val dots = TextView(context).apply { gravity = Gravity.CENTER; textSize = 14f; setTextColor(tint) }
  private var page = 0
  private val scroller = object : HorizontalScrollView(context) {
    private var startX = 0f
    private var startPage = 0
    override fun fling(velocityX: Int) { /* Snap to a single step on release. */ }
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
      if (event.actionMasked == MotionEvent.ACTION_DOWN) { startX = event.x; startPage = page }
      val result = super.dispatchTouchEvent(event)
      if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
        val delta = startX - event.x
        val target = if (abs(delta) > dp(32)) startPage + if (delta > 0) 1 else -1 else startPage
        post { go(target) }
      }
      return result
    }
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
      super.onSizeChanged(w, h, oldw, oldh)
      if (w > 0 && w != oldw) post {
        for (i in 0 until pages.childCount) pages.getChildAt(i).layoutParams =
          LinearLayout.LayoutParams(w, LayoutParams.WRAP_CONTENT)
        scrollTo(page * w, 0)
      }
    }
  }.apply { isHorizontalScrollBarEnabled = false }

  init {
    orientation = VERTICAL
    val steps = listOf(
      Triple("Welcome to LanLocalChat", "Your identity stays on this device. Set up a new identity or transfer one from another phone.", "queue"),
      Triple("Create identity", "Choose a nickname and avatar for this device.", "members"),
      Triple("Import from device", "Transfer an existing identity over the same Wi-Fi.", "scan"),
    )
    steps.forEachIndexed { index, (title, subtitle, icon) ->
      val card = LinearLayout(context).apply {
        orientation = VERTICAL; gravity = Gravity.CENTER
        setPadding(dp(20), dp(28), dp(20), dp(24))
        background = GradientDrawable().apply { setColor(color("backgroundElement", "#F0F4F8")); cornerRadius = dp(18).toFloat() }
      }
      card.addView(ImageView(context).apply { setImageDrawable(ProfileActionIconDrawable(icon, tint, dp(36))) },
        LayoutParams(dp(48), dp(48)))
      card.addView(TextView(context).apply { text = NativeUiStrings.display(title); textSize = 22f; setTypeface(null, 1); setTextColor(ink); gravity = Gravity.CENTER },
        LayoutParams(-1, -2).apply { topMargin = dp(12) })
      card.addView(TextView(context).apply { text = NativeUiStrings.display(subtitle); textSize = 15f; setTextColor(secondary); gravity = Gravity.CENTER },
        LayoutParams(-1, -2).apply { topMargin = dp(8); bottomMargin = dp(16) })
      card.addView(TextView(context).apply {
        text = NativeUiStrings.display(if (index == 0) "Continue" else title)
        textSize = 16f; gravity = Gravity.CENTER; setTextColor(NativeUiStyle.onFill(tint))
        background = GradientDrawable().apply { setColor(tint); cornerRadius = dp(12).toFloat() }
        isFocusable = true; setOnClickListener { if (index == 0) go(1) else action(if (index == 1) "create" else "import") }
      }, LayoutParams(-1, dp(48)))
      pages.addView(card, LayoutParams(dp(280), -2))
    }
    scroller.addView(pages)
    addView(scroller, LayoutParams(-1, -2))
    addView(dots, LayoutParams(-1, dp(36)))
    updateDots()
  }

  private fun go(index: Int) {
    page = index.coerceIn(0, 2)
    scroller.smoothScrollTo(page * scroller.width, 0)
    updateDots()
  }
  private fun updateDots() {
    dots.text = (0..2).joinToString("  ") { if (it == page) "●" else "○" }
    dots.contentDescription = "Step ${page + 1} of 3"
    dots.setOnClickListener { go((page + 1) % 3) }
  }
}
