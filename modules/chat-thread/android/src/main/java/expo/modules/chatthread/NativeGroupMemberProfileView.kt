package expo.modules.chatthread

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import expo.modules.lantransport.NativeDiscoverySnapshot
import org.json.JSONObject
import java.security.MessageDigest
import java.text.DateFormat
import java.util.Date
import java.util.UUID

/** Native route for a member's group-scoped identity and personal-contact status. */
internal class NativeGroupMemberProfileView(context: Context, appContext: AppContext) : ExpoView(context, appContext) {
  override val shouldUseAndroidLayout = true
  private val onAction by EventDispatcher()
  internal var onActionSink: ((Map<String, Any>) -> Unit)? = null
  private fun dispatchOnAction(event: Map<String, Any>) {
    onActionSink?.invoke(event) ?: onAction(event)
  }
  private val requestKey = "group-member-profile-${UUID.randomUUID()}"
  private var rawModel: String? = null
  private var generation = 0
  private var busy = false
  private var root: View? = null
  private var actionButton: TextView? = null
  private var loadRunnable: Runnable? = null
  private val discoveryListener: () -> Unit = { scheduleReload(); Unit }

  fun setModel(raw: String?) {
    if (raw == rawModel) return
    rawModel = raw
    generation++
    removeCallbacks(loadRunnable)
    renderLoading()
    if (isAttachedToWindow) loadProfile()
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    NativeChatChanges.subscribe(this, context) { scheduleReload() }
    NativeDiscoverySnapshot.subscribe(discoveryListener)
    loadProfile()
  }

  override fun onDetachedFromWindow() {
    generation++
    removeCallbacks(loadRunnable)
    NativeDiscoverySnapshot.unsubscribe(discoveryListener)
    NativeChatChanges.unsubscribe(this)
    NativeProfileRequests.cancel(requestKey)
    super.onDetachedFromWindow()
  }

  private fun scheduleReload() {
    removeCallbacks(loadRunnable)
    loadRunnable = Runnable { loadProfile() }
    postDelayed(loadRunnable, 250L)
  }

  private fun loadProfile() {
    val request = runCatching { JSONObject(rawModel ?: "{}") }.getOrNull() ?: return
    val groupId = request.optString("groupId").trim()
    val grantKey = request.optString("memberGrantPublicKey").trim()
    if (groupId.isBlank() || grantKey.isBlank()) { renderMissing(request); return }
    val token = ++generation
    NativeChatSessionStore.execute {
      val result = runCatching {
        val db = NativeChatSessionStore.readDatabase(context)
        val owner = NativeAppRepository.activeIdentityId(context).orEmpty()
        check(owner.isNotBlank() && NativeIdentityScope.isGroupMember(db, owner, groupId)) { "Group is unavailable" }
        var groupName = "Group"
        db.rawQuery("SELECT group_name FROM groups WHERE group_id = ? LIMIT 1", arrayOf(groupId)).use {
          if (it.moveToFirst()) groupName = it.getString(0).orEmpty().ifBlank { "Group" }
        }
        var identityId = ""; var nickname = ""; var publicKey = ""; var encPublicKey = ""; var joinedAt = 0L
        db.rawQuery("SELECT identity_id, nickname, public_key, enc_public_key, joined_at FROM group_members WHERE group_id = ? AND grant_public_key = ? LIMIT 1",
          arrayOf(groupId, grantKey)).use { cursor ->
          if (cursor.moveToFirst()) {
            identityId = cursor.getString(0).orEmpty(); nickname = cursor.getString(1).orEmpty()
            publicKey = cursor.getString(2).orEmpty(); encPublicKey = cursor.getString(3).orEmpty(); joinedAt = cursor.getLong(4)
          }
        }
        var status = ""; var contactName = ""; var remark = ""
        if (identityId.isNotBlank()) db.rawQuery("SELECT status, nickname, COALESCE(remark, '') FROM contacts WHERE identity_id = ? LIMIT 1", arrayOf(identityId)).use {
          if (it.moveToFirst()) { status = it.getString(0).orEmpty(); contactName = it.getString(1).orEmpty(); remark = it.getString(2).orEmpty() }
        }
        val online = identityId == owner || NativeDiscoverySnapshot.isPeerRecentlyLive(identityId, System.currentTimeMillis(), 5_000L, 8_000L) ||
          (publicKey.isNotBlank() && NativeDiscoverySnapshot.isPublicKeyRecentlyLive(publicKey, System.currentTimeMillis(), 5_000L, 8_000L))
        val friendName = remark.ifBlank { contactName }
        val scopedId = if (identityId.isBlank()) "Unavailable" else shortSha("$groupId:$grantKey")
        MemberProfile(owner, groupName, identityId, nickname, publicKey, encPublicKey, status, friendName, joinedAt, online, scopedId)
      }
      post {
        if (!isAttachedToWindow || token != generation) return@post
        result.onSuccess { renderProfile(request, it) }.onFailure { renderMissing(request, it.message ?: "Member is unavailable") }
      }
    }
  }

