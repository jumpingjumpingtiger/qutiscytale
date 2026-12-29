package expo.modules.chatthread

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.TextView
import expo.modules.kotlin.AppContext
import org.json.JSONObject

internal object NativePlazaOpenTiming {
  private var startedAt = 0L
  fun begin() { startedAt = android.os.SystemClock.elapsedRealtime() }
  fun firstFrame() {
    if (startedAt == 0L) return
    val elapsed = android.os.SystemClock.elapsedRealtime() - startedAt
    startedAt = 0L
    android.util.Log.i("PlazaOpenTiming", "tap to profile first frame: ${elapsed}ms")
  }
}

/** Plaza details and local media share one native scroll and presentation surface. */
internal class NativePlazaInfoPage(
  context: Context,
  private val owner: AppContext,
  private val emit: (String, Map<String, Any>) -> Unit,
  back: () -> Unit,
) : LinearLayout(context) {
  private val details = NativePlazaDetailsView(context, owner)
  internal fun onProfileEntering() = details.animateAvatarFrom(currentModel.optJSONObject("origin"))
  private var attachments: NativeAttachmentsView? = null
  private var currentModel = JSONObject()
  private var mediaAvailable = false
  private var mediaScheduled = false
  private var attachmentScope = ""
  private val mountMedia = Runnable {
    mediaScheduled = false
    if (isAttachedToWindow && mediaAvailable) ensureMedia()
  }
  private var photo: NativeAttachmentPhoto? = null
  private var hero: ProfileHeroLayout? = null
  private var heroSurface = Color.rgb(24, 122, 88)
  private val backIcon = ImageView(context).apply {
    scaleType = ImageView.ScaleType.CENTER
    contentDescription = "Back"
    setImageDrawable(ProfileActionIconDrawable("back", Color.BLACK, dp(24)))
  }
  private val toolbarTitle = TextView(context).apply {
    text = "Public plaza"; textSize = NativeUiStyle.TITLE; gravity = Gravity.CENTER_VERTICAL
    setTypeface(typeface, android.graphics.Typeface.BOLD)
  }
  private val media = LinearLayout(context).apply {
    orientation = VERTICAL
    visibility = GONE
    setPadding(dp(16), dp(12), dp(16), dp(16))
  }
  private val mediaTitle = TextView(context).apply {
    text = "Plaza content"; textSize = 17f
    setTypeface(typeface, android.graphics.Typeface.BOLD)
  }
  private val clearHistory = TextView(context).apply {
    text = "Clear"; textSize = 13f; gravity = Gravity.CENTER
    minHeight = dp(44); setPadding(dp(10), 0, dp(10), 0)
    contentDescription = "More options"; isFocusable = true
    setOnClickListener { anchor ->
      val colors = NativeDialogs.colors(currentModel.optJSONObject("palette") ?: JSONObject())
      showProfileMenu(anchor, colors, listOf(
        ProfileMenuItem(if (details.isPlazaBlocked()) "Unblock" else "Block", "block") { details.showBlockMenuAction() },
        ProfileMenuItem("Clear local history", "delete") { details.requestClearPlazaHistory() }
      ))
    }
  }
  private val history = TextView(context).apply {
    text = "View local history"; gravity = Gravity.CENTER
    minHeight = dp(48); isFocusable = true
    setOnClickListener { emit("action", mapOf("action" to "message")) }
  }
  init {
    viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
      override fun onPreDraw(): Boolean {
        if (viewTreeObserver.isAlive) viewTreeObserver.removeOnPreDrawListener(this)
        NativePlazaOpenTiming.firstFrame()
        return true
      }
    })
    orientation = VERTICAL
    addView(LinearLayout(context).apply {
      gravity = Gravity.CENTER_VERTICAL
      backIcon.isFocusable = true
      backIcon.setOnClickListener { back() }
      addView(backIcon, LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(6) })
      addView(toolbarTitle, LayoutParams(0, dp(52), 1f))
      addView(clearHistory, LayoutParams(dp(48), dp(48)))
    }, LayoutParams(-1, dp(52)))
    val column = LinearLayout(context).apply { orientation = VERTICAL }
    val scroll = ScrollView(context).apply { addView(column) }
    hero = ProfileHeroLayout(context, scroll, heroSurface, Color.BLACK,
      avatar = { profileHeroAvatar(context, heroSurface, "radar") },
      actionContainer = details.profileActionContainer, actionAnchor = details.profileActionAnchor)
    addView(hero, LayoutParams(-1, 0, 1f))
    column.addView(details, LayoutParams(-1, -2))
    column.addView(media, LayoutParams(-1, -2))
    media.addView(LinearLayout(context).apply {
      gravity = Gravity.CENTER_VERTICAL
      addView(mediaTitle, LayoutParams(0, -2, 1f))

    }, LayoutParams(-1, -2))
    media.addView(history, LayoutParams(-1, dp(48)))
    details.onActionSink = { emit("action", it) }
    details.onStateSink = {
      mediaAvailable = it["exists"] == true
      if (mediaAvailable && attachments == null && !mediaScheduled) {
        mediaScheduled = true
        // Let the profile draw before creating the media recycler and querying history.
        postDelayed(mountMedia, ChatMotion.ENTER + 32)
      }
      media.visibility = if (mediaAvailable && attachments != null) View.VISIBLE else View.GONE
      history.visibility = if (it["joined"] == true) View.GONE else View.VISIBLE
      emit("state", it)
    }
  }

  private fun ensureMedia() {
    if (attachments == null) {
      val view = NativeAttachmentsView(context, owner)
      view.onActionSink = { action ->
      if (action["action"] == "image") {
        val host = owner.currentActivity
        val uri = action["uri"]?.toString().orEmpty()
        if (host != null && uri.isNotBlank()) {
          photo?.close(immediately = true)
          photo = NativeAttachmentPhoto(host, uri, action["name"]?.toString().orEmpty(), null,
            { command -> emit("attachment", action + ("action" to command)) }, { photo = null }).also { it.show() }
        }
      } else emit("attachment", action)
      }
      attachments = view
      media.addView(view, 1, LayoutParams(-1, dp(220)))
    }
    updateAttachments()
    media.visibility = View.VISIBLE
  }

  private fun updateAttachments() {
    val view = attachments ?: return
    val model = currentModel
    val palette = model.optJSONObject("palette") ?: JSONObject()
    val scope = "${model.optString("ownerId")}:${model.optString("id")}:$palette"
    if (scope == attachmentScope) return
    attachmentScope = scope
    view.setModel(JSONObject().put("palette", palette)
      .put("ownerId", model.optString("ownerId")).put("plazaId", model.optString("id"))
      .put("category", "photos").put("showCategories", true).put("layout", "grid")
      .put("empty", "No plaza photos on this device.").toString())
  }

  fun setModel(raw: String) {
    val model = JSONObject(raw)
    currentModel = model
    val palette = model.optJSONObject("palette") ?: JSONObject()
    fun color(key: String, fallback: String) = runCatching { Color.parseColor(palette.optString(key, fallback)) }.getOrDefault(Color.parseColor(fallback))
    heroSurface = color("tint", "#187A58")
    hero?.setTheme(heroSurface, color("text", "#182334"), color("background", "#DDE7F1"))
    hero?.setIdentity(model.optString("name"), "Plaza")
    setBackgroundColor(color("background", "#EEF3F8"))
    val ink = color("text", "#182334")
    backIcon.setImageDrawable(ProfileActionIconDrawable("back", ink, dp(24)))
    backIcon.background = actionSurface(Color.TRANSPARENT, ink, dp(24))
    toolbarTitle.setTextColor(ink)
    mediaTitle.setTextColor(color("text", "#182334"))
    history.setTextColor(color("tint", "#187A58"))
    history.background = actionSurface(color("tintMuted", "#DCEEFF"), color("tint", "#187A58"), dp(14))
    clearHistory.text = ""
    clearHistory.setPadding(0, 0, 0, 0)
    clearHistory.setCompoundDrawables(null, null, null, null)
    clearHistory.background = actionSurface(Color.TRANSPARENT, color("danger", "#BB3333"), dp(24))
    val clearIcon = android.text.SpannableString(" ")
    val drawable = ProfileActionIconDrawable("more", ink, dp(24))
    clearIcon.setSpan(android.text.style.ImageSpan(drawable), 0, 1, 0)
    clearHistory.text = clearIcon
    clearHistory.background = actionSurface(Color.TRANSPARENT, ink, dp(24))
    clearHistory.isEnabled = !model.optBoolean("busy")
    clearHistory.alpha = if (clearHistory.isEnabled) 1f else .45f
    details.setModel(raw)
    updateAttachments()
  }

  override fun onDetachedFromWindow() {
    removeCallbacks(mountMedia)
    mediaScheduled = false
    photo?.close(immediately = true)
    photo = null
    super.onDetachedFromWindow()
  }

  private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()
}
