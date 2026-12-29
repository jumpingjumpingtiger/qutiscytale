package expo.modules.chatthread

import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/** Chat Brief, member list, content tabs and scoped search in the native stack. */
internal class NativeProfilePage(
  context: Context,
  private val profile: JSONObject,
  private val colors: ThreadColors,
  private val origin: android.graphics.RectF? = null,
  private val back: () -> Unit,
  private val message: (JSONObject) -> Unit,
  private val openPeer: (JSONObject) -> Unit,
  private val openMedia: (JSONObject) -> Unit,
  private val locate: (String) -> Unit,
  private val blockedChanged: (Boolean) -> Unit,
  private val emitCommand: (String, Map<String, Any?>) -> Unit,
  private val buildShareText: (JSONObject) -> String,
  private val onShare: (String) -> Unit = {},
  private val onPresented: () -> Unit = {},
) : LinearLayout(context), NativeChatPageLayout.Page {
  override val key = "brief-${UUID.randomUUID()}"
  override val view: View get() = this
  private lateinit var avatar: View
  private lateinit var avatarBadgeFrame: android.widget.FrameLayout
  private val pendingActions = HashSet<String>()
  private var disposed = false
  private var covered = false
  private var requestGeneration = 0
  private var sheet: Dialog? = null
  private val content = RecyclerView(context).apply { itemAnimator = null; overScrollMode = OVER_SCROLL_NEVER }
  private val profileHeader = LinearLayout(context).apply { orientation = VERTICAL }
  private val adapter = ContentAdapter()
  private val footer = LinearLayout(context)
  private val tabButtons = LinkedHashMap<String, MutableList<TextView>>()
  private var refreshNicknameLabel: TextView? = null
  private var messageAction: TextView? = null
  private var blockAction: TextView? = null
  private var shareAction: TextView? = null
  private var searchAction: TextView? = null
  private var leaveAction: TextView? = null
  private var deleteAction: TextView? = null
  private var stateGeneration = 0
  private var preparingShare = false
  private var hasShown = false
  private val presenceTick = object : Runnable {
    override fun run() {
      if (disposed || covered) return
      if (category == "members" || category == "groups") {
        for (i in 0 until content.childCount) {
          val holder = content.getChildViewHolder(content.getChildAt(i)) as? ContentHolder
          holder?.updatePresence()
        }
      }
      updateProfileBadge()
      postDelayed(this, 2000L)
    }
  }
  private val requestExpiry = Runnable { if (!disposed) { if (profile.optBoolean("group")) renderGroupFooter() else renderPeerFooter() } }
  private var entries = emptyList<JSONObject>()
  private val tabPositions = mutableMapOf<String, Pair<String, Int>>()
  private var requestedCategory: String? = null
  private var category = if (profile.optBoolean("group")) "members" else "groups"

  init {
    orientation = VERTICAL
    setBackgroundColor(colors.background)
    val titleBar = toolbar(if (profile.optBoolean("group")) "Group profile" else "Profile", back) as LinearLayout
    val titleLabel = titleBar.getChildAt(1) as TextView
    val expandedTitle = titleLabel.text.toString()
    val compactAvatar: View = if (profile.optBoolean("group")) TextView(context).apply {
      text = profile.optString("name").take(2); gravity = Gravity.CENTER; textSize = 12f
      setTextColor(NativeUiStyle.onFill(colors.tint))
      background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(this@NativeProfilePage.colors.tint) }
      visibility = View.GONE
    } else ImageView(context).apply {
      setImageBitmap(AvatarBitmapCache.get(resources, profile.optInt("avatarId", 1)))
      scaleType = ImageView.ScaleType.CENTER_CROP
      clipToOutline = true
      outlineProvider = object : android.view.ViewOutlineProvider() {
        override fun getOutline(view: View, outline: android.graphics.Outline) { outline.setOval(0, 0, view.width, view.height) }
      }
      visibility = View.GONE
    }
    titleBar.addView(compactAvatar, 1, LayoutParams(dp(32), dp(32)).apply { marginEnd = dp(8) })
    compactAvatar.foreground = NativeEntityBadge(resources.displayMetrics.density, 16)
    addView(titleBar)
    avatar = if (profile.optBoolean("group")) TextView(context).apply {
      text = profile.optString("name").take(2)
      textSize = 36f; gravity = Gravity.CENTER; setTextColor(NativeUiStyle.onFill(this@NativeProfilePage.colors.tint))
      background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(this@NativeProfilePage.colors.tint) }
    } else ImageView(context).apply {
      scaleType = ImageView.ScaleType.CENTER_CROP
      setImageBitmap(AvatarBitmapCache.get(resources, profile.optInt("avatarId", 1)))
      clipToOutline = true
      outlineProvider = object : android.view.ViewOutlineProvider() {
        override fun getOutline(view: View, outline: android.graphics.Outline) { outline.setOval(0, 0, view.width, view.height) }
      }
    }
    avatarBadgeFrame = android.widget.FrameLayout(context).apply {
      reserveEntityBadgeCorner()
      addView(avatar, android.widget.FrameLayout.LayoutParams(-1, -1))
      foreground = NativeEntityBadge(resources.displayMetrics.density, 26)
    }
    profileHeader.addView(avatarBadgeFrame, LayoutParams(dp(124), dp(124)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(12) })
    updateProfileBadge()
    profileHeader.addView(label(profile.optString("name"), 21f).apply { gravity = Gravity.CENTER; setTypeface(null, 1) }, LayoutParams(-1, dp(40)))
    val actions = LinearLayout(context).apply {
      gravity = Gravity.CENTER
      setPadding(0, dp(2), 0, dp(2))
    }
    val self = !profile.optBoolean("group") && profile.optString("id") == profile.optString("selfId")
    if (!self) {
      messageAction = actionTile("Message", "message") { message(profile) }
      updateMessageGate()
      actions.addView(messageAction, LayoutParams(0, -1, 1f).apply { setMargins(dp(3), 0, dp(3), 0) })
    }
    searchAction = actionTile("Search", "search") { showSearch() }
    actions.addView(searchAction, LayoutParams(0, -1, 1f).apply { setMargins(dp(3), 0, dp(3), 0) })
    shareAction = actionTile("Share", "share") {
      if (!preparingShare) {
        preparingShare = true
        updateMessageGate()
        val snapshot = JSONObject(profile.toString())
        NativeChatSessionStore.execute {
          val result = runCatching { buildShareText(snapshot).also { check(it.isNotBlank()) { "Share unavailable" } } }
          post {
            preparingShare = false
            if (disposed) return@post
            updateMessageGate()
            if (isAttachedToWindow && isShown && !covered && sheet == null) {
              result.mapCatching { onShare(it) }.onFailure {
                Toast.makeText(context, it.message ?: "Could not open sharing", Toast.LENGTH_LONG).show()
              }
            }
          }
        }
      }
    }
    actions.addView(shareAction, LayoutParams(0, -1, 1f).apply { setMargins(dp(3), 0, dp(3), 0) })
    val block = actionTile(if (profile.optBoolean("blocked")) "Unblock" else "Block", "block") {}
    blockAction = block
    block.setOnClickListener {
      val nextBlocked = !profile.optBoolean("blocked")
      themedAlert(if (nextBlocked) "Block?" else "Unblock?", profile.optString("name")) {
        command(if (nextBlocked) "block" else "unblock") {
          // The database invalidation can refresh this profile before the
          // mutation callback runs. Apply the requested state, never toggle
          // whatever value happened to arrive from that refresh.
          stateGeneration++
          profile.put("blocked", nextBlocked)
          blockedChanged(nextBlocked)
          block.text = if (nextBlocked) "Unblock" else "Block"
          val fill = NativeUiStyle.controlFill(colors.background, colors.text)
          val ink = NativeUiStyle.textOn(colors.text, fill)
          block.setTextColor(ink)
          block.background = actionSurface(fill, ink, dp(12))
          block.setCompoundDrawables(null, ProfileActionIconDrawable("block", ink, dp(22)), null, null)
          updateMessageGate(); if (profile.optBoolean("group")) renderGroupFooter() else renderPeerFooter()
        }
      }
    }
    if (!self) {
      titleBar.addView(ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER
        setImageDrawable(ProfileActionIconDrawable("more", colors.text, dp(24)))
        contentDescription = "More options"
        isFocusable = true
        setOnClickListener { anchor ->
          if (block.isEnabled) showProfileMenu(anchor, colors, listOf(
            ProfileMenuItem(if (profile.optBoolean("blocked")) "Unblock" else "Block", "block") { block.performClick() }
          ))
        }
      }, LayoutParams(dp(48), dp(48)))
      val group = profile.optBoolean("group")
      val last = if (group) actionTile("Leave", "leave", true) {
        themedAlert("Leave group?", profile.optString("name")) { command("leave") { back() } }
      } else actionTile("Delete", "delete", true) {
        themedAlert("Delete contact?", profile.optString("name")) { command("deleteContact") { back() } }
      }
      if (group) leaveAction = last else deleteAction = last
      actions.addView(last, LayoutParams(0, -1, 1f).apply { setMargins(dp(2), 0, dp(2), 0) })
      updateActionVisibility()
    }
    val actionAnchor = View(context)
    profileHeader.addView(actionAnchor, LayoutParams(-1, dp(58)))
    // Both fields share the same typography, padding and trailing action size.
    fun fieldAction(icon: String, description: String, click: () -> Unit) = ImageView(context).apply {
      scaleType = ImageView.ScaleType.CENTER
      setImageDrawable(ProfileActionIconDrawable(icon, colors.tint, dp(18)))
      contentDescription = description
      background = actionSurface(Color.TRANSPARENT, colors.tint, dp(20))
      isClickable = true; isFocusable = true
      setOnClickListener { click() }
    }
    fun fieldRow(caption: String, value: TextView, action: View?) = LinearLayout(context).apply {
      gravity = Gravity.CENTER_VERTICAL
      setPadding(dp(14), dp(8), dp(6), dp(8))
      addView(LinearLayout(context).apply {
        orientation = VERTICAL
        addView(label(caption, 12f).apply { setTextColor(NativeUiStyle.textOn(colors.textSecondary, NativeUiStyle.raisedSurface(colors.background, .18f))) }, LayoutParams(-1, -2))
        value.apply {
          textSize = 15f
          setTextColor(NativeUiStyle.textOn(colors.text, NativeUiStyle.raisedSurface(colors.background, .18f)))
          typeface = android.graphics.Typeface.DEFAULT
          maxLines = 1
          ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        }
        addView(value, LayoutParams(-1, -2).apply { topMargin = dp(2) })
      }, LayoutParams(0, -2, 1f))
      if (action != null) addView(action, LayoutParams(if (action is ViewGroup) -2 else dp(40), dp(40)).apply { marginStart = dp(8) })
    }
    val identity = label(profile.optString("id"), 15f)
    val copyId = fieldAction("copy", "Copy ${if (profile.optBoolean("group")) "group" else "identity"} ID") {
      (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
        .setPrimaryClip(ClipData.newPlainText("ID", profile.optString("id")))
      Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
    }
    val identityActions: View = if (profile.optBoolean("group")) copyId else LinearLayout(context).apply {
      gravity = Gravity.CENTER_VERTICAL
      addView(fieldAction("qr", "Show identity QR code") { showIdentityQr() }, LayoutParams(dp(40), dp(40)))
      addView(copyId, LayoutParams(dp(40), dp(40)))
    }
    profileHeader.addView(LinearLayout(context).apply {
      orientation = VERTICAL
      background = actionSurface(NativeUiStyle.raisedSurface(colors.background, .18f), colors.tint, dp(18))
      if (profile.optBoolean("group") && profile.optBoolean("joined")) {
        val nickname = label(profile.optString("myGroupNickname", ""), 15f)
        refreshNicknameLabel = nickname
        addView(fieldRow("My nickname", nickname, fieldAction("edit", "Edit my group nickname") { rename() }),
          LayoutParams(-1, -2))
        addView(View(context).apply { setBackgroundColor(androidx.core.graphics.ColorUtils.setAlphaComponent(colors.textSecondary, 45)) },
          LayoutParams(-1, dp(1)).apply { marginStart = dp(14); marginEnd = dp(14) })
      }
      addView(fieldRow(if (profile.optBoolean("group")) "Group ID" else "Identity ID", identity, identityActions),
        LayoutParams(-1, -2))
    }, LayoutParams(-1, -2).apply { setMargins(dp(16), dp(4), dp(16), dp(8)) })
    val categories = if (profile.optBoolean("group")) listOf("members", "photos", "media", "files") else listOf("groups", "photos", "media", "files")
    fun makeTabs(): android.widget.HorizontalScrollView {
      val tabs = LinearLayout(context).apply {
      gravity = Gravity.CENTER_VERTICAL
      setPadding(0, 0, 0, 0)
      }
    categories.forEach { tab ->
      val tabButton = TextView(context).apply {
        text = tab.replaceFirstChar { it.uppercase() }
        textSize = NativeUiStyle.SUPPORT; gravity = Gravity.CENTER
        compoundDrawablePadding = dp(3)
        setPadding(0, 0, 0, 0)
        minHeight = dp(NativeUiStyle.TOUCH)
        contentDescription = tab.replaceFirstChar { it.uppercase() }
        isClickable = true; isFocusable = true
        setOnClickListener { if ((requestedCategory ?: category) != tab) load(tab) }
      }
      tabButtons.getOrPut(tab) { mutableListOf() }.add(tabButton)
      tabs.addView(tabButton, LayoutParams(0, dp(56), 1f).apply { setMargins(dp(2), 0, dp(2), 0) })
    }
      return android.widget.HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        isFillViewport = true
        setPadding(dp(14), 0, dp(14), 0)
        clipToPadding = false
        setBackgroundColor(colors.background)
        addView(tabs)
      }
    }
    val inlineTabs = makeTabs()
    val stickyTabs = makeTabs().apply { visibility = View.INVISIBLE }
    updateTabChrome(category)
    val headerAdapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
      override fun getItemCount() = 2
      override fun getItemViewType(position: Int) = position
      override fun onCreateViewHolder(parent: ViewGroup, type: Int): RecyclerView.ViewHolder {
        val frame = android.widget.FrameLayout(context)
        val height = if (type == 0) -2 else dp(56)
        frame.layoutParams = if ((parent as? RecyclerView)?.layoutManager is GridLayoutManager)
          GridLayoutManager.LayoutParams(-1, height) else RecyclerView.LayoutParams(-1, height)
        return object : RecyclerView.ViewHolder(frame) {}
      }
      override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val frame = holder.itemView as ViewGroup
        val child = if (position == 0) profileHeader else inlineTabs
        if (child.parent !== frame) {
          (child.parent as? ViewGroup)?.removeView(child)
          frame.removeAllViews()
          frame.addView(child, ViewGroup.LayoutParams(-1, -2))
        }
      }
    }
    content.adapter = ConcatAdapter(headerAdapter, adapter)
    content.layoutManager = LinearLayoutManager(context)
    val pane = android.widget.FrameLayout(context)
    pane.addView(content, android.widget.FrameLayout.LayoutParams(-1, -1))
    pane.addView(stickyTabs, android.widget.FrameLayout.LayoutParams(-1, dp(56), Gravity.TOP))
    content.addOnScrollListener(object : RecyclerView.OnScrollListener() {
      override fun onScrolled(view: RecyclerView, dx: Int, dy: Int) {
        val layout = view.layoutManager as? LinearLayoutManager ?: return
        val first = layout.findFirstVisibleItemPosition()
        val inline = layout.findViewByPosition(1)
        val pinned = first > 1 || (first >= 1 && inline != null && layout.getDecoratedTop(inline) <= view.paddingTop)
        stickyTabs.visibility = if (pinned) View.VISIBLE else View.INVISIBLE
        val collapsed = first > 0 || (layout.findViewByPosition(0)?.let { layout.getDecoratedBottom(it) <= view.paddingTop } == true)
        titleLabel.text = if (collapsed) profile.optString("name") else expandedTitle
        compactAvatar.visibility = if (collapsed) View.VISIBLE else View.GONE
        if (pinned) stickyTabs.scrollTo(inlineTabs.scrollX, 0)
      }
    })
    content.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
      var downX = 0f
      var downY = 0f
      var swiping = false
      override fun onInterceptTouchEvent(rv: RecyclerView, event: android.view.MotionEvent): Boolean {
        when (event.actionMasked) {
          android.view.MotionEvent.ACTION_DOWN -> { downX = event.x; downY = event.y; swiping = false }
          android.view.MotionEvent.ACTION_MOVE -> {
            val dx = kotlin.math.abs(event.x - downX); val dy = kotlin.math.abs(event.y - downY)
            if (dx > dp(24) && dx > dy * 1.5f) { swiping = true; rv.stopScroll(); return true }
          }
        }
        return false
      }
      override fun onTouchEvent(rv: RecyclerView, event: android.view.MotionEvent) {
        if (swiping && event.actionMasked == android.view.MotionEvent.ACTION_UP) {
          val dx = event.x - downX
          if (kotlin.math.abs(dx) > dp(48)) {
            val index = categories.indexOf(requestedCategory ?: category) + if (dx < 0) 1 else -1
            categories.getOrNull(index)?.let { load(it) }
          }
        }
        if (event.actionMasked == android.view.MotionEvent.ACTION_UP || event.actionMasked == android.view.MotionEvent.ACTION_CANCEL) swiping = false
      }
    })
    val hero = ProfileHeroLayout(context, pane, colors.tint, colors.text,
      avatar = { profileHeroAvatar(context, colors.tint, "members", if (profile.optBoolean("group")) null else profile.optInt("avatarId", 1)) },
      actionContainer = actions, actionAnchor = actionAnchor,
      scrollProbe = content, name = profile.optString("name"), subtitle = if (profile.optBoolean("group")) "Group" else "", baseSurface = colors.background)
    addView(hero, LayoutParams(-1, 0, 1f))
    if (profile.optBoolean("group")) renderGroupFooter() else renderPeerFooter()
    updateMessageGate()
    footer.orientation = HORIZONTAL
    footer.gravity = Gravity.CENTER
    footer.setPadding(dp(12), dp(6), dp(12), dp(6))
    addView(footer, LayoutParams(-1, dp(64)))
    load(category)
  }

  override fun onShown() {
    covered = false
    removeCallbacks(presenceTick); post(presenceTick)
    onPresented()
    NativeChatChanges.subscribe(this, context) { refreshState() }
    refreshState()
    if (hasShown) load(category) else hasShown = true
  }
  private fun updateProfileBadge() {
    val group = profile.optBoolean("group")
    val id = profile.optString("id")
    val online = if (group) expo.modules.lantransport.NativeLanTransportDispatch.isGroupChannelOnline(
      profile.optString("type"), profile.optString("boundLanHint").takeUnless { it.isBlank() || it == "null" })
    else expo.modules.lantransport.LanWifiNetwork.isLanWifiAvailable(context) &&
      (id == profile.optString("selfId") || expo.modules.lantransport.NativeDiscoverySnapshot.isPeerOrPublicKeyRecentlyLive(
        id, profile.optString("publicKey"), System.currentTimeMillis(), 5_000L, 8_000L))
    (avatarBadgeFrame.foreground as? NativeEntityBadge)?.update(if (group) "group" else "p2p", online, colors.background)
    val titleBar = getChildAt(0) as? LinearLayout
    (titleBar?.getChildAt(1)?.foreground as? NativeEntityBadge)?.update(if (group) "group" else "p2p", online, colors.background)
  }
  override fun onCovered() { covered = true; removeCallbacks(presenceTick); NativeChatChanges.unsubscribe(this) }
  private fun refreshState() {
    val token = ++stateGeneration
    val owner = profile.optString("selfId"); val target = profile.optString("id"); val group = profile.optBoolean("group")
    NativeChatSessionStore.execute {
      val state = runCatching {
        val db = NativeChatSessionStore.readDatabase(context)
        val blocked = db.rawQuery("SELECT 1 FROM blocked_chats WHERE owner_id = ? AND target_type = ? AND target_id = ? LIMIT 1",
          arrayOf(owner, if (group) "group" else "peer", target)).use { it.moveToFirst() }
        val joined = group && NativeIdentityScope.isGroupMember(db, owner, target)
        val status = if (group) null else db.rawQuery("SELECT status, updated_at FROM contacts WHERE identity_id = ? LIMIT 1", arrayOf(target)).use {
          if (it.moveToFirst()) it.getString(0) to it.getLong(1) else "" to 0L
        }
        Triple(blocked, status, joined)
      }
      post {
        if (disposed || token != stateGeneration) return@post
        state.getOrNull()?.let { (blocked, contact, joined) ->
          val footerChanged = profile.optBoolean("blocked") != blocked ||
            (group && joined != profile.optBoolean("joined")) ||
            (contact != null && (contact.first != profile.optString("status") ||
              (contact.first != "requested" && contact.second != profile.optLong("requestAt"))))
          if (!footerChanged) return@post
          profile.put("blocked", blocked)
          if (group) {
            val changed = joined != profile.optBoolean("joined")
            profile.put("joined", joined)
            if (changed) {
              tabPositions.clear()
              if (!joined) {
                val count = entries.size
                entries = emptyList()
                adapter.notifyItemRangeRemoved(0, count)
              }
              load(requestedCategory ?: category)
            }
          }
          if (contact != null) profile.put("hasContact", contact.first.isNotBlank())
          blockAction?.text = if (blocked) "Unblock" else "Block"
          blockAction?.setCompoundDrawables(null, actionIcon("block"), null, null)
          if (contact != null && (contact.first != profile.optString("status") || contact.first != "requested")) {
            profile.put("status", contact.first).put("requestAt", contact.second)
          }
          updateMessageGate(); if (group) renderGroupFooter() else renderPeerFooter()
        }
      }
    }
  }

  override fun onEntering() {
    val source = origin ?: return
    ProfileAvatarMotion.enter(avatar, source)
    content.alpha = 1f
  }

  override fun onRemoved() {
    removeCallbacks(requestExpiry); onCovered(); stateGeneration++
    avatar.animate().cancel(); content.animate().cancel()
    disposed = true; requestGeneration++
    sheet?.dismiss(); sheet = null
    NativeProfileRequests.cancel(key)
  }

  private fun command(action: String, complete: (String?) -> Unit) {
    val peerMutations = setOf("addFriend", "deleteContact", "acceptFriend", "rejectFriend")
    if (action in peerMutations && pendingActions.any { it in peerMutations }) return
    if (!pendingActions.add(action)) return
    if (action in peerMutations) renderPeerFooter()
    if (action == "joinGroup") renderGroupFooter()
    if (action == "block" || action == "unblock") {
      blockAction?.isEnabled = false
      blockAction?.alpha = .55f
    }
    val id = NativeProfileRequests.register(key) { value, error ->
      pendingActions.remove(action)
      if (!disposed && action in peerMutations) renderPeerFooter()
      if (!disposed && action == "joinGroup") renderGroupFooter()
      if (!disposed) {
        if (action == "block" || action == "unblock") {
          blockAction?.isEnabled = true
          blockAction?.alpha = 1f
        }
        if (error != null) Toast.makeText(context, error, Toast.LENGTH_LONG).show()
        else complete(value)
      }
    }
    emitCommand(action, mapOf("requestId" to id, "targetId" to profile.optString("id"),
      "group" to profile.optBoolean("group"), "name" to profile.optString("name"),
      "publicKey" to profile.optString("publicKey"), "encPublicKey" to profile.optString("encPublicKey")))
  }

  private fun updateMessageGate() {
    updateActionVisibility()
    val allowed = !profile.optBoolean("blocked") && ((profile.optBoolean("group") && profile.optBoolean("joined")) || profile.optString("status") == "accepted")
    messageAction?.isEnabled = allowed; messageAction?.alpha = if (allowed) 1f else .4f
    val share = if (profile.optBoolean("group")) profile.optBoolean("joined") else profile.optString("publicKey").isNotBlank()
    shareAction?.isEnabled = share && !preparingShare
    shareAction?.text = if (preparingShare) "Preparing…" else "Share"
    shareAction?.alpha = if (share) 1f else .4f
    shareAction?.contentDescription = if (share) "Share ${if (profile.optBoolean("group")) "group invite" else "contact"}" else if (profile.optBoolean("group")) "Join this group before sharing its invite" else "Contact sharing information is unavailable"
    val search = if (profile.optBoolean("group")) profile.optBoolean("joined") else profile.optString("status") == "accepted" || (profile.optJSONArray("sharedGroups")?.length() ?: 0) > 0
    searchAction?.isEnabled = search; searchAction?.alpha = if (search) 1f else .4f
  }

  private fun showIdentityQr() {
    val snapshot = JSONObject(profile.toString())
    NativeChatSessionStore.execute {
      val result = runCatching { NativeQrEncoder.bitmap(buildShareText(snapshot)) }
      post {
        if (disposed || covered || !isAttachedToWindow) return@post
        result.onSuccess { bitmap ->
          val image = ImageView(context).apply {
            setImageBitmap(bitmap)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.WHITE)
            contentDescription = "Identity QR code"
          }
          val dialog = NativeDialogs.builder(context, colors).setTitle("Identity QR code")
            .setView(LinearLayout(context).apply {
              gravity = Gravity.CENTER
              setPadding(dp(20), dp(12), dp(20), dp(12))
              addView(image, LayoutParams(dp(240), dp(240)))
            }).setPositiveButton("Done", null).create()
          dialog.show(); NativeDialogs.style(dialog, colors)
        }.onFailure { Toast.makeText(context, "Identity QR code is unavailable", Toast.LENGTH_SHORT).show() }
      }
    }
  }

  private fun updateActionVisibility() {
    leaveAction?.visibility = if (profile.optBoolean("joined")) View.VISIBLE else View.GONE
    deleteAction?.visibility = if (profile.optBoolean("hasContact") && profile.optString("status").isNotBlank()) View.VISIBLE else View.GONE
  }

  private fun renderGroupFooter() {
    footer.visibility = View.VISIBLE
    footer.removeAllViews(); removeCallbacks(requestExpiry)
    if (profile.optBoolean("joined")) {
      footer.visibility = View.GONE
    } else {
      val remaining = profile.optLong("requestAt") + 300_000L - System.currentTimeMillis()
      val pending = remaining > 0
      footer.addView(profileActionButton("invite", if (pending) "Join request pending" else "Request to join") {
        command("joinGroup") {
          profile.put("requestAt", System.currentTimeMillis()); renderGroupFooter()
          Toast.makeText(context, "Join request sent", Toast.LENGTH_SHORT).show()
        }
      }.apply { isEnabled = !pending && !profile.optBoolean("blocked") && "joinGroup" !in pendingActions; alpha = if (isEnabled) 1f else .4f }, LayoutParams(-1, dp(56)))
      if (pending) postDelayed(requestExpiry, remaining + 1)
    }
  }

  private fun renderPeerFooter() {
    footer.removeAllViews(); removeCallbacks(requestExpiry)
    footer.visibility = View.VISIBLE
    if (profile.optString("id") == profile.optString("selfId")) { footer.visibility = View.GONE; return }
    val status = profile.optString("status")
    if (status == "incoming") {
      footer.addView(profileActionButton("invite", "Accept request") { command("acceptFriend") {
        profile.put("status", "accepted"); updateMessageGate(); renderPeerFooter()
      } }, LayoutParams(0, dp(56), 1f))
      footer.addView(profileActionButton("block", "Reject request", destructive = true) { command("rejectFriend") {
        profile.put("status", "rejected"); updateMessageGate(); renderPeerFooter()
      } }, LayoutParams(0, dp(56), 1f))
    } else if (status != "accepted") {
      val remaining = profile.optLong("requestAt") + 600_000L - System.currentTimeMillis()
      val pending = status == "requested" && remaining > 0
      footer.addView(profileActionButton("invite", if (pending) "Request pending" else if (status == "requested") "Resend request" else "Add contact") {
        command("addFriend") { profile.put("status", "requested").put("requestAt", System.currentTimeMillis()); renderPeerFooter() }
      }.apply { isEnabled = !pending && !profile.optBoolean("blocked"); alpha = if (isEnabled) 1f else .4f }, LayoutParams(0, dp(56), 1f))
      if (pending) postDelayed(requestExpiry, remaining + 1)
    }
    if (pendingActions.any { it in setOf("addFriend", "deleteContact", "acceptFriend", "rejectFriend") }) {
      for (index in 0 until footer.childCount) footer.getChildAt(index).apply { isEnabled = false; alpha = .4f }
    }
    if (footer.childCount == 0) footer.visibility = View.GONE
  }

  private fun rename() {
    val edit = EditText(context).apply { setSingleLine(); setTextColor(colors.text); hint = "My group nickname"; setText(profile.optString("myGroupNickname")); setSelection(length()) }
    val dialog = NativeDialogs.builder(context, colors).setTitle("My group nickname").setView(edit)
      .setNegativeButton("Cancel", null).setPositiveButton("Save") { _, _ ->
        val nickname = edit.text.toString().trim().take(40)
        if (nickname.isNotEmpty()) {
          val id = NativeProfileRequests.register(key) { _, error ->
            if (!disposed) {
              if (error == null) { profile.put("myGroupNickname", nickname); refreshNicknameLabel?.text = nickname }
              Toast.makeText(context, error ?: "Nickname updated", Toast.LENGTH_SHORT).show()
            }
          }
          emitCommand("rename", mapOf("requestId" to id, "targetId" to profile.optString("id"), "group" to true, "nickname" to nickname))
        }
      }.create()
    dialog.show(); styleAlert(dialog)
  }

  private fun rowDiff(previous: List<JSONObject>, rows: List<JSONObject>) =
    DiffUtil.calculateDiff(object : DiffUtil.Callback() {
      override fun getOldListSize() = previous.size
      override fun getNewListSize() = rows.size
      override fun areItemsTheSame(a: Int, b: Int) = previous[a].optString("id") == rows[b].optString("id")
      override fun areContentsTheSame(a: Int, b: Int) = previous[a].toString() == rows[b].toString()
    })

  private fun load(tab: String) {
    val changedTab = category != tab || content.layoutManager == null
    requestedCategory = tab
    updateTabChrome(tab)
    val generation = ++requestGeneration
    val previous = entries
    val queryProfile = JSONObject(profile.toString())
    NativeChatSessionStore.execute {
      val result = runCatching {
        val rows = if (tab == "members" || tab == "groups") NativeProfileRepository.relations(context, queryProfile, tab)
          else NativeProfileRepository.content(context, queryProfile, tab)
        rows to if (changedTab) null else rowDiff(previous, rows)
      }
      post {
        if (disposed || generation != requestGeneration) return@post
        requestedCategory = null
        result.onSuccess { (rows, diff) ->
          if (changedTab) {
            // Commit the layout and its data together. Never paint an empty intermediate adapter.
            val old = content.layoutManager as? LinearLayoutManager
            var headerPosition: Pair<Int, Int>? = null
            if (old != null) {
              val first = old.findFirstVisibleItemPosition()
              val child = old.findViewByPosition(first)
              if (child != null && first in 0..1) {
                headerPosition = first to (old.getDecoratedTop(child) - content.paddingTop)
              } else if (child != null && first - 2 in entries.indices) {
                tabPositions[category] = entries[first - 2].optString("id") to (old.getDecoratedTop(child) - content.paddingTop)
              }
            }
            content.stopScroll()
            category = tab
            val next = if (tab == "photos") GridLayoutManager(context, 3).apply {
              spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int) = if (position < 2) 3 else 1
              }
            } else LinearLayoutManager(context)
            content.layoutManager = next
            entries = rows
            if (previous.isNotEmpty()) adapter.notifyItemRangeRemoved(0, previous.size)
            if (rows.isNotEmpty()) adapter.notifyItemRangeInserted(0, rows.size)
            val saved = tabPositions[tab]
            if (headerPosition != null) {
              next.scrollToPositionWithOffset(headerPosition.first, headerPosition.second)
            } else if (saved != null) {
              val (id, offset) = saved
              val position = rows.indexOfFirst { it.optString("id") == id }
              next.scrollToPositionWithOffset(if (position >= 0) position + 2 else 1, if (position >= 0) offset else 0)
            } else next.scrollToPositionWithOffset(1, 0)
          } else {
            entries = rows
            diff?.dispatchUpdatesTo(adapter)
          }
        }.onFailure {
          updateTabChrome(category)
          Toast.makeText(context, "Could not load content", Toast.LENGTH_SHORT).show()
        }
      }
    }
  }

  private fun showSearch() {
    sheet?.dismiss()
    val dialog = Dialog(context)
    dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
    val body = LinearLayout(context).apply { orientation = VERTICAL; setBackgroundColor(colors.background) }
    body.addView(toolbar("Search", { dialog.dismiss() }))
    val input = EditText(context).apply {
      hint = "Search messages"; setSingleLine()
      styleSearchField(colors.text, colors.textSecondary, colors.backgroundSelected)
    }
    body.addView(input, LayoutParams(-1, dp(48)).apply { setMargins(dp(12), 0, dp(12), dp(4)) })
    var searchRows = emptyList<JSONObject>()
    val results = RecyclerView(context).apply { layoutManager = LinearLayoutManager(context); itemAnimator = null }
    val resultAdapter = object : RecyclerView.Adapter<SearchHolder>() {
      override fun getItemCount() = searchRows.size
      override fun onCreateViewHolder(parent: ViewGroup, type: Int): SearchHolder {
        val text = label("", 14f).apply {
          maxLines = 3; ellipsize = android.text.TextUtils.TruncateAt.END
          setPadding(dp(16), dp(8), dp(16), dp(8))
          layoutParams = RecyclerView.LayoutParams(-1, dp(80))
        }
        return SearchHolder(text)
      }
      override fun onBindViewHolder(holder: SearchHolder, position: Int) {
        val row = searchRows[position]
        holder.text.text = row.optString("text")
        holder.text.setOnClickListener { dialog.dismiss(); locate(row.optString("id")) }
      }
    }
    results.adapter = resultAdapter
    body.addView(results, LayoutParams(-1, 0, 1f))
    val searchProfile = JSONObject(profile.toString())
    var queryGeneration = 0
    var pending: Runnable? = null
    input.addTextChangedListener(object : TextWatcher {
      override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
      override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
        pending?.let(input::removeCallbacks)
        val token = ++queryGeneration
        val query = s?.toString()?.trim().orEmpty()
        if (query.isEmpty()) {
          val count = searchRows.size
          searchRows = emptyList()
          if (count > 0) resultAdapter.notifyItemRangeRemoved(0, count)
          return
        }
        val previous = searchRows
        pending = Runnable {
          NativeChatSessionStore.execute {
            val rows = runCatching { NativeProfileRepository.content(context, searchProfile, "search", query) }.getOrDefault(emptyList())
            val diff = rowDiff(previous, rows)
            input.post {
              if (disposed || token != queryGeneration || !dialog.isShowing) return@post
              searchRows = rows
              diff.dispatchUpdatesTo(resultAdapter)
            }
          }
        }.also { input.postDelayed(it, 180L) }
      }
      override fun afterTextChanged(s: Editable?) {}
    })
    dialog.setContentView(body)
    dialog.setOnDismissListener { queryGeneration++; pending?.let(input::removeCallbacks); if (sheet === dialog) sheet = null }
    dialog.window?.setBackgroundDrawable(GradientDrawable().apply { setColor(this@NativeProfilePage.colors.background); cornerRadius = dp(20).toFloat() })
    dialog.window?.setGravity(Gravity.BOTTOM)
    dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    dialog.show()
    dialog.window?.setLayout(-1, (resources.displayMetrics.heightPixels * .618f).toInt())
    sheet = dialog
  }

  private class SearchHolder(val text: TextView) : RecyclerView.ViewHolder(text)

  private inner class ContentAdapter : RecyclerView.Adapter<ContentHolder>() {
    init { setHasStableIds(true) }
    override fun getItemId(position: Int): Long {
      var hash = -3750763034362895579L
      entries[position].optString("id").forEach { hash = (hash xor it.code.toLong()) * 1099511628211L }
      return hash
    }
    override fun getItemCount() = entries.size
    override fun onCreateViewHolder(parent: ViewGroup, type: Int) = ContentHolder()
    override fun onBindViewHolder(holder: ContentHolder, position: Int) = holder.bind(entries[position])
    override fun onViewRecycled(holder: ContentHolder) { holder.token++ }
  }

  private inner class ContentHolder : RecyclerView.ViewHolder(LinearLayout(context)) {
    private val root = itemView as LinearLayout
    private val photo = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
    private val avatarImage = ImageView(context).apply {
      scaleType = ImageView.ScaleType.CENTER_CROP
      clipToOutline = true
      outlineProvider = object : android.view.ViewOutlineProvider() {
        override fun getOutline(view: View, outline: android.graphics.Outline) { outline.setOval(0, 0, view.width, view.height) }
      }
    }
    private val groupAvatar = TextView(context).apply { gravity = Gravity.CENTER; textSize = 16f }
    private val entityBadge = NativeEntityBadge(resources.displayMetrics.density)
    private val avatar = NativeConversationHeaderViews.avatarSlot(context, entityBadge, avatarImage, groupAvatar)
    private val title = label("", 14f)
    var token = 0
    private var member: JSONObject? = null
    private var lastOnline: Boolean? = null
    fun updatePresence() {
      val row = member ?: return
      val id = row.optString("id")
      val wifi = expo.modules.lantransport.LanWifiNetwork.isLanWifiAvailable(context)
      val online = if (row.has("type")) expo.modules.lantransport.NativeLanTransportDispatch.isGroupChannelOnline(
        row.optString("type"), row.optString("boundLanHint").takeUnless { it.isBlank() || it == "null" })
      else wifi && (id == profile.optString("selfId") ||
        expo.modules.lantransport.NativeDiscoverySnapshot.isPeerOrPublicKeyRecentlyLive(
          id, row.optString("publicKey"), System.currentTimeMillis(), 5_000L, 8_000L))
      if (lastOnline == online) return
      lastOnline = online
      entityBadge.update(if (row.has("type")) "group" else "p2p", online, colors.background)
      title.contentDescription = row.optString("name") + if (online) ", Online" else ", Offline"
    }
    private var boundUri: String? = null
    private var boundMime = ""
    init {
      root.gravity = Gravity.CENTER_VERTICAL
      root.setPadding(dp(12), dp(6), dp(12), dp(6))
      root.addView(avatar, LayoutParams(NativeConversationHeaderViews.slotWidth(context), NativeConversationHeaderViews.height(context)).apply { marginEnd = dp(4) })
      root.addView(photo, LayoutParams(dp(52), dp(52)).apply { rightMargin = dp(12) })
      root.addView(title, LayoutParams(0, -2, 1f))
    }
    fun bind(row: JSONObject) {
      val generation = ++token
      val photos = category == "photos"
      val directory = category == "groups" || category == "members"
      val group = category == "groups"
      member = if (directory) row else null
      lastOnline = null
      if (member != null) updatePresence() else title.contentDescription = null
      root.orientation = if (photos) VERTICAL else HORIZONTAL
      root.layoutParams = (if (photos) GridLayoutManager.LayoutParams(-1, resources.displayMetrics.widthPixels / 3)
        else RecyclerView.LayoutParams(-1, dp(72))).apply {
        if (!photos) setMargins(dp(12), dp(4), dp(12), dp(4))
      }
      root.setPadding(if (photos) dp(1) else dp(12), if (photos) dp(1) else dp(8),
        if (photos) dp(1) else dp(12), if (photos) dp(1) else dp(8))
      photo.visibility = if (photos || row.optString("mime").startsWith("image/") || row.optString("mime").startsWith("video/")) View.VISIBLE else View.GONE
      avatar.visibility = if (directory) View.VISIBLE else View.GONE
      avatarImage.visibility = if (group) View.GONE else View.VISIBLE
      groupAvatar.visibility = if (group) View.VISIBLE else View.GONE
      if (directory) {
        if (group) {
          groupAvatar.text = row.optString("name").trim().take(2).uppercase()
          groupAvatar.setTextColor(NativeUiStyle.onFill(colors.tint))
          groupAvatar.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(this@NativeProfilePage.colors.tint) }
        } else avatarImage.setImageBitmap(AvatarBitmapCache.get(resources, row.optInt("avatarId", 1)))
      }
      photo.layoutParams = LayoutParams(if (photos) -1 else dp(52), if (photos) -1 else dp(52))
      title.visibility = if (photos) View.GONE else View.VISIBLE
      title.text = row.optString("name", row.optString("text"))
      title.setTextColor(colors.text)
      root.background = if (photos) null else actionSurface(
        if (directory) colors.backgroundSelected else colors.composerBackground, colors.tint, dp(14))
      val uri = row.optString("uri").takeIf { it.isNotBlank() && it != "null" }
      val mime = row.optString("mime")
      if (uri != boundUri || mime != boundMime) photo.setImageDrawable(null)
      boundUri = uri; boundMime = mime
      if (uri != null && photo.visibility == View.VISIBLE) {
        val callback: (android.graphics.Bitmap?, Boolean) -> Unit = { bitmap, _ ->
          if (generation == token && bitmap != null) photo.setImageBitmap(bitmap)
        }
        if (row.optString("mime").startsWith("video/")) MediaBitmapLoader.requestVideoFrame(context, uri, null, uri, callback)
        else MediaBitmapLoader.request(context, uri, false, callback)
      }
      root.setOnClickListener {
        if (requestedCategory != null && requestedCategory != category) return@setOnClickListener
        when (category) {
          "members" -> openPeer(row)
          "groups" -> command("groupProfile:${row.optString("id")}") {}
          else -> if (uri == null) Toast.makeText(context, "File is not available locally yet", Toast.LENGTH_SHORT).show() else openMedia(row)
        }
      }
    }
  }

  private fun toolbar(title: String, close: () -> Unit): View = LinearLayout(context).apply {
    gravity = Gravity.CENTER_VERTICAL
    addView(ImageView(context).apply {
      scaleType = ImageView.ScaleType.CENTER
      setImageDrawable(ProfileActionIconDrawable("back", colors.text, dp(24)))
      contentDescription = "Back"
      background = actionSurface(Color.TRANSPARENT, colors.tint, dp(24))
      isFocusable = true
      setOnClickListener { close() }
    }, LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(6) })
    addView(label(title, NativeUiStyle.TITLE).apply { setTypeface(null, android.graphics.Typeface.BOLD) }, LayoutParams(0, dp(52), 1f))
  }
  private fun label(value: String, size: Float) = TextView(context).apply {
    text = value; textSize = size; setTextColor(colors.text); gravity = Gravity.CENTER_VERTICAL
  }
  private fun actionTile(value: String, icon: String, destructive: Boolean = false, action: () -> Unit) = label(value, 11f).apply {
    val fill = when {
      destructive -> NativeUiStyle.controlFill(colors.dangerSurface, colors.danger)
      else -> NativeUiStyle.raisedSurface(colors.background, .38f)
    }
    val ink = NativeUiStyle.textOn(if (destructive) colors.danger else colors.text, fill)
    gravity = Gravity.CENTER
    setTextColor(ink)
    setTypeface(typeface, android.graphics.Typeface.BOLD)
    compoundDrawablePadding = dp(3)
    setCompoundDrawables(null, ProfileActionIconDrawable(icon, ink, dp(22)), null, null)
    centerVerticalIconLabel()
    background = actionSurface(fill, ink, dp(22))
    isClickable = true; isFocusable = true
    setOnClickListener { action() }
  }
  private fun profileActionButton(icon: String, value: String, destructive: Boolean = false, action: () -> Unit) = LinearLayout(context).apply {
    val fill = if (destructive) NativeUiStyle.controlFill(colors.dangerSurface, colors.danger)
      else NativeUiStyle.raisedSurface(colors.background, .38f)
    val ink = NativeUiStyle.textOn(if (destructive) colors.danger else colors.text, fill)
    orientation = VERTICAL
    gravity = Gravity.CENTER
    setPadding(dp(6), 0, dp(6), 0)
    background = actionSurface(fill, ink, dp(22))
    isClickable = true; isFocusable = true
    addView(ImageView(context).apply {
      setImageDrawable(ProfileActionIconDrawable(icon, ink, dp(20)))
      contentDescription = null
    }, LayoutParams(dp(22), dp(22)))
    addView(TextView(context).apply {
      text = value; textSize = 11f
      setTextColor(ink)
      gravity = Gravity.CENTER
      includeFontPadding = false
      maxLines = 1
      ellipsize = android.text.TextUtils.TruncateAt.END
    }, LayoutParams(-1, -2).apply { topMargin = dp(3) })
    setOnClickListener { action() }
  }
  private fun actionIcon(name: String) = ProfileActionIconDrawable(
    name, colors.tint, dp(22),
  )
  private fun updateTabChrome(selected: String) {
    tabButtons.forEach { (key, buttons) -> buttons.forEach { tab ->
      val active = key == selected
      if (tab.background != null && tab.isSelected == active) return@forEach
      tab.isSelected = active
      val activeFill = androidx.core.graphics.ColorUtils.blendARGB(colors.background, colors.tint, .23f)
      val foreground = if (active) NativeUiStyle.textOn(colors.tint, activeFill)
        else NativeUiStyle.textOn(colors.textSecondary, NativeUiStyle.raisedSurface(colors.background, .38f))
      val icon = when (key) { "members", "groups" -> "members"; "photos" -> "photo"; "media" -> "media"; else -> "files" }
      tab.setTextColor(foreground)
      val glyph = ProfileActionIconDrawable(icon, foreground, dp(18))
      tab.text = key.replaceFirstChar { it.uppercase() }
      tab.setCompoundDrawables(null, glyph, null, null)
      tab.centerVerticalIconLabel()
      tab.setTypeface(null, if (active) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
      val fill = if (active) activeFill else NativeUiStyle.raisedSurface(colors.background, .38f)
      tab.background = actionSurface(fill, foreground, dp(22))
    } }
  }
  private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
    cornerRadius = dp(radius).toFloat()
    setColor(color)
  }
  private fun themedAlert(title: String, body: String, action: () -> Unit) {
    val dialog = NativeDialogs.builder(context, colors).setTitle(title).setMessage(body)
      .setNegativeButton("Cancel", null).setPositiveButton("Confirm") { _, _ -> action() }.create()
    dialog.show(); NativeDialogs.style(dialog, colors, destructive = title in setOf("Block?", "Leave group?", "Delete contact?"))
  }
  private fun styleAlert(dialog: android.app.AlertDialog) = NativeDialogs.style(dialog, colors)
  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
