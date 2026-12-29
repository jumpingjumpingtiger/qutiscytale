package expo.modules.chatthread

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import org.json.JSONObject

/** Public plaza detail controls; protocol mutations remain asynchronous commands. */
class NativePlazaDetailsView(context: Context, private val owner: AppContext) : ExpoView(context, owner) {
  override val shouldUseAndroidLayout = true
  private val onAction by EventDispatcher()
  internal var onActionSink: ((Map<String, Any>) -> Unit)? = null
  private fun dispatchOnAction(event: Map<String, Any>) {
    onActionSink?.invoke(event) ?: onAction(event)
  }
  private val onState by EventDispatcher()
  internal var onStateSink: ((Map<String, Any>) -> Unit)? = null
  private fun dispatchOnState(event: Map<String, Any>) {
    onStateSink?.invoke(event) ?: onState(event)
  }
  private val onContentSize by EventDispatcher()
  private val column = LinearLayout(context).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(dp(16), dp(12), dp(16), dp(16))
  }
  private val qr = NativeQrCodeView(context, owner)
  private var model = JSONObject()
  private var modelRaw = ""
  private var modelGeneration = 0
  private var showQr = false
  private var profileAvatar: android.view.View? = null
  private var avatarEntering = false
  private var deferredRender = false
  internal fun animateAvatarFrom(origin: JSONObject?) {
    val source = origin ?: return
    val target = profileAvatar ?: return
    if (avatarEntering) return
    avatarEntering = true
    target.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
      override fun onPreDraw(): Boolean {
        if (target.viewTreeObserver.isAlive) target.viewTreeObserver.removeOnPreDrawListener(this)
        if (!target.isAttachedToWindow || target.width <= 0) {
          avatarEntering = false
          return true
        }
      val x = source.optInt("x")
      val y = source.optInt("y")
      val size = source.optInt("width")
      ProfileAvatarMotion.enter(target, android.graphics.RectF(x.toFloat(), y.toFloat(), (x + size).toFloat(), (y + size).toFloat())) {
          avatarEntering = false
          if (deferredRender) { deferredRender = false; render() }
      }
        return true
      }
    })
  }
  private var showAnnouncement = false
  fun toggleInviteQr() {
    val host = owner.currentActivity ?: return
    val colors = NativeDialogs.colors(model.optJSONObject("palette") ?: JSONObject())
    val code = NativeQrCodeView(host, owner).apply { setValue(model.optString("invite")) }
    val dialog = NativeDialogs.builder(host, colors).setTitle("Plaza QR code")
      .setView(LinearLayout(host).apply {
        gravity = Gravity.CENTER; setPadding(dp(20), dp(12), dp(20), dp(12))
        addView(code, LinearLayout.LayoutParams(dp(240), dp(240)))
      }).setPositiveButton("Done", null).create()
    dialog.show(); NativeDialogs.style(dialog, colors)
  }
  internal fun showBlockMenuAction() = confirmBlockChange(model.optBoolean("blocked"))
  internal fun isPlazaBlocked() = model.optBoolean("blocked")
  private var lastHeight = 0
  private var editor: AlertDialog? = null
  private var editField: EditText? = null
  private var pendingNickname: String? = null
  private var mutationPending = false
  internal val profileActionContainer = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
  internal val profileActionAnchor = android.view.View(context)
  init { addView(column, ViewGroup.LayoutParams(-1, -2)) }
  fun setModel(raw: String?) {
    val nextRaw = raw ?: "{}"
    if (nextRaw == modelRaw) return
    modelRaw = nextRaw
    val next = JSONObject(nextRaw)
    val samePlaza = next.optString("id") == model.optString("id")
    if (!samePlaza) { closeEditor(); showQr = false; showAnnouncement = false }
    else listOf("nickname", "joined", "exists", "blocked", "announcementNickname", "invite", "error").forEach { key ->
      if (!next.has(key) && model.has(key)) next.put(key, model.opt(key))
    }
    model = next
    if (!model.optBoolean("busy") && pendingNickname != null) {
      if (model.optString("nickname") == pendingNickname && model.optString("error").isBlank()) closeEditor()
      else { pendingNickname = null; editor?.setMessage(model.optString("error").ifBlank { "Please try again." }); editor?.setCancelable(true); editor?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = true; editField?.isEnabled = true }
    }
    render()
    reloadNativeState()
  }

  private fun reloadNativeState() {
    val ownerId = model.optString("ownerId").trim()
    val plazaId = model.optString("id").trim()
    if (!plazaId.matches(Regex("[a-f0-9]{32}"))) return
    val fallbackName = model.optString("rawName").ifBlank { model.optString("name") }
    val token = ++modelGeneration
    NativeChatSessionStore.execute {
      val snapshot = runCatching { JSONObject(NativePlazaRepository.detailSnapshot(context, ownerId, plazaId, fallbackName)) }
      post {
        if (token != modelGeneration || !isAttachedToWindow || model.optString("id") != plazaId) return@post
        snapshot.onSuccess { native ->
          val previous = model.toString()
          val rawName = native.optString("name").ifBlank { fallbackName }
          model.put("rawName", rawName)
          model.put("name", formatPlazaTitle(rawName))
          model.put("nickname", native.optString("nickname", "Anonymous"))
          model.put("joined", native.optBoolean("joined"))
          model.put("exists", native.optBoolean("exists"))
          model.put("blocked", native.optBoolean("blocked"))
          model.put("announcementNickname", native.optString("announcementNickname", "—"))
          model.put("hasIdentity", ownerId.isNotBlank())
          model.put("invite", JSONObject().put("kind", "plaza").put("v", 1).put("plazaId", plazaId).put("name", rawName).toString())
          if (previous != model.toString()) render()
          publishState()
        }.onFailure { android.util.Log.w("NativePlazaDetails", "Could not load native Plaza profile state", it) }
      }
    }
  }
  private fun publishState() {
    val state = mapOf(
      "name" to model.optString("rawName").ifBlank { model.optString("name") },
      "nickname" to model.optString("nickname", "Anonymous"),
      "joined" to model.optBoolean("joined"),
      "exists" to model.optBoolean("exists"),
      "blocked" to model.optBoolean("blocked"),
    )
    if (state == lastPublishedState) return
    lastPublishedState = state
    dispatchOnState(state)
  }
  private var lastPublishedState: Map<String, Any>? = null
  private var renderedState: String? = null
  private fun render() {
    if (avatarEntering) { deferredRender = true; return }
    val state = "$showQr:$showAnnouncement:$model"
    if (renderedState == state) return
    renderedState = state
    // Detach without destroying the QR object; its payload/model remains scoped to this page.
    (qr.parent as? ViewGroup)?.removeView(qr)
    column.removeAllViews()
    val palette = model.optJSONObject("palette") ?: JSONObject()
    fun color(key: String, fallback: String) = runCatching { Color.parseColor(palette.optString(key, fallback)) }.getOrDefault(Color.parseColor(fallback))
    val text = color("text", "#182334"); val secondary = color("textSecondary", "#68788E"); val tint = color("tint", "#187A58")
    fun label(value: String, size: Float = 13f, foreground: Int = secondary) = TextView(context).apply { this.text = value; textSize = size; setTextColor(foreground) }
    val danger = color("danger", "#C2413B")
    val dangerSurface = color("dangerSurface", "#FCE8E6")
    val moduleFill = NativeUiStyle.raisedSurface(color("background", "#DDE7F1"), .18f)
    fun inlineIcon(icon: String, value: String, ink: Int): CharSequence {
      val result = android.text.SpannableString("  $value")
      val drawable = ProfileActionIconDrawable(icon, ink, dp(18))
      drawable.setBounds(0, 0, dp(18), dp(18))
      result.setSpan(android.text.style.ImageSpan(drawable, android.text.style.DynamicDrawableSpan.ALIGN_BASELINE), 0, 1, 0)
      return result
    }
    fun actionTile(value: String, icon: String, enabled: Boolean = true, action: () -> Unit) = LinearLayout(context).apply {
      val fill = when (icon) {
        "leave" -> NativeUiStyle.controlFill(dangerSurface, danger)
        else -> NativeUiStyle.raisedSurface(color("background", "#DDE7F1"), .38f)
      }
      val ink = NativeUiStyle.textOn(if (icon == "leave") danger else text, fill)
      orientation = LinearLayout.VERTICAL
      gravity = Gravity.CENTER
      background = actionSurface(fill, ink, dp(22))
      addView(android.widget.ImageView(context).apply {
        scaleType = android.widget.ImageView.ScaleType.CENTER
        setImageDrawable(ProfileActionIconDrawable(icon, ink, dp(21)))
        importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
      }, LinearLayout.LayoutParams(dp(24), dp(24)))
      addView(TextView(context).apply {
        this.text = value; textSize = 11f; gravity = Gravity.CENTER
        setTextColor(ink); maxLines = 1
        includeFontPadding = false
        importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
      }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3) })
      isEnabled = enabled; alpha = if (enabled) 1f else .45f; isFocusable = true; contentDescription = value
      setOnClickListener { if (isEnabled) action() }
    }
    fun button(value: String, enabled: Boolean = true, icon: String? = null, destructive: Boolean = false, action: () -> Unit) = TextView(context).apply {
      this.text = value; textSize = 14f; gravity = Gravity.CENTER_VERTICAL or Gravity.START; minHeight = dp(46); setPadding(dp(12), dp(6), dp(12), dp(6))
      val fill = Color.TRANSPARENT
      val ink = NativeUiStyle.textOn(if (destructive) danger else tint, color("background", "#DDE7F1"))
      setTextColor(ink)
      if (icon != null) this.text = inlineIcon(icon, value, ink)
      background = actionSurface(fill, ink, dp(12))
      isEnabled = enabled; alpha = if (enabled) 1f else .5f; isFocusable = true; setOnClickListener { if (isEnabled) action() }
    }
    val identity = LinearLayout(context).apply {
      orientation = LinearLayout.VERTICAL
      gravity = Gravity.CENTER_HORIZONTAL
    }
    val avatarArea = android.widget.FrameLayout(context)
    profileAvatar = avatarArea
    avatarArea.addView(android.widget.ImageView(context).apply {
      scaleType = android.widget.ImageView.ScaleType.CENTER
      setImageDrawable(ProfileActionIconDrawable("radar", NativeUiStyle.onFill(tint), dp(56)))
      background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(tint) }
      contentDescription = "Plaza"
    }, android.widget.FrameLayout.LayoutParams(dp(112), dp(112), Gravity.CENTER))
    avatarArea.addView(android.widget.ImageView(context).apply {
      scaleType = android.widget.ImageView.ScaleType.CENTER
      setImageDrawable(ProfileActionIconDrawable("qr", tint, dp(20)))
      contentDescription = "Show plaza QR code"
      background = actionSurface(Color.TRANSPARENT, tint, dp(20))
      setOnClickListener { toggleInviteQr() }
    }, android.widget.FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.END))
    identity.addView(avatarArea, LinearLayout.LayoutParams(-1, dp(112)).apply { topMargin = dp(12) })
    identity.addView(label(model.optString("name"), 21f, text).apply {
      gravity = Gravity.CENTER
      setTypeface(null, 1)
      maxLines = 2
      ellipsize = android.text.TextUtils.TruncateAt.END
    }, LinearLayout.LayoutParams(-1, dp(40)))
    column.addView(identity, LinearLayout.LayoutParams(-1, -2))
    val joined = model.optBoolean("joined"); val blocked = model.optBoolean("blocked"); val busy = model.optBoolean("busy"); val exists = model.optBoolean("exists")
    val actions = profileActionContainer
    actions.removeAllViews()
    val actionRows = listOf(Triple("message", "Message", joined && !blocked), Triple("search", "Search", exists), Triple("share", "Share", true), Triple("leave", "Leave", joined && !busy))
    actionRows.chunked(5).forEach { items ->
      val row = LinearLayout(context)
      items.forEach { (id, value, enabled) ->
      val tile = actionTile(value, id, enabled) {
        when (id) {
          "block" -> confirmBlockChange(blocked)
          "leave" -> confirmLeave()
          else -> emit(id)
        }
      }
      row.addView(tile, (LinearLayout.LayoutParams(0, dp(56), 1f))
        .apply { marginEnd = if (id == "leave") 0 else dp(4) })
      }
      actions.addView(row, LinearLayout.LayoutParams(-1, -2))
    }
    column.addView(profileActionAnchor, LinearLayout.LayoutParams(-1, dp(56)).apply { topMargin = dp(8) })
    if (!joined) column.addView(button(if (blocked) "Unblock plaza to join" else if (busy) "Joining…" else if (exists) "Rejoin plaza" else "Join plaza", !busy && !blocked, icon = "invite") { joinPlaza(model.optString("nickname", "Anonymous")) }, LinearLayout.LayoutParams(-1, -2))
    val metadata = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    val idRow = LinearLayout(context).apply {
      gravity = Gravity.CENTER_VERTICAL
      setPadding(dp(12), 0, dp(12), 0)
      background = actionSurface(moduleFill, tint, dp(18))
      isFocusable = true
      contentDescription = "Copy plaza ID"
      setOnClickListener { copy(model.optString("id")) }
      addView(TextView(context).apply {
        this.text = "Plaza ID"; textSize = 12f; setTextColor(NativeUiStyle.textOn(secondary, moduleFill))
        includeFontPadding = false
      }, LinearLayout.LayoutParams(dp(76), -2))
      addView(TextView(context).apply {
        this.text = model.optString("id"); textSize = 15f
        setTextColor(NativeUiStyle.textOn(text, moduleFill))
        typeface = android.graphics.Typeface.MONOSPACE
        maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        includeFontPadding = false
      }, LinearLayout.LayoutParams(0, -2, 1f))
      addView(android.widget.ImageView(context).apply {
        scaleType = android.widget.ImageView.ScaleType.CENTER
        setImageDrawable(ProfileActionIconDrawable("copy", NativeUiStyle.textOn(text, moduleFill), dp(18)))
        importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
      }, LinearLayout.LayoutParams(dp(24), dp(24)))
    }
    metadata.addView(LinearLayout(context).apply {
      gravity = Gravity.CENTER_VERTICAL
      setPadding(dp(12), 0, dp(8), 0)
      background = actionSurface(moduleFill, tint, dp(18))
      addView(label("Nickname", 12f, NativeUiStyle.textOn(secondary, moduleFill)), LinearLayout.LayoutParams(dp(76), -2))
      addView(label(model.optString("nickname", "Anonymous"), 15f, NativeUiStyle.textOn(text, moduleFill)).apply {
        maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
      }, LinearLayout.LayoutParams(0, -2, 1f))
      addView(android.widget.ImageView(context).apply {
        scaleType = android.widget.ImageView.ScaleType.CENTER
        setImageDrawable(ProfileActionIconDrawable("edit", tint, dp(18)))
        contentDescription = "Edit plaza nickname"
        isFocusable = true
        setOnClickListener { editNickname() }
      }, LinearLayout.LayoutParams(dp(40), dp(40)))
    }, LinearLayout.LayoutParams(-1, dp(44)).apply { bottomMargin = dp(4) })
    metadata.addView(idRow, LinearLayout.LayoutParams(-1, dp(44)))
    column.addView(metadata, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
    if (model.optBoolean("discovery")) {
      column.addView(button("UDP announcement ${if (showAnnouncement) "⌄" else "›"}", icon = "media") { showAnnouncement = !showAnnouncement; render() })
      if (showAnnouncement) column.addView(label("Type · Plaza advert · UDP\nVersion · 1\nPlaza ID · ${model.optString("id")}\nName · ${model.optString("rawName")}\nNickname · ${model.optString("announcementNickname", "—")}").apply { setTextIsSelectable(true) })
    }
    if (showQr) {
      qr.setValue(model.optString("invite")); column.addView(qr, LinearLayout.LayoutParams(dp(220), dp(220)).apply { gravity = Gravity.CENTER_HORIZONTAL })
      val sharing = LinearLayout(context)
      sharing.addView(button("Share invite", icon = "share") { val host = owner.currentActivity ?: return@button; host.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, model.optString("invite")) }, "Share plaza invite")) }, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(3), 0, dp(3), 0) })
      sharing.addView(button("Copy invite", icon = "copy") { copy(model.optString("invite")) }, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(3), 0, dp(3), 0) }); column.addView(sharing)
    }
    val error = model.optString("error"); if (error.isNotBlank()) column.addView(label(error, 13f, color("danger", "#BB3333")))
    requestLayout()
  }
  private fun editNickname() {
    if (editor != null) return
    val host = owner.currentActivity ?: return
    val field = EditText(host).apply { setSingleLine(); hint = "Anonymous"; filters = arrayOf(android.text.InputFilter.LengthFilter(40)); setText(model.optString("nickname")); setSelection(text.length) }
    editField = field
    val dialog = NativeDialogs.builder(host, NativeDialogs.colors(model.optJSONObject("palette") ?: JSONObject())).setTitle("Plaza nickname").setMessage("Your public nickname in this plaza").setView(field).setPositiveButton("Save", null).setNegativeButton("Cancel", null).create()
    editor = dialog
    dialog.setOnDismissListener { editor = null; editField = null; pendingNickname = null }
    dialog.setOnShowListener { dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener { if (pendingNickname == null) closeEditor() }; dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { if (pendingNickname == null) { val value = field.text.toString().trim().ifBlank { "Anonymous" }; field.isEnabled = false; dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false; dialog.setCancelable(false); joinPlaza(value) } } }
    dialog.show()
    NativeDialogs.style(dialog, NativeDialogs.colors(model.optJSONObject("palette") ?: JSONObject()))
    field.requestFocus(); dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
  }

  private fun confirmBlockChange(currentlyBlocked: Boolean) {
    val host = owner.currentActivity ?: return
    val colors = NativeDialogs.colors(model.optJSONObject("palette") ?: JSONObject())
    val dialog = NativeDialogs.builder(host, colors)
      .setTitle(if (currentlyBlocked) "Unblock plaza?" else "Block plaza?")
      .setMessage(if (currentlyBlocked) "Allow posts from this plaza again?" else "New posts from this plaza will be hidden on this device, and you will not be able to post there.")
      .setNegativeButton("Cancel", null)
      .setPositiveButton(if (currentlyBlocked) "Unblock" else "Block") { _, _ ->
        mutatePlaza(if (currentlyBlocked) "unblock" else "block")
      }
      .create()
    dialog.show()
    NativeDialogs.style(dialog, colors, neutralPositive = !currentlyBlocked)
  }

  private fun confirmLeave() {
    val host = owner.currentActivity ?: return
    val colors = NativeDialogs.colors(model.optJSONObject("palette") ?: JSONObject())
    val dialog = NativeDialogs.builder(host, colors)
      .setTitle("Leave plaza?")
      .setMessage("Stop receiving new messages. Local history is retained.")
      .setNegativeButton("Cancel", null)
      .setPositiveButton("Leave") { _, _ -> mutatePlaza("leave") }
      .create()
    dialog.show()
    NativeDialogs.style(dialog, colors, destructive = true)
  }

  fun requestClearPlazaHistory() = confirmClearHistory()

  private fun confirmClearHistory() {
    val host = owner.currentActivity ?: return
    val palette = model.optJSONObject("palette") ?: JSONObject()
    fun color(key: String, fallback: String) = runCatching { Color.parseColor(palette.optString(key, fallback)) }.getOrDefault(Color.parseColor(fallback))
    val colors = ThreadColors(
      background = color("background", "#DDE7F1"),
      composerField = color("backgroundElement", "#F0F4F8"),
      text = color("text", "#182334"),
      textSecondary = color("textSecondary", "#68788E"),
      tint = color("tint", "#187A58"),
    )
    val dialog = NativeDialogs.builder(host, colors)
      .setTitle("Clear local history?")
      .setMessage("Only this phone’s plaza messages will be removed. They cannot be downloaded again.")
      .setNegativeButton("Cancel", null)
      .setPositiveButton("Clear history", null)
      .create()
    dialog.setOnShowListener {
      NativeDialogs.style(dialog, colors, destructive = true)
      dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        dialog.dismiss()
        clearLocalHistory()
      }
    }
    dialog.show()
  }

  private fun clearLocalHistory() {
    if (mutationPending) return
    val ownerId = model.optString("ownerId").trim()
    val plazaId = model.optString("id").trim()
    if (ownerId.isBlank() || !plazaId.matches(Regex("[a-f0-9]{32}"))) {
      showActionError("An active identity is required.")
      return
    }
    mutationPending = true
    model.put("busy", true).put("error", "")
    render()
    NativePlazaHistoryActions.clearAndSnapshot(context, ownerId, plazaId) { raw, error ->
      post {
        mutationPending = false
        model.put("busy", false)
        if (error != null) {
          model.put("error", error.message ?: "Could not clear local history.")
          render()
          return@post
        }
        model.put("error", "")
        render()
        val activitySnapshot = runCatching { JSONObject(raw ?: "{}").optJSONObject("activitySnapshot")?.toString() }.getOrNull()
        val event = mutableMapOf<String, Any>("action" to "history-cleared")
        if (activitySnapshot != null) event["activitySnapshot"] = activitySnapshot
        dispatchOnAction(event)
      }
    }
  }

  private fun joinPlaza(nickname: String) = mutatePlaza("join", nickname)

  private fun mutatePlaza(action: String, nickname: String? = null) {
    if (mutationPending) return
    val ownerId = model.optString("ownerId").trim()
    val plazaId = model.optString("id").trim()
    if (ownerId.isBlank() || !plazaId.matches(Regex("[a-f0-9]{32}"))) {
      showActionError("An active identity is required.")
      return
    }
    val value = JSONObject()
      .put("ownerId", ownerId)
      .put("plazaId", plazaId)
    if (action == "join") value.put("name", model.optString("rawName").ifBlank { model.optString("name") })
      .put("nickname", nickname?.trim().orEmpty().ifBlank { "Anonymous" })
      .put("now", System.currentTimeMillis())
    mutationPending = true
    pendingNickname = nickname
    model.put("busy", true).put("error", "")
    render()
    NativeChatMutations.mutatePlaza(context.applicationContext, action, value.toString()) { _, error ->
      post {
        mutationPending = false
        model.put("busy", false)
        if (error != null) {
          val message = error.message ?: "Please try again."
          model.put("error", message)
          pendingNickname = null
          if (nickname != null) {
            editor?.setMessage(message)
            editor?.setCancelable(true)
            editor?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = true
            editField?.isEnabled = true
          }
          render()
          return@post
        }
        model.put("error", "")
        when (action) {
          "block" -> model.put("blocked", true)
          "unblock" -> model.put("blocked", false)
          "join" -> {
            model.put("joined", true).put("exists", true).put("nickname", nickname?.trim().orEmpty().ifBlank { "Anonymous" })
            pendingNickname = null
            closeEditor()
          }
          "leave" -> model.put("joined", false)
        }
        render()
        publishState()
        reloadNativeState()
        when (action) {
          "join" -> emit("message")
          // A stale joined projection may race another leave; a successful
          // no-op still completes the user's intent to exit this detail page.
          "leave" -> emit("leave-complete")
        }
      }
    }
  }

  private fun showActionError(message: String) {
    val host = owner.currentActivity ?: return
    val colors = NativeDialogs.colors(model.optJSONObject("palette") ?: JSONObject())
    NativeDialogs.builder(host, colors).setTitle("Plaza unavailable").setMessage(message).setPositiveButton("OK", null).showThemed(colors)
  }
  private fun copy(value: String) {
    (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Plaza", value))
    android.widget.Toast.makeText(context, "Copied", android.widget.Toast.LENGTH_SHORT).show()
  }
  private fun emit(action: String, value: String? = null) {
    val event = mutableMapOf<String, Any>("action" to action, "joined" to model.optBoolean("joined"))
    if (value != null) event["value"] = value
    dispatchOnAction(event)
  }
  private fun closeEditor() { editor?.dismiss(); editor = null; editField = null; pendingNickname = null }
  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    NativeChatChanges.subscribe(this, context) { reloadNativeState() }
    expo.modules.lantransport.NativePlazaDirectory.subscribe(plazaDirectoryListener)
    reloadNativeState()
  }
  private val plazaDirectoryListener: () -> Unit = { post { if (isAttachedToWindow) reloadNativeState() }; Unit }
  override fun onDetachedFromWindow() {
    profileAvatar?.animate()?.cancel()
    avatarEntering = false
    deferredRender = false
    modelGeneration++
    NativeChatChanges.unsubscribe(this)
    expo.modules.lantransport.NativePlazaDirectory.unsubscribe(plazaDirectoryListener)
    closeEditor()
    super.onDetachedFromWindow()
  }
  override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
    super.onLayout(changed, l, t, r, b); column.measure(MeasureSpec.makeMeasureSpec(r - l, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)); val height = column.measuredHeight; column.layout(0, 0, r - l, height)
    if (height != lastHeight) {
      lastHeight = height
      if (onActionSink == null) onContentSize(mapOf("height" to height / resources.displayMetrics.density))
    }
  }
  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
  private fun formatPlazaTitle(name: String): String = "#${name.trim().replace(Regex("^#+\\s*"), "").ifBlank { "Plaza" }}"
}
