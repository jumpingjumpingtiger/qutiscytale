package expo.modules.chatthread

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import org.json.JSONObject

/** Main-thread native controls never retain a navigation-in-progress latch. */
class NativeMeActionsView(context: Context, appContext: AppContext) : ExpoView(context, appContext) {
  override val shouldUseAndroidLayout = true
  private val onAction by EventDispatcher()
  internal var onActionSink: ((Map<String, Any>) -> Unit)? = null
  private fun dispatchOnAction(event: Map<String, Any>) {
    onActionSink?.invoke(event) ?: onAction(event)
  }
  private val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
  private data class ActionTile(val id: String, val icon: String, val root: LinearLayout, val glyph: ImageView, val label: TextView)
  private val buttons = mutableListOf<ActionTile>()
  private var lastForeground: Int? = null
  private var lastTint: Int? = null
  private var lastSurface: Int? = null

  init {
    addView(column, ViewGroup.LayoutParams(-1, -1))
    listOf(Triple("migrate", "Device Migration", "migrate"), Triple("files", "Files Transfer", "files"), Triple("scan", "Scan", "scan"))
      .forEach { (action, title, icon) ->
        val glyph = MeSectionStyle.icon(context).apply {
          setImageDrawable(ProfileActionIconDrawable(icon, Color.parseColor("#187A58"), dp(MeSectionStyle.ICON)))
          contentDescription = null
        }
        val label = MeSectionStyle.title(context).apply { text = title }
        val root = LinearLayout(context).apply {
          orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; isClickable = true; isFocusable = true
          setPadding(dp(MeSectionStyle.INSET), 0, dp(MeSectionStyle.INSET), 0)
          addView(glyph, MeSectionStyle.iconParams(context))
          addView(label, LinearLayout.LayoutParams(0, -2, 1f))
          addView(TextView(context).apply {
            text = "›"; textSize = 24f; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
          }, LinearLayout.LayoutParams(-2, -2))
          setOnClickListener { dispatchOnAction(mapOf("action" to action)) }
        }
        buttons.add(ActionTile(action, icon, root, glyph, label))
        column.addView(root, LinearLayout.LayoutParams(-1, 0, 1f))
      }
  }

  fun setPalette(raw: String?) {
    val palette = runCatching { JSONObject(raw ?: "{}") }.getOrDefault(JSONObject())
    fun color(key: String, fallback: String) = runCatching { Color.parseColor(palette.optString(key, fallback)) }.getOrDefault(Color.parseColor(fallback))
    val normal = color("backgroundElement", "#F0F4F8")
    val foreground = color("text", "#182334")
    val tint = color("tint", "#187A58")
    val surface = normal
    if (lastSurface != surface) column.background = actionSurface(surface, tint, dp(12))
    buttons.forEach { tile ->
      tile.label.text = NativeUiStrings.display(when (tile.id) {
        "migrate" -> "Device Migration"
        "files" -> "Files Transfer"
        else -> "Scan"
      })
      if (lastForeground != foreground) tile.label.setTextColor(foreground)
      if (lastTint != tint) tile.glyph.setImageDrawable(ProfileActionIconDrawable(tile.icon, tint, dp(MeSectionStyle.ICON)))
      if (lastForeground != foreground || lastSurface != surface) {
        (tile.root.getChildAt(2) as? TextView)?.setTextColor(NativeUiStyle.textOn(color("textSecondary", "#68788E"), surface))
        tile.label.setTextColor(NativeUiStyle.textOn(foreground, surface))
      }
      if (lastTint != tint) tile.root.background = actionSurface(Color.TRANSPARENT, tint, dp(12))
    }
    lastForeground = foreground
    lastTint = tint
    lastSurface = surface
  }

  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
