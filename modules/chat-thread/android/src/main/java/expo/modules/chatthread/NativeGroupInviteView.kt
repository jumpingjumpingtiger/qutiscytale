package expo.modules.chatthread

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import org.json.JSONObject

/** Android-owned preview and join action for a public group discovery invite. */
class NativeGroupInviteView(context: Context, private val owner: AppContext) : ExpoView(context, owner) {
  override val shouldUseAndroidLayout = true
  private val onAction by EventDispatcher()
  internal var onActionSink: ((Map<String, Any>) -> Unit)? = null
  private fun dispatchOnAction(event: Map<String, Any>) {
    onActionSink?.invoke(event) ?: onAction(event)
  }
  private val column = LinearLayout(context).apply {
    orientation = LinearLayout.VERTICAL
    gravity = Gravity.CENTER_VERTICAL
    setPadding(dp(24), dp(24), dp(24), dp(28))
  }
  private val title = TextView(context).apply { textSize = 24f; setTypeface(null, Typeface.BOLD) }
  private val description = TextView(context).apply { textSize = 15f; setPadding(0, dp(12), 0, dp(20)) }
  private val progress = ProgressBar(context)
  private val action = TextView(context).apply {
    textSize = 16f
    gravity = Gravity.CENTER
    minHeight = dp(52)
    setTypeface(null, Typeface.BOLD)
    isFocusable = true
  }
  private var rawModel = ""
  private var generation = 0
  private var groupId = ""
  private var invite: JSONObject? = null
  private var palette = JSONObject()
  private val dialogColors get() = NativeDialogs.colors(palette)
  private var alreadyMember = false
  private var busy = false
  private var error = ""

  init {
    addView(column, ViewGroup.LayoutParams(-1, -1))
    column.addView(title, LinearLayout.LayoutParams(-1, -2))
    column.addView(description, LinearLayout.LayoutParams(-1, -2))
    column.addView(progress, LinearLayout.LayoutParams(dp(36), dp(36)).apply { gravity = Gravity.CENTER_HORIZONTAL })
    column.addView(action, LinearLayout.LayoutParams(-1, dp(52)))
    action.setOnClickListener { onPrimaryAction() }
  }

  fun setModel(raw: String?) {
    val value = raw ?: "{}"
    if (value == rawModel) return
    rawModel = value
    generation++
    invite = null
    groupId = ""
    alreadyMember = false
    busy = false
    error = ""
    val model = runCatching { JSONObject(value) }.getOrDefault(JSONObject())
    palette = model.optJSONObject("palette") ?: JSONObject()
    val payloadRaw = model.optString("payloadJson")
    val token = generation
    if (payloadRaw.isBlank()) {
      error = "Invalid invite link."
      render()
      return
    }
    NativeChatSessionStore.execute {
      val result = runCatching {
        val parsed = NativeQrPayloadParser.parse(payloadRaw)
        val normalized = parsed.payloadJson ?: throw IllegalArgumentException(
          if (parsed.errorCode == "expired") "This invite has expired." else "Invalid invite link.",
        )
        val payload = JSONObject(normalized)
        require(payload.optString("kind") == "group_discover") { "This is not a public group discovery invite." }
        val id = payload.getString("groupId").trim().lowercase()
        val self = NativeAppRepository.activeIdentityId(context).orEmpty().trim().lowercase()
        val member = self.matches(Regex("[a-f0-9]{32}")) && NativeAppRepository.hasGroupMember(context, id, self)
        Triple(payload, member, id)
      }
      post {
        if (token != generation) return@post
        result.onSuccess { (payload, member, id) ->
          invite = payload
          alreadyMember = member
          groupId = id
        }.onFailure { failure -> error = failure.message ?: "Could not open this invite." }
        render()
      }
    }
    render()
  }

  private fun onPrimaryAction() {
    if (busy || error.isNotBlank()) return
    if (alreadyMember) {
      dispatchOnAction(mapOf("action" to "open", "groupId" to groupId))
      return
    }
    val payload = invite ?: return
    val request = JSONObject()
      .put("peerIdentityId", payload.optString("hostIdentityId"))
      .put("groupId", groupId)
      .put("host", payload.optString("host"))
      .put("port", payload.optInt("port", 0))
      .put("expiredAt", payload.optLong("expiredAt"))
    busy = true
    render()
    NativeChatMutations.requestGroupJoinFromQr(context.applicationContext, request.toString()) { accepted, failure ->
      if (!isAttachedToWindow) return@requestGroupJoinFromQr
      busy = false
      if (failure != null || !accepted) {
        val message = failure?.message ?: "Could not queue the group join request."
        render()
        owner.currentActivity?.let { activity ->
          NativeDialogs.builder(activity, dialogColors).setTitle("Could not request join").setMessage(message).setPositiveButton("OK", null).showThemed(dialogColors)
        }
        return@requestGroupJoinFromQr
      }
      render()
      dispatchOnAction(mapOf("action" to "join-complete", "groupId" to groupId))
    }
  }

  private fun render() {
    fun color(key: String, fallback: String) = runCatching {
      Color.parseColor(palette.optString(key, fallback))
    }.getOrDefault(Color.parseColor(fallback))
    val foreground = color("text", "#182334")
    val secondary = color("textSecondary", "#68788E")
    val tint = color("tint", "#187A58")
    setBackgroundColor(color("background", "#EEF3F8"))
    title.text = invite?.optString("groupName")?.takeIf { it.isNotBlank() } ?: "Group invite"
    title.setTextColor(foreground)
    description.text = when {
      busy -> "Sending join request…"
      error.isNotBlank() -> error
      alreadyMember -> "You are already a member of this group."
      else -> "This is a discovery invite. A group member must approve your request before you can join."
    }
    description.setTextColor(if (error.isNotBlank()) color("danger", "#BB3333") else secondary)
    progress.visibility = if (busy || (invite == null && error.isBlank())) VISIBLE else GONE
    action.visibility = if (error.isNotBlank() || (invite == null && !busy)) GONE else VISIBLE
    action.text = when {
      busy -> "Sending…"
      alreadyMember -> "Open group"
      else -> "Request join"
    }
    action.isEnabled = !busy && invite != null
    action.alpha = if (action.isEnabled) 1f else .6f
    action.setTextColor(NativeUiStyle.onFill(tint))
    action.background = actionSurface(tint, NativeUiStyle.onFill(tint), dp(14))
    requestLayout()
  }

  override fun onDetachedFromWindow() {
    generation++
    super.onDetachedFromWindow()
  }

  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
