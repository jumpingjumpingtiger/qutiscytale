package expo.modules.chatthread

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback

/** A fixed-height search mode for list headers. */
internal class NativeSearchToolbar(context: Context, val field: EditText) : LinearLayout(context) {
  private fun dp(n: Int) = (n * resources.displayMetrics.density + .5f).toInt()
  private val back = ImageButton(context)
  private val clear = ImageButton(context)
  private var backCallback: OnBackPressedCallback? = null
  var expanded = false
    private set
  var onClosed: () -> Unit = {}

  init {
    orientation = HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    setPadding(dp(4), 0, dp(8), 0)
    visibility = View.GONE
    back.contentDescription = "Close search"
    clear.contentDescription = "Clear search"
    back.setOnClickListener { close() }
    clear.setOnClickListener { field.setText(""); field.requestFocus() }
    addView(back, LayoutParams(dp(48), dp(48)))
    addView(field, LayoutParams(0, dp(48), 1f))
    addView(clear, LayoutParams(dp(48), dp(48)))
    field.addTextChangedListener(object : android.text.TextWatcher {
      override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
      override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
        clear.visibility = if (s.isNullOrEmpty()) View.INVISIBLE else View.VISIBLE
      }
      override fun afterTextChanged(s: android.text.Editable?) {}
    })
    clear.visibility = View.INVISIBLE
  }

  fun palette(ink: Int, muted: Int, fill: Int) {
    listOf(back to "back", clear to "close").forEach { (button, icon) ->
      button.setImageDrawable(ProfileActionIconDrawable(icon, ink, dp(24)))
      button.background = actionSurface(Color.TRANSPARENT, ink, dp(24))
      button.scaleType = android.widget.ImageView.ScaleType.CENTER
    }
    field.setTextColor(ink)
    field.setHintTextColor(muted)
    field.setCompoundDrawablesRelative(null, null, null, null)
    field.background = android.graphics.drawable.GradientDrawable().apply {
      cornerRadius = dp(20).toFloat()
      setColor(fill)
    }
    field.setPadding(dp(14), 0, dp(14), 0)
  }

  fun open() {
    if (expanded) return
    expanded = true
    visibility = View.VISIBLE
    alpha = 0f
    animate().alpha(1f).setDuration(150).start()
    var ctx: Context? = context
    while (ctx is ContextWrapper && ctx !is ComponentActivity) ctx = ctx.baseContext
    (ctx as? ComponentActivity)?.let { activity ->
      backCallback = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() = close()
      }.also { activity.onBackPressedDispatcher.addCallback(activity, it) }
    }
    field.requestFocus()
    field.post {
      if (expanded && field.hasWindowFocus()) {
        (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
          ?.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT)
      }
    }
  }

  fun close() {
    if (!expanded) return
    expanded = false
    backCallback?.remove()
    backCallback = null
    (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
      ?.hideSoftInputFromWindow(field.windowToken, 0)
    field.clearFocus()
    field.setText("")
    animate().cancel()
    visibility = View.GONE
    onClosed()
  }

  override fun onDetachedFromWindow() {
    if (expanded) close()
    super.onDetachedFromWindow()
  }
}
