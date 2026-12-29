package expo.modules.chatthread

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import expo.modules.kotlin.AppContext
import org.json.JSONObject

/** Owns the camera, confirmation panel and their visibility in the page stack. */
internal class NativeScanPage(
  context: Context,
  owner: AppContext,
  private val emit: (String, Map<String, Any>) -> Unit,
  back: () -> Unit,
) : FrameLayout(context) {
  private val scanner = NativeQrScannerView(context, owner)
  private val panel = NativeSettingsListView(context, owner)
  private var scanning = false
  private val header = TextView(context).apply {
    text = "‹   Scan"; textSize = 20f; gravity = Gravity.CENTER_VERTICAL
    setPadding(dp(16), 0, 0, 0); setTextColor(Color.WHITE)
    setBackgroundColor(0x66000000); setOnClickListener { back() }
  }
  init {
    scanner.onQrScannedSink = { emit("action", it + ("action" to "scanned")) }
    scanner.onStatusSink = { emit("action", it + ("action" to "status")) }
    panel.onActionSink = { emit("action", it + ("action" to "panel")) }
    scanner.setActive(false)
    addView(scanner, LayoutParams(-1, -1))
    addView(header, LayoutParams(-1, dp(52), Gravity.TOP))
    addView(panel, LayoutParams(-1, dp(110), Gravity.BOTTOM))
  }
  fun setModel(raw: String) {
    val model = JSONObject(raw)
    val palette = model.optJSONObject("palette") ?: JSONObject()
    scanner.setPalette(palette.optString("background"), palette.optString("text"))
    scanning = model.optBoolean("active")
    scanner.setActive(scanning && isShown)
    panel.setModel(model.optJSONObject("panel")?.toString() ?: "{}")
    val params = panel.layoutParams as LayoutParams
    val height = dp(model.optInt("panelHeight", 110))
    if (params.height != height) { params.height = height; panel.layoutParams = params }
  }
  override fun onVisibilityAggregated(isVisible: Boolean) {
    super.onVisibilityAggregated(isVisible)
    scanner.setActive(scanning && isVisible)
  }
  override fun onDetachedFromWindow() {
    scanner.destroy()
    super.onDetachedFromWindow()
  }
  private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()
}
