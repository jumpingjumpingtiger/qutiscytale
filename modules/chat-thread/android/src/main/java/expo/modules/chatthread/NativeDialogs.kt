package expo.modules.chatthread

import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.view.ContextThemeWrapper
import android.widget.LinearLayout
import android.widget.TextView
import android.graphics.Color
import org.json.JSONObject

internal object NativeDialogs {
  /** App-owned confirmation card for short decisions. */
  fun decision(context: Context, colors: ThreadColors, title: String, message: String,
    actions: List<Pair<String, () -> Unit>>): Dialog {
    fun dp(value: Int) = (value * context.resources.displayMetrics.density + .5f).toInt()
    val dialog = Dialog(context)
    dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
    val card = LinearLayout(context).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(20), dp(20), dp(20), dp(16))
      background = GradientDrawable().apply { cornerRadius = dp(22).toFloat(); setColor(colors.composerField) }
    }
    card.addView(TextView(context).apply {
      text = title; textSize = 20f; setTextColor(colors.text); typeface = Typeface.DEFAULT_BOLD
    }, LinearLayout.LayoutParams(-1, -2))
    card.addView(TextView(context).apply {
      text = message; textSize = 15f; setTextColor(colors.textSecondary)
      setPadding(0, dp(8), 0, dp(18))
    }, LinearLayout.LayoutParams(-1, -2))
    val row = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    actions.forEachIndexed { index, (label, action) ->
      val primary = index == actions.lastIndex
      val destructive = label.equals("Reject", ignoreCase = true)
        val ink = if (destructive) colors.danger else colors.tint
        val secondaryFill = androidx.core.graphics.ColorUtils.blendARGB(colors.composerField, colors.textSecondary, .14f)
      row.addView(TextView(context).apply {
        text = label; textSize = 14f; gravity = Gravity.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(if (primary) NativeUiStyle.onFill(ink) else NativeUiStyle.textOn(colors.text, secondaryFill))
        background = actionSurface(if (primary) ink else secondaryFill, ink, dp(12))
        isFocusable = true
        setOnClickListener { dialog.dismiss(); action() }
      }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { if (index > 0) marginStart = dp(4) })
    }
    card.addView(row, LinearLayout.LayoutParams(-1, -2))
    dialog.setContentView(card)
    dialog.window?.apply {
      setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
      setLayout((context.resources.displayMetrics.widthPixels * .9f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
      addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
      setDimAmount(.45f)
    }
    return dialog
  }

  fun colors(palette: JSONObject): ThreadColors {
    fun color(key: String, fallback: String) = runCatching {
      Color.parseColor(palette.optString(key, fallback))
    }.getOrDefault(Color.parseColor(fallback))
    return ThreadColors(
      background = color("background", "#DDE7F1"),
      composerField = color("backgroundElement", "#F0F4F8"),
      text = color("text", "#182334"),
      textSecondary = color("textSecondary", "#68788E"),
      tint = color("tint", "#187A58"),
      danger = color("danger", "#BB3333"),
    )
  }
  fun builder(context: Context, colors: ThreadColors): AlertDialog.Builder {
    val light = androidx.core.graphics.ColorUtils.calculateLuminance(colors.background) > .5
    return AlertDialog.Builder(ContextThemeWrapper(context, if (light)
      android.R.style.Theme_DeviceDefault_Light_Dialog_Alert else android.R.style.Theme_DeviceDefault_Dialog_Alert))
  }
  fun style(dialog: AlertDialog, colors: ThreadColors, destructive: Boolean = false, neutralPositive: Boolean = false) {
    val density = dialog.context.resources.displayMetrics.density
    dialog.window?.setBackgroundDrawable(GradientDrawable().apply {
      cornerRadius = 20f * density; setColor(colors.composerField)
    })
    dialog.findViewById<TextView>(android.R.id.message)?.setTextColor(colors.text)
    val titleId = dialog.context.resources.getIdentifier("alertTitle", "id", "android")
    if (titleId != 0) dialog.findViewById<TextView>(titleId)?.setTextColor(colors.text)
    listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL).forEach { kind ->
      dialog.getButton(kind)?.let { button ->
        val primary = kind == AlertDialog.BUTTON_POSITIVE
        val secondaryFill = androidx.core.graphics.ColorUtils.blendARGB(colors.composerField, colors.textSecondary, .14f)
        val fill = if (neutralPositive) secondaryFill else if (destructive) colors.danger else colors.tint
        button.setTextColor(if (primary && !neutralPositive) NativeUiStyle.onFill(fill) else NativeUiStyle.textOn(colors.text, secondaryFill))
        button.background = actionSurface(if (primary) fill else secondaryFill, fill, (12f * density).toInt())
        button.minHeight = (48 * density).toInt()
        button.setPadding((14 * density).toInt(), (6 * density).toInt(), (14 * density).toInt(), (6 * density).toInt())
      }
    }
  }
}

/** Apply the app palette after Android has created the dialog's button views. */
internal fun AlertDialog.Builder.showThemed(colors: ThreadColors, destructive: Boolean = false): AlertDialog =
  show().also { NativeDialogs.style(it, colors, destructive) }
