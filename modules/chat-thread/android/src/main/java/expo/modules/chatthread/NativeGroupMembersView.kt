package expo.modules.chatthread

import android.content.Context
import android.graphics.Color
import android.view.ViewGroup
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.views.ExpoView
import expo.modules.kotlin.viewevent.EventDispatcher
import org.json.JSONObject

/** Route-level host for the same native roster page used inside NativeChatWindow. */
internal class NativeGroupMembersView(context: Context, appContext: AppContext) : ExpoView(context, appContext) {
  override val shouldUseAndroidLayout = true
  private val onAction by EventDispatcher()
  internal var onActionSink: ((Map<String, Any>) -> Unit)? = null
  private fun dispatchOnAction(event: Map<String, Any>) {
    onActionSink?.invoke(event) ?: onAction(event)
  }
  private var rawModel: String? = null
  private var page: NativeGroupMembersPage? = null

  fun setModel(raw: String?) {
    if (raw == rawModel) return
    rawModel = raw
    disposePage()
    if (isAttachedToWindow) showPage()
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    showPage()
  }

  override fun onDetachedFromWindow() {
    disposePage()
    super.onDetachedFromWindow()
  }

  private fun showPage() {
    if (page != null) return
    val model = runCatching { JSONObject(rawModel ?: "{}") }.getOrNull() ?: return
    val groupId = model.optString("groupId").trim()
    val selfId = model.optString("selfIdentityId").trim()
    if (groupId.isBlank() || selfId.isBlank()) return
    val palette = model.optJSONObject("palette") ?: JSONObject()
    fun color(key: String, fallback: String) = runCatching {
      Color.parseColor(palette.optString(key, fallback))
    }.getOrDefault(Color.parseColor(fallback))
    val colors = ThreadColors(
      background = color("background", "#EEF3F8"),
      composerField = color("backgroundElement", "#F5F8FB"),
      tint = color("tint", "#187A58"),
      textOnAccent = color("textOnAccent", "#FFFFFF"),
      text = color("text", "#182334"),
      textSecondary = color("textSecondary", "#68788E"),
      border = color("border", "#D5DFE9"),
    )
    val created = NativeGroupMembersPage(
      context,
      groupId,
      selfId,
      colors,
      back = { dispatchOnAction(mapOf("action" to "back")) },
      openPeer = { identityId, grantPublicKey -> dispatchOnAction(mapOf<String, Any>(
        "action" to "openPeer", "identityId" to identityId, "memberGrantPublicKey" to grantPublicKey,
      )) },
      approvedAll = { dispatchOnAction(mapOf("action" to "approvedAll", "groupId" to groupId)) },
    )
    page = created
    addView(created, ViewGroup.LayoutParams(-1, -1))
    created.onShown()
  }

  private fun disposePage() {
    page?.let { old -> old.onRemoved(); removeView(old) }
    page = null
  }

  fun disposeForDestroy() = disposePage()
}
