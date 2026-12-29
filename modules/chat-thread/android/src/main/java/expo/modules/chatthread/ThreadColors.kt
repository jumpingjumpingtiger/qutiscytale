package expo.modules.chatthread

import android.graphics.Color

data class ThreadColors(
  var background: Int = Color.parseColor("#EEF3F8"),
  var bubbleMine: Int = Color.parseColor("#D9F0FF"),
  var bubbleTheirs: Int = Color.parseColor("#FFFFFF"),
  var bubbleMineText: Int = Color.parseColor("#17212B"),
  var bubbleTheirsText: Int = Color.parseColor("#0F172A"),
  var composerBackground: Int = Color.parseColor("#FFFFFF"),
  var composerField: Int = Color.parseColor("#F5F8FA"),
  var tint: Int = Color.parseColor("#3390EC"),
  var tintMuted: Int = Color.parseColor("#DCEEFF"),
  var danger: Int = Color.parseColor("#C2413B"),
  var dangerSurface: Int = Color.parseColor("#FCE8E6"),
  var backgroundSelected: Int = Color.parseColor("#E8EEF5"),
  var textOnAccent: Int = Color.parseColor("#FFFFFF"),
  var text: Int = Color.parseColor("#17212B"),
  var textSecondary: Int = Color.parseColor("#667784"),
  var sender: Int = Color.parseColor("#3390EC"),
  var border: Int = Color.parseColor("#C8D5DE"),
)

internal fun ThreadColors.attachmentPalette(): org.json.JSONObject {
  fun hex(value: Int) = String.format("#%06X", value and 0xffffff)
  return org.json.JSONObject()
    .put("composerBackground", hex(composerBackground))
    .put("backgroundSelected", hex(backgroundSelected))
    .put("tint", hex(tint)).put("tintMuted", hex(tintMuted))
    .put("text", hex(text))
}