  private data class MemberProfile(
    val owner: String, val groupName: String, val identityId: String, val nickname: String,
    val publicKey: String, val encPublicKey: String, val status: String, val contactName: String,
    val joinedAt: Long, val online: Boolean, val scopedId: String,
  )

  private fun renderLoading() {
    val model = runCatching { JSONObject(rawModel ?: "{}") }.getOrNull() ?: JSONObject()
    val colors = colors(model)
    val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(colors.background) }
    body.addView(toolbar(colors) { dispatchOnAction(mapOf("action" to "back")) })
    body.addView(label("Loading member…", 14f, colors.textSecondary).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(-1, 0, 1f))
    setContentView(body)
  }

  private fun renderMissing(request: JSONObject, message: String = "Member record unavailable") {
    if (!isAttachedToWindow) return
    val colors = colors(request)
    val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(colors.background) }
    body.addView(toolbar(colors) { dispatchOnAction(mapOf("action" to "back")) })
    body.addView(label(message, 14f, colors.textSecondary).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(-1, 0, 1f))
    setContentView(body)
  }

  private fun renderProfile(request: JSONObject, profile: MemberProfile) {
    val colors = colors(request)
    val groupId = request.optString("groupId")
    val grantKey = request.optString("memberGrantPublicKey")
    val isSelf = profile.identityId == profile.owner
    val isFriend = profile.status == "accepted"
    val displayName = profile.nickname.ifBlank { "Group member" } + if (isFriend && profile.contactName.isNotBlank()) " (${profile.contactName})" else ""
    val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(colors.background) }
    body.addView(toolbar(colors) { dispatchOnAction(mapOf("action" to "back")) })
    val scroll = ScrollView(context)
    val content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(18), dp(12), dp(18), dp(18)) }
    content.addView(TextView(context).apply {
      text = profile.nickname.take(1).uppercase().ifBlank { "?" }; textSize = 31f; gravity = Gravity.CENTER
      setTextColor(NativeUiStyle.onFill(colors.tint)); background = oval(colors.tint)
    }, LinearLayout.LayoutParams(dp(88), dp(88)).apply { bottomMargin = dp(8) })
    content.addView(label(displayName, 21f, colors.text).apply { gravity = Gravity.CENTER; setTypeface(null, Typeface.BOLD); maxLines = 2 }, LinearLayout.LayoutParams(-1, dp(40)))
    content.addView(label("${profile.groupName} · ${if (profile.online) "Online" else "Offline"}", 13f, colors.textSecondary).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(-1, dp(30)))

    val card = LinearLayout(context).apply {
      orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(4), dp(14), dp(4)); background = rounded(colors.composerField, 15)
    }
    row(card, "Group ID", shortSha(groupId), colors)
    val scoped = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL; orientation = LinearLayout.HORIZONTAL }
    scoped.addView(label(profile.scopedId, 13f, colors.text).apply { typeface = Typeface.MONOSPACE; gravity = Gravity.RIGHT; setTextIsSelectable(true) }, LinearLayout.LayoutParams(0, -2, 1f))
    scoped.addView(button("Copy", colors) {
      (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Group member ID", "$groupId:$grantKey"))
      Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
    }, LinearLayout.LayoutParams(-2, dp(38)))
    labeledRow(card, "Member ID in this group", scoped, colors)
    row(card, "Personal identity", if (profile.identityId.isBlank()) "Unavailable" else shortSha(profile.identityId), colors)
    val relation = when {
      isSelf -> "You"
      isFriend -> "Friend${profile.contactName.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""}"
      profile.status == "requested" -> "Request pending"
      else -> "Not added"
    }
    row(card, "Personal contact", relation, colors, if (isFriend) colors.tint else colors.textSecondary)
    val date = if (profile.joinedAt > 0) DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(profile.joinedAt)) else "Unavailable"
    row(card, "Membership", if (profile.joinedAt > 0) "Joined $date" else date, colors)
    content.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })

    if (!isSelf) {
      val primary = when {
        isFriend -> "Send message"
        profile.status == "requested" -> "Request pending"
        else -> "Add contact"
      }
      val action = button(primary, colors, if (isFriend) colors.tint else colors.composerField, if (isFriend) colors.textOnAccent else colors.tint) {
        if (busy || profile.identityId.isBlank() || profile.status == "requested") return@button
        if (isFriend) dispatchOnAction(mapOf("action" to "message", "identityId" to profile.identityId))
        else requestFriend(groupId, profile)
      }
      action.isEnabled = !busy && profile.identityId.isNotBlank() && (isFriend || profile.status != "requested")
      actionButton = action
      content.addView(action, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(12) })
    } else actionButton = null
    val note = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(12), dp(14), dp(12)); background = rounded(colors.composerField, 14) }
    note.addView(label("Group scoped identity", 14f, colors.text).apply { setTypeface(null, Typeface.BOLD) })
    note.addView(label("This group member is linked to the verified personal identity shown above. Contact status controls private messaging; group messages remain in this group.", 13f, colors.textSecondary).apply { maxLines = 4; setPadding(0, dp(4), 0, 0) })
    content.addView(note, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
    scroll.addView(content)
    body.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
    setContentView(body)
  }

  private fun requestFriend(groupId: String, profile: MemberProfile) {
    if (busy) return
    busy = true
    actionButton?.apply { isEnabled = false; text = "Sending…"; alpha = .55f }
    val requestId = NativeProfileRequests.register(requestKey) { _, error ->
      busy = false
      if (!isAttachedToWindow) return@register
      error?.let { Toast.makeText(context, it, Toast.LENGTH_LONG).show() } ?: Toast.makeText(context, "Request sent", Toast.LENGTH_SHORT).show()
      scheduleReload()
    }
    dispatchNativeProfileFriendRequest(
      context,
      profile.owner,
      profile.identityId,
      profile.publicKey,
      profile.encPublicKey,
      profile.nickname,
    ) { changed, error ->
      post {
        NativeProfileRequests.resolve(
          requestId,
          if (changed) "" else null,
          error?.message ?: if (!changed) "Could not send friend request" else null,
        )
      }
    }
  }

  private fun setContentView(view: View) {
    if (root !== view) { removeAllViews(); root = view; addView(view, ViewGroup.LayoutParams(-1, -1)) }
  }

  private fun row(parent: LinearLayout, title: String, value: String, colors: ThreadColors, valueColor: Int = colors.textSecondary) {
    labeledRow(parent, title, label(value, 13f, valueColor).apply { gravity = Gravity.RIGHT; setTextIsSelectable(true); typeface = Typeface.MONOSPACE }, colors)
  }

  private fun labeledRow(parent: LinearLayout, title: String, value: View, colors: ThreadColors) {
    val line = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(9), 0, dp(9)) }
    line.addView(label(title, 12f, colors.textSecondary), LinearLayout.LayoutParams(dp(132), -2))
    line.addView(value, LinearLayout.LayoutParams(0, -2, 1f))
    parent.addView(line)
  }

  private fun toolbar(colors: ThreadColors, back: () -> Unit) = LinearLayout(context).apply {
    gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(colors.background)
    addView(android.widget.ImageView(context).apply {
      scaleType = android.widget.ImageView.ScaleType.CENTER
      setImageDrawable(ProfileActionIconDrawable("back", colors.text, dp(24)))
      background = actionSurface(Color.TRANSPARENT, colors.text, dp(24))
      contentDescription = "Back"; isFocusable = true
      setOnClickListener { back() }
    }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(4); marginEnd = dp(8) })
    addView(label("Group member", 18f, colors.text).apply { setTypeface(null, Typeface.BOLD) },
      LinearLayout.LayoutParams(0, dp(52), 1f))
  }

  private fun button(text: String, colors: ThreadColors, action: () -> Unit) = button(text, colors, colors.composerField, colors.tint, action)
  private fun button(text: String, colors: ThreadColors, fill: Int, foreground: Int, action: () -> Unit) = TextView(context).apply {
    val ink = if (fill == colors.tint) NativeUiStyle.onFill(fill) else NativeUiStyle.textOn(foreground, fill)
    this.text = text; textSize = 14f; gravity = Gravity.CENTER; setTypeface(null, Typeface.BOLD); setTextColor(ink)
    background = actionSurface(fill, ink, dp(11)); isFocusable = true; setOnClickListener { action() }
  }
  private fun label(text: String, size: Float, color: Int) = TextView(context).apply { this.text = text; textSize = size; setTextColor(color); gravity = Gravity.CENTER_VERTICAL }
  private fun colors(model: JSONObject): ThreadColors {
    val palette = model.optJSONObject("palette") ?: JSONObject()
    fun color(key: String, fallback: String) = runCatching { Color.parseColor(palette.optString(key, fallback)) }.getOrDefault(Color.parseColor(fallback))
    return ThreadColors(
      background = color("background", "#EEF3F8"),
      composerField = color("backgroundElement", "#F5F8FB"),
      tint = color("tint", "#187A58"),
      textOnAccent = color("textOnAccent", "#FFFFFF"),
      text = color("text", "#182334"),
      textSecondary = color("textSecondary", "#68788E"),
      border = color("border", "#D5DFE9"),
    )
  }
  private fun rounded(color: Int, radius: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }
  private fun oval(color: Int) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }
  private fun shortSha(value: String): String = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
    .take(4).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
  fun disposeForDestroy() { generation++; removeCallbacks(loadRunnable); NativeProfileRequests.cancel(requestKey) }
}
