package expo.modules.chatthread

import android.animation.ValueAnimator
import org.telegram.ui.recyclerview.ChatListItemAnimator
import org.telegram.ui.Components.ChatActivityEnterView
import org.telegram.ui.Components.ComposerSendState
import org.telegram.ui.ChatActivityViewport
import org.telegram.ui.PhotoViewer
import org.telegram.ui.ChatPosition
import android.Manifest
import android.app.Activity
import android.app.Dialog
import org.telegram.ui.Components.GalleryAsset
import android.content.Context
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.telegram.ui.Components.ChatAttachAlertGallery
import android.provider.Settings
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.InputType
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.ViewParent
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import org.json.JSONObject
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.HorizontalScrollView
import android.widget.PopupWindow
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import org.telegram.ui.Components.PhotoViewerVideo
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.core.view.ViewCompat
import androidx.core.view.doOnPreDraw
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.io.File
import java.util.concurrent.Executors
import expo.modules.lantransport.NativeDiscoverySnapshot
import expo.modules.lantransport.LanFileIntents

/**
 * Native chat thread for New Chats lab:
 * RecyclerView + native bubbles + composer, IME via ADJUST_NOTHING + viewport resize.
 */
class NativeChatThreadView(context: Context) : FrameLayout(context) {
  var hostActivity: Activity? = null
  var hostWindow: android.view.Window? = null
  var eventSink: (String, Map<String, Any?>) -> Unit = { _, _ -> }
  var permissionRequester: ((Array<String>, () -> Unit) -> Unit)? = null
  val colors = ThreadColors()
  private var replyToJson: String? = null
  private var chatOwnerEpoch = 0L
  private var selectionDialog: android.app.AlertDialog? = null
  private val textHandoffs = mutableSetOf<TelegramTextMessageHandoff>()
  private val pendingOrigins = linkedMapOf<String, TelegramTextMessageHandoff.Origin>()
  private val chatList = org.telegram.ui.ChatListController(context)
  private val messageAnimator = chatList.animator

  private fun onSend(draft: ComposerSendState.Draft, origin: TelegramTextMessageHandoff.Origin?) {
    val text = draft.text
    val payload = mapOf("text" to text)
    val epoch = chatOwnerEpoch
    val config = sessionConfiguration()
    val conversationId = config?.optString("conversationId")?.takeIf { it.isNotBlank() }
    if (text.isEmpty() || conversationId == null) {
      eventSink("onSend", payload)
      return
    }
    val expectedOwner = config.optString("selfIdentityId").takeIf { it.isNotBlank() }
    val outgoingId = if (origin != null &&
      (conversationId.startsWith("group:") || conversationId.startsWith("p2p:"))) {
      java.util.UUID.randomUUID().toString().replace("-", "").also { id ->
        pendingOrigins.entries.removeAll { SystemClock.uptimeMillis() - it.value.capturedAt > 1500L }
        pendingOrigins[id] = origin
      }
    } else null
    Log.i("LLCHAT_SEND", "submit conv=${conversationId.take(10)} chars=${text.length} ownerBound=${expectedOwner != null}")
    val reply = draft.reply
    fun stillOwner(): Boolean {
      if (epoch != chatOwnerEpoch) return false
      val active = sessionConfiguration() ?: return false
      return active.optString("conversationId") == conversationId &&
        active.optString("selfIdentityId").takeIf { it.isNotBlank() } == expectedOwner
    }
    val complete: (String?, Throwable?) -> Unit = complete@{ messageId, error ->
      if (!stillOwner()) return@complete
      if (error == null && !messageId.isNullOrBlank()) {
        pinNativeOutgoingMessage(messageId)
        inputShell.committed(draft, messageId, adapter.indexOfId(messageId) >= 0)
        eventSink("onNativeSendCommitted", mapOf("messageId" to messageId))
      } else {
        outgoingId?.let(pendingOrigins::remove)
        origin?.let { inputShell.releaseVisualSend(it.layout) }
        Log.e("LLCHAT_SEND", "native commit failed conv=${conversationId.take(10)}", error)
        // Restore the draft and its reply strip locally. Sending an Android
        // native-session message must not round-trip composer state through RN.
        input.post {
          if (!stillOwner()) return@post
          if (!inputShell.restore(draft, replyToJson != null || replyPreviewLocal != null)) return@post
          replyToJson = draft.reply
          draft.preview?.let { setReplyPreview(it, force = true) }
          updateSendEnabled()
          requestComposerFocus(showIme = true)
        }
        eventSink("onNativeSendError", mapOf(
          "message" to (error?.message ?: "Message could not be sent"),
        ))
      }
    }
    when {
      conversationId.startsWith("group:") -> NativeChatMutations.sendGroupTextFromNativeSessionForOwner(
        context.applicationContext, expectedOwner, conversationId, text, reply, complete, outgoingId,
      )
      conversationId.startsWith("p2p:") -> NativeChatMutations.sendP2pTextFromNativeSessionForOwner(
        context.applicationContext, expectedOwner, conversationId, text, reply, complete, outgoingId,
      )
      else -> eventSink("onSend", payload)
    }
  }
  private fun cancelTextHandoffs() {
    pendingOrigins.clear()
    textHandoffs.toList().forEach { it.cancel() }
    textHandoffs.clear()
  }

  private fun beginTextHandoffs(): List<TelegramTextMessageHandoff> {
    val flights = mutableListOf<TelegramTextMessageHandoff>()
    val iterator = pendingOrigins.iterator()
    while (iterator.hasNext()) {
      val (id, origin) = iterator.next()
      val position = adapter.indexOfMessageId(id)
      if (SystemClock.uptimeMillis() - origin.capturedAt > 1500L) {
        iterator.remove()
        inputShell.releaseVisualSend(origin.layout)
        continue
      }
      if (position < 0) continue
      val cell = recycler.findViewHolderForAdapterPosition(position)?.itemView as? CanvasTextMessageCell ?: continue
      iterator.remove()
      inputShell.releaseVisualSend(origin.layout)
      if (cell.hasDrawnMessageSince(id, origin.capturedAt)) continue
      val flight = TelegramTextMessageHandoff(this, cell, id, origin, recycler) { textHandoffs.remove(it) }
      if (flight.start()) {
        textHandoffs.add(flight)
        flights.add(flight)
      }
    }
    return flights
  }

  private fun onHeaderBack(payload: Map<String, Any?>) = eventSink("onHeaderBack", payload)
  private fun onHeaderProfile(payload: Map<String, Any?>) = eventSink("onHeaderProfile", payload)
  private fun onHeaderMenu(payload: Map<String, Any?>) = eventSink("onHeaderMenu", payload)
  private fun onAttach(payload: Map<String, Any?>) {
    val enriched = if (payload.containsKey("replyToJson")) payload else payload +
      (currentReplyToJson()?.let { mapOf("replyToJson" to it) } ?: emptyMap())
    eventSink("onAttach", enriched)
  }
  private fun onLongPress(payload: Map<String, Any?>) = eventSink("onLongPress", payload)
  private fun onImagePress(payload: Map<String, Any?>) = eventSink("onImagePress", payload)
  private fun onQuotePress(payload: Map<String, Any?>) = eventSink("onQuotePress", payload)
  private fun onAvatarPress(payload: Map<String, Any?>) = eventSink("onAvatarPress", payload)
  private fun onClearReply(payload: Map<String, Any?>) {
    replyToJson = null
    eventSink("onClearReply", payload)
  }
  private fun onStartReached(payload: Map<String, Any?>) = eventSink("onStartReached", payload)
  private fun onInitialLayoutReady(payload: Map<String, Any?>) = eventSink("onInitialLayoutReady", payload)
  private fun onUnreadJump(payload: Map<String, Any?>) = eventSink("onUnreadJump", payload)
  private fun onAtBottomChange(payload: Map<String, Any?>) = eventSink("onAtBottomChange", payload)
  private fun onNativeSessionError(payload: Map<String, Any?>) = eventSink("onNativeSessionError", payload)
  private var transitionReady = false
  private var initialLayoutReadySent = false
  private var initialLayoutListener: ViewTreeObserver.OnPreDrawListener? = null
  val presentationReady: Boolean get() = initialLayoutReadySent
  private var openingLayoutGeneration = 0
  private var reopenRetainedSurface = false

  /** A retained view must resolve the new opening snapshot before its next reveal. */
  internal fun retireForReuse() {
    nativeSessionGeneration++
    nativeSessionLoading = false
    eventSink = { _, _ -> }
    permissionRequester = null
    nativeLocateAfterReady = null
    nativeTailAfterReady = false
    sharedAttachmentPanel.dismiss(animated = false)
  }

  internal fun prepareRetainedPresentation() {
    // A root exit animates this view. A nested entry animates its parent.
    // Restore both properties before either host stages the next opening.
    alpha = 1f
    translationX = 0f
    openingLayoutGeneration++
    initialLayoutReadySent = false
    cancelInitialLayoutListener()
    transitionReady = false
    reopenRetainedSurface = true
  }


  private val threadLayout = LinearLayout(context).apply {
    orientation = LinearLayout.VERTICAL
    layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
  }

  private val headerEntityBadge = NativeEntityBadge(resources.displayMetrics.density, 16)
  private val headerAvatar = ImageView(context).apply {
    scaleType = ImageView.ScaleType.CENTER_CROP
    clipToOutline = true
    outlineProvider = object : android.view.ViewOutlineProvider() {
      override fun getOutline(view: View, outline: android.graphics.Outline) {
        outline.setOval(0, 0, view.width, view.height)
      }
    }
  }
  private val groupAvatar = TextView(context).apply {
    gravity = Gravity.CENTER
    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
    paint.isFakeBoldText = true
    visibility = View.GONE
    background = GradientDrawable().apply { shape = GradientDrawable.OVAL }
  }
  private val headerTitleView = TextView(context).apply {
    maxLines = 1
    ellipsize = android.text.TextUtils.TruncateAt.END
    setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
    paint.isFakeBoldText = true
  }
  private val headerSubtitleView = TextView(context).apply {
    maxLines = 1
    ellipsize = android.text.TextUtils.TruncateAt.END
    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
  }
  private val friendWarning = TextView(context).apply {
    visibility = View.GONE
    setPadding(dp(14), dp(8), dp(14), dp(8))
    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
    text = "Not friends — sending may fail until you add them"
  }
  private val nativeHeader = LinearLayout(context).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, NativeConversationHeaderViews.height(context)).apply {
      marginStart = dp(10); marginEnd = dp(10); topMargin = dp(4); bottomMargin = dp(2)
    }
    clipChildren = false
    clipToPadding = false
    val back = NativeConversationHeaderViews.back(context, colors.text) { onHeaderBack(mapOf<String, Any>()) }
    addView(back, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(6) })
    val avatarSlot = NativeConversationHeaderViews.avatarSlot(context, headerEntityBadge, headerAvatar, groupAvatar)
    val titleContent = LinearLayout(context).apply {
      orientation = LinearLayout.VERTICAL
      gravity = Gravity.CENTER_VERTICAL
      addView(headerTitleView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
      addView(headerSubtitleView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
    val titleTarget = LinearLayout(context).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      isClickable = true
      isFocusable = true
      addView(avatarSlot, LinearLayout.LayoutParams(NativeConversationHeaderViews.slotWidth(context), -1).apply { marginEnd = dp(4) })
      addView(titleContent, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
      setOnClickListener {
        val p = IntArray(2); avatarSlot.getLocationOnScreen(p)
        val d = resources.displayMetrics.density.coerceAtLeast(1f)
        onHeaderProfile(mapOf("x" to p[0] / d, "y" to p[1] / d, "width" to avatarSlot.width / d,
          "height" to avatarSlot.height / d, "avatarId" to headerAvatarId))
      }
    }
    addView(titleTarget, LinearLayout.LayoutParams(0, -1, 1f).apply { marginEnd = dp(6) })
    val menu = android.widget.ImageView(context).apply {
      scaleType = android.widget.ImageView.ScaleType.CENTER
      contentDescription = "Chat menu"
      setImageDrawable(ProfileActionIconDrawable("more", colors.text, dp(24)))
      isClickable = true
      isFocusable = true
      setOnClickListener { view ->
        val popup = android.widget.PopupMenu(context, view, Gravity.END)
        val actions = if (groupMode) listOf(
          "search" to "Search messages", "clear" to "Clear chat history",
          "members" to "Members", "qr" to "QR", "invite" to "Invite",
          "share" to "Share", "leave" to "Leave group"
        ) else listOf("search" to "Search messages", "clear" to "Clear chat history")
        actions.forEachIndexed { index, (_, label) -> popup.menu.add(0, index + 1, index, label) }
        popup.setOnMenuItemClickListener { item ->
          actions.getOrNull(item.itemId - 1)?.let { (key, _) ->
            onHeaderMenu(mapOf("action" to key))
          }
          true
        }
        popup.show()
      }
    }
    addView(menu, LinearLayout.LayoutParams(dp(48), dp(48)))
  }
  private var headerAvatarId = 1

  private val recycler =
    object : RecyclerView(context) {
      private var allowEdgeBack = false

      override fun onInterceptTouchEvent(event: android.view.MotionEvent): Boolean {
        if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
          tailGestureGeneration++
          cancelTextHandoffs()
          allowEdgeBack = event.x <= maxOf(dp(24), android.view.ViewConfiguration.get(context).scaledEdgeSlop)
          cancelTailMotion()
          // A tap on message-space dismisses the attachment tray without
          // unexpectedly summoning the keyboard.
          if (attachmentPanelVisible) closeAttachmentPanel(showIme = false)
        }
        val intercepted = super.onInterceptTouchEvent(event)
        if (intercepted) requestDisallowInterceptTouchEvent(true)
        return intercepted
      }

      override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        when (event.actionMasked) {
          android.view.MotionEvent.ACTION_DOWN -> {
            // A physical gesture always wins over a programmatic far-tail seek.
            cancelTailMotion()
            if (!allowEdgeBack) requestDisallowInterceptTouchEvent(true)
          }
          android.view.MotionEvent.ACTION_MOVE -> if (!allowEdgeBack) requestDisallowInterceptTouchEvent(true)
          android.view.MotionEvent.ACTION_UP,
          android.view.MotionEvent.ACTION_CANCEL -> requestDisallowInterceptTouchEvent(false)
        }
        return super.onTouchEvent(event)
      }

      override fun onDetachedFromWindow() {
        // Null animator BEFORE super — a DefaultItemAnimator.endAnimations() during
        // detach recycles still-attached holders and crashes RN surface clear
        // ("Scrapped or attached views may not be recycled").
        itemAnimator = null
        super.onDetachedFromWindow()
      }
    }.apply {
      layoutParams =
        FrameLayout.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT,
          ViewGroup.LayoutParams.MATCH_PARENT,
        )
      overScrollMode = OVER_SCROLL_NEVER
      // Additions are measured as one batch before draw. Predictive item
      // animations would add a second displacement to the same holders.
      itemAnimator = messageAnimator
      // A compact chat window usually has <20 visible/recent cells. Retaining
      // them avoids a measure/decode churn when the user slightly scrolls up and
      // back down during a send or IME transition.
      setItemViewCacheSize(24)
      // Message cells must disappear at the list viewport's top edge, not
      // paint through the separate Chat header into the system status area.
      clipToPadding = true
      clipChildren = true
    }

  private val layoutManager = chatList.layout

  /** The header-to-message gap belongs to the viewport, not the moving sheet. */
  private val recyclerViewport = object : FrameLayout(context) {
    override fun dispatchDraw(canvas: Canvas) {
      val checkpoint = canvas.save()
      // The sheet's own padded edge moves during IME animation. Keep the same
      // top clipping edge both then and after the final viewport layout.
      canvas.clipRect(0, dp(8), width, height)
      super.dispatchDraw(canvas)
      canvas.restoreToCount(checkpoint)
    }
  }.apply {
    layoutParams =
      LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        0,
        1f,
      )
    clipChildren = true
    clipToPadding = true
  }

  /** Moving sheet: messages, inline video, and floating overlays travel together. */
  private val recyclerHost = FrameLayout(context).apply {
    layoutParams = FrameLayout.LayoutParams(
      ViewGroup.LayoutParams.MATCH_PARENT,
      ViewGroup.LayoutParams.MATCH_PARENT,
    )
    clipChildren = true
    clipToPadding = true
  }
  private val loadingBubbles = ChatLoadingBubblesView(context).apply {
    visibility = View.GONE
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
  }

  /** Chats-parity "{n} unread ↓" chip floating bottom-end above the composer. */
  private var unreadChipShown = false
  private var lastUnreadChipTrace = ""
  private val unreadChip = TextView(context).apply {
    visibility = View.GONE
    isClickable = true
    isFocusable = true
    gravity = Gravity.CENTER_VERTICAL
    minHeight = dp(48)
    setPadding(dp(14), dp(5), dp(14), dp(5))
    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
    paint.isFakeBoldText = true
    layoutParams =
      FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
        Gravity.END or Gravity.BOTTOM,
      ).apply {
        marginEnd = dp(8)
        bottomMargin = dp(6)
      }
  }

  private val statusLabel = TextView(context).apply {
    visibility = View.GONE
    gravity = Gravity.CENTER
    textAlignment = View.TEXT_ALIGNMENT_CENTER
    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
    setPadding(dp(24), dp(16), dp(24), dp(16))
    isClickable = false
    isFocusable = false
    layoutParams =
      FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
        Gravity.CENTER,
      )
  }

  private val adapter: MessageAdapter = MessageAdapter(
    colors,
    onLongPress = { id, action, x, y, width, height ->
      Log.i(TAG, "longPress id=${id.take(8)} action=$action")
      if (action == "open") {
        showNativeActionMenu(id, x, y, width, height)
      } else {
        hideNativeActionMenu()
        onLongPress(
          mapOf(
            "id" to id,
            "action" to action,
            "x" to x,
            "y" to y,
            "width" to width,
            "height" to height,
          ),
        )
      }
    },
    onImagePress = { id, uri, x, y, width, height ->
      showImageViewer(id, uri, mediaTitle(id))
      val density = resources.displayMetrics.density.coerceAtLeast(1f)
      Log.i(TAG, "imagePress id=${id.take(8)} density=$density")
      onImagePress(
        mapOf(
          "id" to id,
          "uri" to uri,
          "x" to (x / density),
          "y" to (y / density),
          "width" to (width / density),
          "height" to (height / density),
          "nativeHandled" to true,
        ),
      )
    },
    onFilePress = { id, uri, mime, fileName, isVideo ->
      Log.i(TAG, "filePress id=${id.take(8)}")
      if (isVideo) {
        showVideoPlayer(id, uri, fileName ?: "Video", mime)
      } else if (mime?.startsWith("audio/", ignoreCase = true) == true) {
        showAudioPlayer(uri, fileName ?: "Audio")
      } else {
        showGenericFileDialog(id, uri, mime, fileName ?: "file")
      }
    },
    onAvatarPress = { tap ->
      val density = resources.displayMetrics.density.coerceAtLeast(1f)
      onAvatarPress(mapOf("identityId" to tap.identityId, "messageId" to tap.messageId, "avatarId" to tap.avatarId,
        "x" to tap.rect.left / density, "y" to tap.rect.top / density,
        "width" to tap.rect.width() / density, "height" to tap.rect.height() / density))
    },
    onQuotePress = { targetId ->
      scrollToQuotedMessage(targetId)
    },
  ).also { it.groupMode = false }

  private fun scrollToQuotedMessage(targetId: String) {
    chatViewport.cancel()
    chatViewport.position.interrupt()
    scrollTargetArmed = false
    cancelTailMotion()
    val position = adapter.indexOfSourceMessageId(targetId)
    if (position >= 0) {
      // Keep this native when the cited row is loaded: no RN round-trip and no
      // focus/IME change, just a short, predictable jump to the source row.
      recycler.stopScroll()
      layoutManager.scrollToPositionWithOffset(position, quoteAnchorOffset())
      adapter.highlightMessage(targetId, recycler)
    } else {
      adapter.highlightMessage(targetId, recycler)
      val config = sessionConfiguration()
      if (config == null) {
        Log.i(TAG, "quotePress target-not-loaded=${targetId.take(8)} fallback=js")
        onQuotePress(mapOf("messageId" to targetId))
        return
      }
      val generation = nativeSessionGeneration
      val conversationId = config.optString("conversationId")
      config.put("targetMessageId", targetId)
        .put("windowSize", 24)
      Log.i(TAG, "quotePress target-not-loaded=${targetId.take(8)} source=native")
      NativeChatSessionStore.execute {
        val snapshot = runCatching { NativeChatSessionStore.load(context, config) }
        post {
          if (generation != nativeSessionGeneration || sessionConfiguration()?.optString("conversationId") != conversationId) return@post
          val loadedTarget = snapshot.getOrNull()?.messages?.any { it.id == targetId || it.sourceMessageId == targetId } == true
          if (!loadedTarget) {
            Log.w(TAG, "quotePress target-missing=${targetId.take(8)}")
            onQuotePress(mapOf("messageId" to targetId))
            return@post
          }
          val messages = snapshot.getOrThrow().messages
          lastScrollTargetId = null
          lastScrollAlign = "\u0000"
          setScrollToMessageId(targetId)
          setScrollAlign("quote")
          setMessagesFromNativeSession(messages)
        }
      }
    }
  }

  /**
   * Place the quoted row at the golden-section reading point. The visible chat
   * height ends at the composer's current screen position, including IME lift.
   */
  private fun quoteAnchorOffset(): Int {
    val visibleChatHeight =
      composerShell.top.coerceIn(dp(120), height.coerceAtLeast(dp(120)))
    val targetTopOnScreen = (visibleChatHeight * 0.382f).toInt()
    // LinearLayoutManager measures the offset from startAfterPadding.
    return (targetTopOnScreen - recycler.paddingTop).coerceAtLeast(0)
  }

  /**
   * A single fullscreen native player avoids a PlayerView per Recycler row (which
   * leaks decoders during fast scroll) while keeping local group videos in-app.
   */
  private var videoDialog: Dialog? = null
  private var videoPlayer: ExoPlayer? = null
  private var audioDialog: Dialog? = null
  private var audioPlayer: ExoPlayer? = null
  private var fileDialog: Dialog? = null
  private var imageDialog: Dialog? = null
  private var imageOpenGeneration = 0
  /** Back (including gesture back) and × share one, non-reentrant hero close. */
  private open class MediaPreviewDialog(context: Context, theme: Int = android.R.style.Theme_Black_NoTitleBar_Fullscreen) :
    Dialog(context, theme) {
    var onRequestClose: (() -> Unit)? = null
    private var closing = false
    val isClosing: Boolean get() = closing
    fun resetClosing() { closing = false }
    private var backCallback: OnBackInvokedCallback? = null

    fun requestAnimatedClose() {
      if (closing || !isShowing) return
      closing = true
      onRequestClose?.invoke() ?: dismiss()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() = requestAnimatedClose()

    override fun onStart() {
      super.onStart()
      if (Build.VERSION.SDK_INT >= 33) {
        val callback = OnBackInvokedCallback { requestAnimatedClose() }
        backCallback = callback
        onBackInvokedDispatcher.registerOnBackInvokedCallback(
          OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback,
        )
      }
    }

    override fun onStop() {
      if (Build.VERSION.SDK_INT >= 33) {
        backCallback?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
        backCallback = null
      }
      super.onStop()
    }
  }
  /** Status/nav heights locked while immersive media is open (hidden status reports 0). */
  private var mediaLockedStatusInset = 0
  private var mediaLockedNavInset = 0
  private var activeVideoUri: String? = null
  private var resumeVideoOnFocus = false
  private val videoPositionsMs = LinkedHashMap<String, Long>()
  private var inlineVideoView: PlayerView? = null
  private var inlineVideoPlayer: ExoPlayer? = null
  private var inlineVideoMessageId: String? = null
  private var inlineVideoUri: String? = null

  private fun mediaTitle(id: String): String = adapter.messageForId(id)?.fileName ?: "Photo"

  private fun showImageViewer(messageId: String, uri: String, title: String) {
    if (uri.isBlank()) return
    imageDialog?.dismiss()
    val generation = ++imageOpenGeneration
    val cell = mediaCellForId(messageId)
    val thumbnail = cell?.previewBitmap()
    fun present(bitmap: Bitmap?) {
        if (generation != imageOpenGeneration || !isAttachedToWindow) return
        val dialog = MediaPreviewDialog(context)
        val imageView =
          NativePhotoView(context).apply {
            contentDescription = title
            setBackgroundColor(0x00000000)
            // Keep MATCH_PARENT bounds stable for hero scale math; adjustViewBounds
            // remeasured mid-flight and caused a horizontal pop on close.
            adjustViewBounds = false
            if (bitmap != null) setImageBitmap(bitmap)
          }
        var entered = false
        var decoded: Bitmap? = null
        var decodedAnimation: android.graphics.drawable.Drawable? = null
        fun publishDecoded() {
          if (entered && dialog.isShowing && !dialog.isClosing && generation == imageOpenGeneration) {
            decodedAnimation?.let { imageView.setAnimatedDrawable(it); (it as? android.graphics.drawable.Animatable)?.start() }
            if (decodedAnimation == null) decoded?.let { imageView.setImageBitmap(it) }
            decodedAnimation = null
            decoded = null
          }
        }
        dialog.onRequestClose = {
          animateMediaToMessage(dialog, imageView, messageId) { dialog.dismiss() }
        }
        imageView.onSingleTap = { dialog.requestAnimatedClose() }
        imageView.onLongPressImage = {
          val actions = arrayOf("Share", "Save", "Forward")
          val actionsDialog = NativeDialogs.builder(findActivity() ?: context, colors).setItems(actions.map { NativeUiStrings.display(it) }.toTypedArray()) { _, index ->
            onLongPress(mapOf("id" to messageId, "action" to actions[index].lowercase(),
              "x" to 0f, "y" to 0f, "width" to imageView.width.toFloat(), "height" to imageView.height.toFloat()))
          }.create()
          actionsDialog.show()
          NativeDialogs.style(actionsDialog, colors)
        }
        val root = mediaDialogRoot(dialog, imageView) { dialog.requestAnimatedClose() }
        dialog.setContentView(root)
        dialog.setOnDismissListener {
          if (imageDialog === dialog) { imageDialog = null; imageOpenGeneration++ }
          imageView.setImageDrawable(null)
          (decodedAnimation as? android.graphics.drawable.Animatable)?.stop()
          decodedAnimation = null
          decoded = null
          restoreHostSystemBars()
        }
        presentMediaDialog(dialog)
        imageDialog = dialog
        animateMediaFromMessage(imageView, messageId) { entered = true; publishDecoded() }
        // Borrow the cell's bitmap for the first frame. Upgrade only AFTER the
        // hero settles so decoded pixels never change its shape mid-animation.
        mediaThumbExecutor.execute {
          val animated = decodeAnimatedMedia(uri, title)
          val full = if (animated == null) decodePreviewBitmap(uri, maxOf(resources.displayMetrics.widthPixels,
            resources.displayMetrics.heightPixels).coerceAtMost(2048)) else null
          post {
            if (generation != imageOpenGeneration || !dialog.isShowing || dialog.isClosing) { (animated as? android.graphics.drawable.Animatable)?.stop(); return@post }
            decodedAnimation = animated
            decoded = full
            publishDecoded()
          }
        }
    }
    if (thumbnail != null) present(thumbnail)
    else mediaThumbExecutor.execute {
      val first = decodePreviewBitmap(uri, 256)
      post { present(first) }
    }
  }

  /** Decode GIF/animated WebP off the UI thread; static images keep the bitmap cache path. */
  private fun decodeAnimatedMedia(uri: String, title: String): android.graphics.drawable.Drawable? =
    NativeAnimatedDrawable.decode(context, uri, title)

  private fun decodePreviewBitmap(uri: String, maxSide: Int): Bitmap? = runCatching {
    fun decode(options: BitmapFactory.Options): Bitmap? {
      return if (uri.startsWith("content://")) {
        context.contentResolver.openInputStream(Uri.parse(uri))?.use { BitmapFactory.decodeStream(it, null, options) }
      } else BitmapFactory.decodeFile(Uri.parse(uri).path ?: uri, options)
    }
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    decode(bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
    var sample = 1
    while (bounds.outWidth / sample > maxSide || bounds.outHeight / sample > maxSide) sample *= 2
    val decoded = decode(BitmapFactory.Options().apply { inSampleSize = sample }) ?: return@runCatching null
    val exif = runCatching {
      if (uri.startsWith("content://")) context.contentResolver.openInputStream(Uri.parse(uri))
        ?.use { androidx.exifinterface.media.ExifInterface(it) }
      else androidx.exifinterface.media.ExifInterface(Uri.parse(uri).path ?: uri)
    }.getOrNull()
    val rotation = exif?.rotationDegrees ?: 0
    val flipped = exif?.isFlipped == true
    if (rotation == 0 && !flipped) decoded else {
      val transform = android.graphics.Matrix().apply {
        if (rotation != 0) postRotate(rotation.toFloat())
        if (flipped) postScale(-1f, 1f)
      }
      Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, transform, true)
        .also { if (it !== decoded && !decoded.isRecycled) decoded.recycle() }
    }
  }.getOrNull()

  private fun motionDuration(value: Long): Long =
    if (Build.VERSION.SDK_INT >= 26 && !ValueAnimator.areAnimatorsEnabled()) 0L else value

  private fun applyPressFeedback(view: View) {
    val rest = view.alpha
    view.setOnTouchListener { v, event ->
      when (event.actionMasked) {
        android.view.MotionEvent.ACTION_DOWN -> if (v.isEnabled) {
          v.animate().cancel()
          v.animate().alpha(rest * 0.82f).setDuration(motionDuration(70L)).start()
        }
        android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
          val restore = if (v === attachButton && !v.isEnabled) 0.35f else rest
          v.animate().alpha(restore).setDuration(motionDuration(120L)).start()
        }
      }
      false
    }
  }

  private fun showVideoPlayer(messageId: String, uri: String, title: String, mime: String? = null) {
    if (uri.isBlank()) return
    videoDialog?.dismiss()
    clearInlineVideo(savePosition = true)
    val dialog = MediaPreviewDialog(context)
    val playback = PhotoViewerVideo(context)
    val player = playback.player
    val resumeAt = videoPositionsMs[uri] ?: 0L
    val playerView = (android.view.LayoutInflater.from(context).inflate(R.layout.chat_thread_video_player, null) as PlayerView).apply {
      useController = false
      keepScreenOn = true
      this.player = player
      contentDescription = title
      tag = mime
    }
    val stage = FrameLayout(context).apply {
      clipChildren = false
      clipToPadding = false
      setBackgroundColor(0x00000000)
    }
    stage.addView(playerView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    val centerPlay = TextView(context).apply {
      tag = MEDIA_VIDEO_CENTER_TAG
      text = "▶"
      contentDescription = "Play video"
      gravity = Gravity.CENTER
      setTextColor(0xFFFFFFFF.toInt())
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
      background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x99000000.toInt()) }
      isClickable = true
      isFocusable = true
      alpha = 0f
    }
    stage.addView(centerPlay, FrameLayout.LayoutParams(dp(68), dp(68), Gravity.CENTER))
    var continueInline = false
    val controls = LinearLayout(context).apply {
      tag = MEDIA_VIDEO_CONTROLS_TAG
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      setPadding(dp(8), dp(2), dp(8), dp(2))
      background = GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(0xCC101010.toInt()) }
      alpha = 0f
      translationY = 0f
      visibility = View.GONE
      isClickable = true
    }
    val playbackButton = TextView(context).apply {
      contentDescription = "Play or pause"
      gravity = Gravity.CENTER
      setTextColor(0xFFFFFFFF.toInt())
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
      isClickable = true
      isFocusable = true
    }
    val seek = SeekBar(context).apply {
      max = 1000
      progressTintList = android.content.res.ColorStateList.valueOf(0xFFFFFFFF.toInt())
      thumbTintList = android.content.res.ColorStateList.valueOf(0xFFFFFFFF.toInt())
    }
    val clock = TextView(context).apply {
      setTextColor(0xFFFFFFFF.toInt())
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
      setPadding(dp(3), 0, dp(6), 0)
      text = "0:00 / 0:00"
    }
    controls.addView(playbackButton, LinearLayout.LayoutParams(dp(40), dp(48)))
    controls.addView(seek, LinearLayout.LayoutParams(0, dp(48), 1f))
    controls.addView(clock, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)))
    val stageBottom = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52), Gravity.BOTTOM).apply {
      leftMargin = dp(10); rightMargin = dp(10); bottomMargin = dp(10)
    }
    stage.addView(controls, stageBottom)

    var controlsVisible = false
    var zoom = 1f
    val uiHandler = Handler(Looper.getMainLooper())
    fun formatVideoTime(ms: Long): String {
      val seconds = (ms.coerceAtLeast(0L) / 1000L)
      return if (seconds >= 3600) String.format("%d:%02d:%02d", seconds / 3600, (seconds / 60) % 60, seconds % 60)
      else String.format("%d:%02d", seconds / 60, seconds % 60)
    }
    fun updateVideoControls() {
      playbackButton.text = if (player.isPlaying) "Ⅱ" else "▶"
      centerPlay.visibility = if (player.isPlaying) View.GONE else View.VISIBLE
      val duration = player.duration.takeIf { it > 0L } ?: 0L
      clock.text = "${formatVideoTime(player.currentPosition)} / ${formatVideoTime(duration)}"
      if (!seek.isPressed) seek.progress = if (duration > 0) ((player.currentPosition * 1000L) / duration).toInt().coerceIn(0, 1000) else 0
    }
    val hideControls = Runnable {
      if (player.isPlaying && controlsVisible) {
        controlsVisible = false
        controls.animate().alpha(0f).setDuration(motionDuration(160L))
          .withEndAction { controls.visibility = View.GONE }.start()
      }
    }
    fun showControls(autoHide: Boolean = true) {
      val wasVisible = controlsVisible && controls.visibility == View.VISIBLE
      controlsVisible = true
      controls.animate().cancel()
      controls.visibility = View.VISIBLE
      if (wasVisible) {
        // Repeated player callbacks must not restart a vertical entrance on the
        // play button. Keep its baseline fixed and only reveal it once.
        controls.alpha = 1f
      } else {
        controls.alpha = 0f
        controls.animate().alpha(1f).setDuration(motionDuration(140L))
          .setInterpolator(DecelerateInterpolator(1.25f)).start()
      }
      uiHandler.removeCallbacks(hideControls)
      if (autoHide && player.isPlaying) uiHandler.postDelayed(hideControls, 3_000L)
    }
    playbackButton.setOnClickListener {
      playback.toggle()
      updateVideoControls()
      showControls()
    }
    centerPlay.setOnClickListener {
      playback.toggle()
      updateVideoControls()
      showControls()
    }
    playerView.setOnClickListener {
      if (!player.isPlaying) showControls(autoHide = false)
      else if (controlsVisible) hideControls.run() else showControls()
    }
    seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
      override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
        if (fromUser) {
          val duration = player.duration
          if (duration > 0) clock.text = "${formatVideoTime(duration * progress / 1000L)} / ${formatVideoTime(duration)}"
        }
      }
      override fun onStartTrackingTouch(bar: SeekBar?) { uiHandler.removeCallbacks(hideControls) }
      override fun onStopTrackingTouch(bar: SeekBar?) {
        val duration = player.duration
        if (duration > 0) player.seekTo(duration * (bar?.progress ?: 0) / 1000L)
        showControls()
      }
    })
    val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
      override fun onScale(detector: ScaleGestureDetector): Boolean {
        zoom = (zoom * detector.scaleFactor).coerceIn(1f, 4f)
        playerView.pivotX = playerView.width / 2f
        playerView.pivotY = playerView.height / 2f
        playerView.scaleX = zoom
        playerView.scaleY = zoom
        return true
      }
    })
    var wasScaling = false
    playerView.setOnTouchListener { _, event ->
      if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) wasScaling = false
      scaleDetector.onTouchEvent(event)
      if (event.pointerCount > 1 || scaleDetector.isInProgress) wasScaling = true
      wasScaling
    }
    val sourceCell = mediaCellForId(messageId)
    val thumbnail = sourceCell?.previewBitmap()
    val sourceRect = messageMediaContentRectOnScreen(messageId)
    val sourceAspect = thumbnail?.let { it.width.toFloat() / it.height.coerceAtLeast(1) }
      ?: sourceRect?.let { it.width() / it.height().coerceAtLeast(1f) }
    if (sourceAspect != null && sourceAspect.isFinite() && sourceAspect > 0f) {
      mediaAspectRatios[playerView] = sourceAspect
    }
    val artwork = thumbnail?.let { BitmapDrawable(resources, it) }
    if (artwork != null) {
      playerView.overlay.add(artwork)
      playerView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        val rect = fitCenterContentRect(playerView)
        artwork.setBounds(rect.left.toInt(), rect.top.toInt(), rect.right.toInt(), rect.bottom.toInt())
      }
    }
    dialog.onRequestClose = {
      continueInline = player.isPlaying
      animateMediaToMessage(dialog, playerView, messageId) { dialog.dismiss() }
    }
    val dialogRoot = mediaDialogRoot(dialog, stage, videoStyle = true) { dialog.requestAnimatedClose() }
    dialog.setContentView(dialogRoot)
    dialog.setOnDismissListener {
      uiHandler.removeCallbacks(hideControls)
      playback.detach()
      playerView.setOnTouchListener(null)
      playerView.overlay.clear()
      mediaAspectRatios.remove(playerView)
      videoPositionsMs[uri] = player.currentPosition.coerceAtLeast(0L)
      while (videoPositionsMs.size > 12) videoPositionsMs.remove(videoPositionsMs.entries.first().key)
      val attachedInline = continueInline && videoDialog === dialog && isAttachedToWindow && player.isPlaying && attachInlineVideo(messageId, uri, playerView, player)
      if (!attachedInline) {
        playerView.player = null
        player.release()
      }
      if (videoDialog === dialog) {
        videoDialog = null
        videoPlayer = null
        activeVideoUri = null
        resumeVideoOnFocus = false
      }
      restoreHostSystemBars()
    }
    playback.prepare(uri, resumeAt, ::updateVideoControls, { playing ->
      if (dialog.isShowing && !dialog.isClosing) showControls(autoHide = playing)
    }) {
      if (dialog.isShowing && !dialog.isClosing) artwork?.let { playerView.overlay.remove(it) }
    }
    videoDialog = dialog
    videoPlayer = player
    activeVideoUri = uri
    presentMediaDialog(dialog)
    updateVideoControls()
    animateMediaFromMessage(playerView, messageId) {
      centerPlay.alpha = 1f
      playback.enter()
    }
  }

  /** Capture insets → configure dialog bars only (do not touch Activity — agent.62 §2). */
  private fun presentMediaDialog(dialog: Dialog) {
    lockMediaSystemInsets()
    configureMediaDialog(dialog)
    dialog.window?.setBackgroundDrawable(ColorDrawable(0x00000000))
    dialog.show()
    configureMediaDialog(dialog)
    dialog.window?.setLayout(
      ViewGroup.LayoutParams.MATCH_PARENT,
      ViewGroup.LayoutParams.MATCH_PARENT,
    )
    dialog.window?.setBackgroundDrawable(ColorDrawable(0x00000000))
    dialog.window?.decorView?.let { ViewCompat.requestApplyInsets(it) }
  }

  private fun lockMediaSystemInsets() {
    val rootInsets = ViewCompat.getRootWindowInsets(this)
    val status =
      rootInsets?.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.statusBars())?.top
        ?: rootInsets?.getInsets(WindowInsetsCompat.Type.statusBars())?.top
        ?: 0
    val nav =
      rootInsets?.getInsets(WindowInsetsCompat.Type.navigationBars())?.bottom
        ?: navInset.coerceAtLeast(0)
    if (status > 0) mediaLockedStatusInset = status
    if (nav > 0) mediaLockedNavInset = nav
    if (mediaLockedStatusInset <= 0) {
      mediaLockedStatusInset =
        (24f * resources.displayMetrics.density).toInt().coerceAtLeast(dp(20))
    }
  }

  /** A single native audio player; attachments no longer leave the chat app. */
  private fun showAudioPlayer(uri: String, title: String) {
    if (uri.isBlank()) return
    audioDialog?.dismiss()
    val dialog = Dialog(context)
    val player = ExoPlayer.Builder(context).build()
    val playerView = PlayerView(context).apply {
      useController = true
      controllerShowTimeoutMs = 0
      this.player = player
      contentDescription = title
      setPadding(dp(16), dp(8), dp(16), dp(8))
    }
    val dialogRoot = mediaDialogRoot(dialog, playerView, dp(120))
    dialog.setContentView(dialogRoot)
    dialog.setOnDismissListener {
      playerView.player = null
      player.release()
      if (audioDialog === dialog) {
        audioDialog = null
        audioPlayer = null
      }
      restoreHostSystemBars()
    }
    player.setMediaItem(MediaItem.fromUri(uri))
    player.prepare()
    player.playWhenReady = true
    presentMediaDialog(dialog)
    audioDialog = dialog
    audioPlayer = player
  }

  /** Full-screen media chrome with an explicit, inset-safe top-right close. */
  private fun mediaDialogRoot(
    dialog: Dialog,
    content: View,
    contentHeight: Int? = null,
    videoStyle: Boolean = false,
    onClose: (() -> Unit)? = null,
  ): FrameLayout {
    if (mediaLockedStatusInset <= 0 || mediaLockedNavInset <= 0) {
      lockMediaSystemInsets()
    }
    // Transparent host + separate dim so the first frame can sit on the bubble
    // without a fullscreen black flash (agent.64 §2).
    val root = FrameLayout(context).apply {
      setBackgroundColor(0x00000000)
    }
    val dim = View(context).apply {
      tag = MEDIA_DIM_TAG
      setBackgroundColor(0xFF000000.toInt())
      // Hero open (onClose set) starts clear; plain sheets (audio) are already opaque.
      alpha = if (onClose != null) 0f else 1f
    }
    root.addView(
      dim,
      FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT,
      ),
    )
    val contentParams =
      FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        contentHeight ?: ViewGroup.LayoutParams.MATCH_PARENT,
        if (contentHeight == null) Gravity.NO_GRAVITY else Gravity.CENTER,
      )
    root.addView(content, contentParams)
    // Paint status + nav scrims black for the whole open lifetime so MIUI /
    // edge-to-edge both switch in the same frame as the dialog content.
    val statusScrim = View(context).apply {
      tag = MEDIA_STATUS_SCRIM_TAG
      setBackgroundColor(0xFF000000.toInt())
      alpha = if (onClose != null) 0f else 1f
    }
    root.addView(
      statusScrim,
      FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, Gravity.TOP),
    )
    val navigationScrim = View(context).apply {
      tag = MEDIA_NAV_SCRIM_TAG
      setBackgroundColor(0xFF000000.toInt())
      alpha = if (onClose != null) 0f else 1f
    }
    root.addView(
      navigationScrim,
      FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, Gravity.BOTTOM),
    )
    val close = TextView(context).apply {
      tag = MEDIA_CLOSE_TAG
      text = if (videoStyle) "‹" else "×"
      contentDescription = if (videoStyle) "Back" else "Close"
      gravity = Gravity.CENTER
      setTextColor(0xFFFFFFFF.toInt())
      setTextSize(TypedValue.COMPLEX_UNIT_SP, if (videoStyle) 38f else 30f)
      alpha = if (onClose != null) 0f else 1f
      background = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(0x66000000)
      }
      isClickable = true
      isFocusable = true
      setOnClickListener {
        restoreHostSystemBars()
        (onClose ?: { dialog.dismiss() }).invoke()
      }
    }
    val closeParams =
      FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP or if (videoStyle) Gravity.START else Gravity.END).apply {
        topMargin = dp(12)
        if (videoStyle) marginStart = dp(12) else marginEnd = dp(12)
      }
    root.addView(close, closeParams)
    ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
      // Hidden status bars report top=0; keep the reserved height so content stays
      // between the notification strip and the 3-button / gesture nav (agent.61 §2).
      val top =
        insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.statusBars()).top
          .coerceAtLeast(insets.getInsets(WindowInsetsCompat.Type.statusBars()).top)
          .coerceAtLeast(mediaLockedStatusInset)
      val bottom =
        insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
          .coerceAtLeast(mediaLockedNavInset)
      val params = close.layoutParams as FrameLayout.LayoutParams
      val wanted = top + dp(8)
      if (params.topMargin != wanted) {
        params.topMargin = wanted
        close.layoutParams = params
      }
      (statusScrim.layoutParams as? FrameLayout.LayoutParams)?.let { statusParams ->
        if (statusParams.height != top) {
          statusParams.height = top
          statusScrim.layoutParams = statusParams
        }
      }
      (navigationScrim.layoutParams as? FrameLayout.LayoutParams)?.let { navParams ->
        if (navParams.height != bottom) {
          navParams.height = bottom
          navigationScrim.layoutParams = navParams
        }
      }
      // Media only between status (black fill) and nav (black bar).
      (content.layoutParams as? FrameLayout.LayoutParams)?.let { contentLp ->
        var dirty = false
        if (contentLp.topMargin != top) {
          contentLp.topMargin = top
          dirty = true
        }
        if (contentLp.bottomMargin != bottom) {
          contentLp.bottomMargin = bottom
          dirty = true
        }
        if (dirty) content.layoutParams = contentLp
      }
      insets
    }
    // Seed scrims immediately — first inset pass can lag on MIUI.
    (statusScrim.layoutParams as? FrameLayout.LayoutParams)?.height =
      mediaLockedStatusInset.coerceAtLeast(dp(20))
    (navigationScrim.layoutParams as? FrameLayout.LayoutParams)?.height =
      mediaLockedNavInset.coerceAtLeast(0)
    (content.layoutParams as? FrameLayout.LayoutParams)?.let { contentLp ->
      contentLp.topMargin = mediaLockedStatusInset.coerceAtLeast(dp(20))
      contentLp.bottomMargin = mediaLockedNavInset.coerceAtLeast(0)
      content.layoutParams = contentLp
    }
    return root
  }

  private fun configureMediaDialog(dialog: Dialog) {
    dialog.window?.apply {
      setBackgroundDrawable(ColorDrawable(0x00000000))
      statusBarColor = 0x00000000
      navigationBarColor = 0x00000000
      if (Build.VERSION.SDK_INT >= 29) {
        isStatusBarContrastEnforced = false
        isNavigationBarContrastEnforced = false
      }
      // Only our animated scrims own the black fill, never an opaque window/bar.
      clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
      setWindowAnimations(0)
      addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
      // Edge-to-edge: status retracts; nav remains visible over the animated scrim.
      WindowCompat.setDecorFitsSystemWindows(this, false)
      val controller = WindowCompat.getInsetsController(this, decorView)
      controller.isAppearanceLightStatusBars = false
      controller.isAppearanceLightNavigationBars = false
      controller.systemBarsBehavior =
        WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
      controller.show(WindowInsetsCompat.Type.navigationBars())
      controller.hide(WindowInsetsCompat.Type.statusBars())
      setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }
  }

  private var hostDecorFitsSystemWindows: Boolean? = null
  private var hostStatusHidden = false

  /**
   * Host Activity system bars are left alone while media Dialogs are open.
   * Mutating decorFits / status visibility here reflows the chat ExpoView and
   * looks like a shake when the image closes (agent.62 §2).
   */
  private fun applyMediaHostSystemBars() {
    // no-op — dialog window owns immersive chrome
  }

  private fun restoreHostSystemBars() {
    // Dialog dismiss restores its own window; do not poke Activity insets.
    hostStatusHidden = false
    hostDecorFitsSystemWindows = null
  }

  private fun mediaCellForId(messageId: String): CanvasMediaMessageCell? {
    val position = adapter.indexOfId(messageId)
    if (position < 0) return null
    return when (val row = layoutManager.findViewByPosition(position)) {
      is CanvasMediaMessageCell -> row
      is VerticalAlbumView -> row.tile(adapter.messageForId(messageId)?.id ?: messageId)
      else -> null
    }
  }

  private fun messageMediaRectOnScreen(messageId: String): RectF? {
    val position = adapter.indexOfId(messageId)
    if (position < 0) return null
    val cell = mediaCellForId(messageId) ?: return null
    val media = cell.mediaBounds()
    if (media.isEmpty) return null
    val location = IntArray(2)
    cell.getLocationOnScreen(location)
    return RectF(
      location[0] + media.left,
      location[1] + media.top,
      location[0] + media.right,
      location[1] + media.bottom,
    )
  }

  private fun messageMediaContentRectOnScreen(messageId: String): RectF? {
    val position = adapter.indexOfId(messageId)
    if (position < 0) return null
    val cell = mediaCellForId(messageId) ?: return null
    val content = cell.mediaContentBounds()
    if (content.isEmpty) return null
    val location = IntArray(2)
    cell.getLocationOnScreen(location)
    return RectF(
      location[0] + content.left,
      location[1] + content.top,
      location[0] + content.right,
      location[1] + content.bottom,
    )
  }

  internal fun setProfileContext(raw: String) {
    nativeSessionConfig = raw; profileContextOnly = true
  }
  internal fun releaseInputForNavigation() {
    val focused = findFocus()
    (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
      ?.hideSoftInputFromWindow(focused?.windowToken ?: windowToken, 0)
    focused?.clearFocus(); input.clearFocus(); inputConnectionNeedsRestart = true
    closeAttachmentPanel(showIme = false, animated = false, restoreComposer = false)
  }
  internal fun dismissMediaForNavigation() {
    imageDialog?.dismiss(); videoDialog?.dismiss(); audioDialog?.dismiss(); fileDialog?.dismiss()
  }

  fun sessionConfiguration(): JSONObject? = nativeSessionConfig?.let { JSONObject(it) }

  fun openStoredMedia(id: String, uri: String, mime: String, name: String) {
    when {
      mime.startsWith("image/") -> showImageViewer(id, uri, name)
      mime.startsWith("video/") -> showVideoPlayer(id, uri, name, mime)
      mime.startsWith("audio/") -> showAudioPlayer(uri, name)
      else -> showGenericFileDialog(id, uri, mime, name)
    }
  }

  fun locateNativeMessage(id: String, ready: () -> Unit = {}) {
    val config = sessionConfiguration() ?: return
    config.remove("unreadWindowAnchorId")
    config.remove("unreadWindowBefore")
    config.remove("unreadWindowAfter")
    config.remove("forceTail")
    nativeLocalTarget = id
    ignoreExternalTarget = false
    nativeTargetNeedsPosition = true
    nativeTailAfterReady = false
    if (config.optString("targetMessageId") == id && adapter.indexOfSourceMessageId(id) >= 0) {
      setScrollToMessageId(id); setScrollAlign("quote")
      nativeTargetNeedsPosition = false
      recycler.postOnAnimation { recycler.postOnAnimation { ready() } }
      return
    }
    nativeLocateAfterReady = ready
    config.put("targetMessageId", id)
    setNativeSessionConfig(config.toString())
  }

  fun setProfileBlocked(blocked: Boolean) {
    nativeProfileBlocked = blocked
    Log.i(TAG, "composer policy blocked=$blocked requested=$requestedSendDisabled accessDenied=$nativeAccessDenied")
    setSendDisabled(requestedSendDisabled)
  }

  /** Freeze after the opening anchor is ready, never while constructing the first frame. */
  fun setVisualTransitionInProgress(inProgress: Boolean) {
    if (inProgress) {
      cancelTextHandoffs()
      if (messageAnimator.hasBatch() || messageAnimator.isRunning) cancelTailMotion()
    }
    adapter.setVisualTransitionInProgress(inProgress, messageUpdates.snapshot)
    if (!inProgress) {
      messageUpdates.resume()
      drainNativeRefresh()
    }
    for (index in 0 until recycler.childCount) {
      (recycler.getChildAt(index) as? CanvasMediaMessageCell)
        ?.setVisualTransitionInProgress(inProgress)
      (recycler.getChildAt(index) as? VerticalAlbumView)?.setTransitioning(inProgress)
    }
  }

  fun canPreviewNativeBack(): Boolean =
    actionPopup?.isShowing != true && !attachmentPanelVisible && !attachmentClosing &&
      ViewCompat.getRootWindowInsets(this)?.isVisible(WindowInsetsCompat.Type.ime()) != true

  fun consumeNativeBack(): Boolean {
    if (attachmentClosing) return true
    if (actionPopup?.isShowing == true) {
      hideNativeActionMenu(animated = true)
      return true
    }
    if (attachmentPanelVisible) {
      closeAttachmentPanel(showIme = false)
      return true
    }
    val visible = ViewCompat.getRootWindowInsets(this)?.isVisible(WindowInsetsCompat.Type.ime()) == true
    if (!visible) return false
    (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
      ?.hideSoftInputFromWindow(input.windowToken, 0)
    input.clearFocus()
    return true
  }

  fun resolveAvatarSource(messageId: String): Map<String, Float>? {
    val position = adapter.indexOfId(messageId)
    if (position < 0) return null
    val cell = layoutManager.findViewByPosition(position) ?: return null
    val rect = when (cell) {
      is CanvasTextMessageCell -> cell.avatarBounds()
      is CanvasMediaMessageCell -> cell.avatarBounds()
      else -> return null
    }
    if (rect.isEmpty || !cell.isAttachedToWindow) return null
    val location = IntArray(2)
    cell.getLocationOnScreen(location)
    rect.offset(location[0].toFloat(), location[1].toFloat())
    val visible = android.graphics.Rect()
    if (!recycler.getGlobalVisibleRect(visible) || !RectF.intersects(rect, RectF(visible))) return null
    val density = resources.displayMetrics.density.coerceAtLeast(1f)
    return mapOf("x" to rect.left / density, "y" to rect.top / density,
      "width" to rect.width() / density, "height" to rect.height() / density)
  }

  private fun mediaChromeViews(target: View): List<View> {
    val root = target.rootView as? ViewGroup ?: return emptyList()
    return listOfNotNull(
      root.findViewWithTag(MEDIA_DIM_TAG),
      root.findViewWithTag(MEDIA_STATUS_SCRIM_TAG),
      root.findViewWithTag(MEDIA_NAV_SCRIM_TAG),
      root.findViewWithTag(MEDIA_CLOSE_TAG),
      root.findViewWithTag(MEDIA_VIDEO_CENTER_TAG),
      root.findViewWithTag(MEDIA_VIDEO_CONTROLS_TAG),
    )
  }

  /**
   * Where FIT_CENTER actually paints pixels inside [view]. Scaling the raw
   * MATCH_PARENT box with independent X/Y made close land at the wrong width,
   * then dismiss popped horizontally into the bubble.
   */
  private fun fitCenterContentRect(view: View): RectF {
    if (view is NativePhotoView) return view.drawnContentRect()
    val viewW = view.width.coerceAtLeast(1).toFloat()
    val viewH = view.height.coerceAtLeast(1).toFloat()
    val (imgW, imgH) =
      when (view) {
        is ImageView -> {
          val d = view.drawable
          val iw = d?.intrinsicWidth ?: 0
          val ih = d?.intrinsicHeight ?: 0
          if (iw > 0 && ih > 0) iw.toFloat() to ih.toFloat() else viewW to viewH
        }
        is PlayerView -> {
          val size = view.player?.videoSize
          val aspect = mediaAspectRatios[view] ?: if (size != null && size.height > 0) {
            size.width * size.pixelWidthHeightRatio / size.height
          } else viewW / viewH
          aspect.coerceAtLeast(0.01f) to 1f
        }
        else -> viewW to viewH
      }
    val scale = minOf(viewW / imgW, viewH / imgH)
    val w = imgW * scale
    val h = imgH * scale
    val left = (viewW - w) / 2f
    val top = (viewH - h) / 2f
    return RectF(left, top, left + w, top + h)
  }

  private fun animateMediaFromMessage(
    target: View,
    messageId: String,
    onEnd: (() -> Unit)? = null,
  ) {
    val token = (mediaMotionTokens[target] ?: 0) + 1
    mediaMotionTokens[target] = token
    val source = messageMediaContentRectOnScreen(messageId)
    val chrome = mediaChromeViews(target)
    target.animate().cancel()
    chrome.forEach { it.animate().cancel() }
    if (source == null) {
      target.alpha = 0f
      target.scaleX = 0.96f
      target.scaleY = 0.96f
      target.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(motionDuration(200L))
        .setInterpolator(DecelerateInterpolator(1.35f)).withEndAction { onEnd?.invoke() }.start()
      chrome.forEach { it.alpha = 0f; it.animate().alpha(1f).setDuration(motionDuration(200L)).start() }
      return
    }
    // Stay invisible until the first pre-draw applies bubble transform — otherwise
    // one fullscreen frame paints, then "zooms", which feels wrong (agent.64 §2).
    target.alpha = 0f
    chrome.forEach { it.alpha = 0f }
    val listener =
      object : ViewTreeObserver.OnPreDrawListener {
        override fun onPreDraw(): Boolean {
          target.viewTreeObserver.removeOnPreDrawListener(this)
          if (mediaMotionTokens[target] != token) return true
          val location = IntArray(2)
          target.getLocationOnScreen(location)
          val content = fitCenterContentRect(target)
          val contentW = content.width().coerceAtLeast(1f)
          // Uniform scale from the drawn image rect → bubble (not the letterbox).
          val scale = PhotoViewer.returnScale(source.width(), contentW)
          target.pivotX = content.left
          target.pivotY = content.top
          target.scaleX = scale
          target.scaleY = scale
          target.translationX = source.left - (location[0] + content.left)
          target.translationY = source.top - (location[1] + content.top)
          target.alpha = 1f
          target.animate()
            .scaleX(1f)
            .scaleY(1f)
            .translationX(0f)
            .translationY(0f)
            .setDuration(motionDuration(240L))
            .setInterpolator(DecelerateInterpolator(1.35f))
            .withEndAction { onEnd?.invoke() }
            .start()
          chrome.forEach { view ->
            view.animate()
              .alpha(1f)
              .setDuration(motionDuration(240L))
              .setInterpolator(DecelerateInterpolator(1.35f))
              .start()
          }
          // Skip this draw; next frame already sits on the bubble rect.
          return false
        }
      }
    target.viewTreeObserver.addOnPreDrawListener(listener)
    target.invalidate()
  }

  private fun animateMediaToMessage(
    dialog: Dialog,
    target: View,
    messageId: String,
    finished: () -> Unit,
  ) {
    (target as? NativePhotoView)?.freezeForClose()
    mediaMotionTokens[target] = (mediaMotionTokens[target] ?: 0) + 1
    val rect = messageMediaContentRectOnScreen(messageId)
    val chrome = mediaChromeViews(target)
    target.animate().cancel()
    chrome.forEach { it.animate().cancel() }
    if (!dialog.isShowing || target.alpha <= 0f) {
      finished()
      return
    }
    if (rect == null) {
      // The source may have scrolled offscreen. Still shrink/fade, never vanish.
      chrome.forEach { view ->
        view.animate().alpha(0f).setDuration(motionDuration(200L))
          .setInterpolator(DecelerateInterpolator(1.35f)).start()
      }
      target.pivotX = target.width / 2f
      target.pivotY = target.height / 2f
      target.animate().scaleX(0.96f).scaleY(0.96f).alpha(0f)
        .setDuration(motionDuration(200L)).setInterpolator(DecelerateInterpolator(1.35f))
        .withEndAction { finished() }.start()
      return
    }
    val location = IntArray(2)
    target.getLocationOnScreen(location)
    val content = fitCenterContentRect(target)
    val contentW = content.width().coerceAtLeast(1f)
    val scale = PhotoViewer.returnScale(rect.width(), contentW)
    val x = PhotoViewer.axis(location[0].toFloat(), target.scaleX, target.translationX, target.pivotX, content.left)
    val y = PhotoViewer.axis(location[1].toFloat(), target.scaleY, target.translationY, target.pivotY, content.top)
    target.pivotX = content.left
    target.pivotY = content.top
    target.translationX = x.offset
    target.translationY = y.offset
    chrome.forEach { view ->
      view.animate().alpha(0f).setDuration(motionDuration(200L))
        .setInterpolator(DecelerateInterpolator(1.35f)).start()
    }
    target.animate()
      .scaleX(scale)
      .scaleY(scale)
      .translationX(rect.left - (x.origin + content.left))
      .translationY(rect.top - (y.origin + content.top))
      .setDuration(motionDuration(200L))
      .setInterpolator(DecelerateInterpolator(1.35f))
      .withEndAction {
        // Hide before dismiss so the window never flashes unscaled fullscreen.
        target.alpha = 0f
        finished()
      }
      .start()
  }

  private fun attachInlineVideo(
    messageId: String,
    uri: String,
    playerView: PlayerView,
    player: ExoPlayer,
  ): Boolean {
    val target = messageMediaRectOnScreen(messageId) ?: return false
    val hostLocation = IntArray(2)
    recyclerHost.getLocationOnScreen(hostLocation)
    val top = (target.top - hostLocation[1]).toInt()
    val bottom = (target.bottom - hostLocation[1]).toInt()
    if (bottom <= 0 || top >= recyclerHost.height) return false
    (playerView.parent as? ViewGroup)?.removeView(playerView)
    playerView.animate().cancel()
    playerView.pivotX = 0f
    playerView.pivotY = 0f
    playerView.scaleX = 1f
    playerView.scaleY = 1f
    playerView.translationX = 0f
    playerView.translationY = 0f
    playerView.useController = false
    playerView.setOnClickListener {
      videoPositionsMs[uri] = player.currentPosition.coerceAtLeast(0L)
      clearInlineVideo(savePosition = false)
      showVideoPlayer(messageId, uri, playerView.contentDescription?.toString() ?: "Video", playerView.tag as? String)
    }
    // Inline playback sits above the RecyclerView row and owns its touch stream.
    // Forward long-press explicitly so video messages keep the same message
    // actions as text and image rows while the inline player is visible.
    playerView.isLongClickable = true
    playerView.setOnLongClickListener {
      val rect = messageMediaContentRectOnScreen(messageId) ?: return@setOnLongClickListener false
      showNativeActionMenu(messageId, rect.left, rect.top, rect.width(), rect.height())
      true
    }
    recyclerHost.addView(
      playerView,
      FrameLayout.LayoutParams(target.width().toInt(), target.height().toInt()).apply {
        leftMargin = (target.left - hostLocation[0]).toInt()
        topMargin = top
      },
    )
    inlineVideoView = playerView
    inlineVideoPlayer = player
    inlineVideoMessageId = messageId
    inlineVideoUri = uri
    return true
  }

  private fun updateInlineVideoOverlay() {
    val view = inlineVideoView ?: return
    val messageId = inlineVideoMessageId ?: return
    val target = messageMediaRectOnScreen(messageId)
    val hostLocation = IntArray(2)
    recyclerHost.getLocationOnScreen(hostLocation)
    val top = target?.let { (it.top - hostLocation[1]).toInt() }
    val bottom = target?.let { (it.bottom - hostLocation[1]).toInt() }
    if (target == null || top == null || bottom == null || bottom <= 0 || top >= recyclerHost.height) {
      clearInlineVideo(savePosition = true)
      return
    }
    (view.layoutParams as? FrameLayout.LayoutParams)?.let { params ->
      params.width = target.width().toInt()
      params.height = target.height().toInt()
      params.leftMargin = (target.left - hostLocation[0]).toInt()
      params.topMargin = top
      view.layoutParams = params
    }
  }

  private fun clearInlineVideo(savePosition: Boolean) {
    val uri = inlineVideoUri
    val player = inlineVideoPlayer
    if (savePosition && uri != null && player != null) {
      videoPositionsMs[uri] = player.currentPosition.coerceAtLeast(0L)
    }
    inlineVideoView?.let { (it.parent as? ViewGroup)?.removeView(it); it.player = null }
    try { player?.release() } catch (_: Exception) {}
    inlineVideoView = null
    inlineVideoPlayer = null
    inlineVideoMessageId = null
    inlineVideoUri = null
  }

  private fun isLightColor(color: Int): Boolean {
    val r = android.graphics.Color.red(color)
    val g = android.graphics.Color.green(color)
    val b = android.graphics.Color.blue(color)
    return (r * 299 + g * 587 + b * 114) >= 160000
  }

  /** Generic documents keep app-owned close chrome before opening an external viewer. */
  private fun showGenericFileDialog(id: String, uri: String, mime: String?, fileName: String) {
    fileDialog?.dismiss()
    val dialog = Dialog(context)
    val body = LinearLayout(context).apply {
      orientation = LinearLayout.VERTICAL
      gravity = Gravity.CENTER
      setPadding(dp(28), dp(80), dp(28), dp(36))
    }
    body.addView(
      TextView(context).apply {
        text = "▤"
        gravity = Gravity.CENTER
        setTextColor(0xFFFFFFFF.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 52f)
      },
      LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
    )
    body.addView(
      TextView(context).apply {
        text = fileName
        gravity = Gravity.CENTER
        setTextColor(0xFFFFFFFF.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        maxLines = 2
        ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        setPadding(0, dp(16), 0, dp(6))
      },
      LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
    )
    body.addView(
      TextView(context).apply {
        text = mime?.takeIf { it.isNotBlank() } ?: "File"
        gravity = Gravity.CENTER
        setTextColor(0xFFAAAAAA.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
      },
      LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
    )
    body.addView(
      TextView(context).apply {
        text = "Open with…"
        gravity = Gravity.CENTER
        setTextColor(NativeUiStyle.onFill(colors.tint))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setPadding(dp(18), dp(10), dp(18), dp(10))
        background = roundedField(colors.tint)
        isClickable = true
        isFocusable = true
        setOnClickListener {
          restoreHostSystemBars()
          dialog.dismiss()
          try {
            LanFileIntents.open(context, uri, mime, fileName)
          } catch (error: Exception) {
            Toast.makeText(context, error.message ?: "No app can open this file", Toast.LENGTH_LONG).show()
          }
        }
      },
      LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
        topMargin = dp(24)
      },
    )
    dialog.setContentView(mediaDialogRoot(dialog, body))
    dialog.setOnDismissListener {
      if (fileDialog === dialog) fileDialog = null
      restoreHostSystemBars()
    }
    presentMediaDialog(dialog)
    fileDialog = dialog
  }

  /**
   * Chats-parity action card. PopupWindow sits above the RN surface — an in-tree
   * overlay is often clipped by ReactViewGroup (OverKeyboardView also fails here).
   */
  private var menuMessageId: String? = null
  /** Preview text captured when the menu opens — set on Reply BEFORE JS round-trip. */
  private var menuReplyPreview: String? = null
  /**
   * Local reply strip text. Survives a transient empty `replyPreview` prop from JS
   * (race before setReplyTo commits) so Reply never flashes then vanishes.
   */
  private var replyPreviewLocal: String? = null
  /** Whether the menu's message has an inline image (adds Save action). */
  private var menuHasImage = false
  private var actionPopup: PopupWindow? = null
  private var actionMenuClosing = false
  private var actionBackCallback: OnBackInvokedCallback? = null
  private val mediaMotionTokens = java.util.WeakHashMap<View, Int>()
  private val mediaAspectRatios = java.util.WeakHashMap<View, Float>()
  private val menuCard =
    LinearLayout(context).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER
      setPadding(dp(8), dp(8), dp(8), dp(8))
    }

  private val composerShell = LinearLayout(context).apply {
    orientation = LinearLayout.VERTICAL
    layoutParams = LinearLayout.LayoutParams(
      ViewGroup.LayoutParams.MATCH_PARENT,
      ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply {
      marginStart = dp(10)
      marginEnd = dp(10)
      topMargin = dp(4)
      bottomMargin = dp(6)
    }
  }

  /** Reserves the keyboard band after the composer; the RecyclerView shrinks above it. */
  private val imeSpacer = View(context).apply {
    layoutParams = LinearLayout.LayoutParams(
      ViewGroup.LayoutParams.MATCH_PARENT,
      0,
    )
    isFocusable = false
    isClickable = false
  }

  /** Rounded pill matching production ChatComposerBar inputShell. */
  private val inputShell = ChatActivityEnterView(context).apply {
    orientation = LinearLayout.HORIZONTAL
    layoutParams =
      LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
      ).apply {
        marginStart = dp(5)
        marginEnd = dp(5)
        topMargin = dp(5)
        bottomMargin = dp(5)
      }
  }

  /** WeChat/Chats-style muted reply inset inside the pill (preview only). */
  private val replyBar = LinearLayout(context).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    visibility = View.GONE
    setPadding(dp(10), dp(8), dp(4), dp(6))
  }
  private val replyLabel = TextView(context).apply {
    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
    maxLines = 1
    ellipsize = android.text.TextUtils.TruncateAt.END
  }
  private val replyClear = TextView(context).apply {
    text = "×"
    setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
    setPadding(dp(10), dp(4), dp(10), dp(4))
    isClickable = true
    isFocusable = true
  }

  private val composerRow = LinearLayout(context).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.BOTTOM
    layoutParams = LinearLayout.LayoutParams(
      ViewGroup.LayoutParams.MATCH_PARENT,
      ViewGroup.LayoutParams.WRAP_CONTENT,
    )
    val pad = dp(6)
    setPadding(pad, pad, pad, pad)
  }

  /** Reply belongs to the text column; action buttons remain fixed at the bottom. */
  private val messageColumn = LinearLayout(context).apply {
    orientation = LinearLayout.VERTICAL
    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
  }

  /** The text column keeps its width when the expand control appears. */
  private val composerInputRow = LinearLayout(context).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.TOP
    layoutParams = LinearLayout.LayoutParams(
      ViewGroup.LayoutParams.MATCH_PARENT,
      ViewGroup.LayoutParams.WRAP_CONTENT,
    )
  }

  private val expandComposerButton = TextView(context).apply {
    text = "↗"
    contentDescription = "Expand message"
    setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
    gravity = Gravity.CENTER
    layoutParams = LinearLayout.LayoutParams(dp(36), dp(28))
    isClickable = true
    isFocusable = true
    visibility = View.GONE
  }

  private val attachButton = TextView(context).apply {
    text = "+"
    setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
    gravity = Gravity.CENTER
    layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply {
      marginEnd = 0
    }
    isClickable = true
    isFocusable = true
    isFocusableInTouchMode = false
  }

  private val input = inputShell.editor

  private fun handleComposerBack(released: Boolean): Boolean {
    if (actionPopup?.isShowing == true) {
      if (released) hideNativeActionMenu(animated = true)
      return true
    }
    // Wait for WindowInsetsAnimation instead of dropping the spacer before
    // the first closing frame on MIUI.
    if (released) {
      imeDismissRequested = true
      if (keyboardHeight > dp(48) || lastGoodKeyboardHeight > dp(48)) {
        imeAnimationPending = true
        removeCallbacks(imeAnimationPendingTask)
        postDelayed(imeAnimationPendingTask, 120L)
      }
    }
    return false
  }

  private val sendButton = TextView(context).apply {
    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)).apply {
      gravity = Gravity.BOTTOM
    }
    minWidth = dp(52)
    gravity = Gravity.CENTER
    setPadding(dp(12), 0, dp(12), 0)
    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
    paint.isFakeBoldText = true
    text = NativeUiStrings.get("send", "Send")
    isClickable = true
    isFocusable = true
  }
  private var sendButtonFill: Int? = null

  private val mediaThumbExecutor = NativeChatExecutors.media
  private val nativeGroupSummaryListener: () -> Unit = { post { refreshNativeGroupSubtitle() }; Unit }

  private var headerPresenceId = ""
  private var headerPresence: Pair<DialogPresence, Boolean>? = null
  private val headerPresenceTick = object : Runnable {
    override fun run() {
      if (!isAttachedToWindow) return
      updateHeaderEntityBadge()
      if (isShown) refreshNativeGroupSubtitle()
      postDelayed(this, 2000L)
    }
  }

  private fun updateHeaderEntityBadge() {
    val id = sessionConfiguration()?.optString("conversationId").orEmpty()
    val presence = headerPresence
    val online = if (presence?.second == true)
      expo.modules.lantransport.LanWifiNetwork.isLanWifiAvailable(context)
    else presence?.first?.online(System.currentTimeMillis(), context) == true
    headerEntityBadge.update(if (id.startsWith("group:") || groupMode) "group" else "p2p", online, colors.background)
  }

  private fun loadHeaderPresence(id: String) {
    if (id == headerPresenceId) return
    headerPresenceId = id
    headerPresence = null
    updateHeaderEntityBadge()
    if (id.isBlank()) return
    val app = context.applicationContext
    NativeChatSessionStore.executeMaintenance {
      val result = runCatching { NativeConversationRepository.headerPresence(app, id) }.getOrNull()
      post {
        if (headerPresenceId == id) { headerPresence = result; updateHeaderEntityBadge() }
      }
    }
  }

  private val groupSummaryMain = Handler(Looper.getMainLooper())
  private var groupSummaryInFlight = false
  private var groupSummaryDirty = false
  private var groupSummaryLastStartedAt = 0L
  private val groupSummaryTask = Runnable { runNativeGroupSubtitleRefresh() }
  private var nativeSessionConfig: String? = null
  private var profileContextOnly = false
  private var nativeHistoryWindowSize = 0
  private var nativeHasNewerWindow = false
  private var nativeRefreshPending = false
  private var nativeLocalTarget: String? = null
  private var ignoreExternalTarget = false
  private var nativeTargetNeedsPosition = false
  private var nativeLocateAfterReady: (() -> Unit)? = null
  private var nativeTailAfterReady = false
  private var pendingNativeTailId: String? = null
  private var nativeProfileBlocked = false
  private var requestedSendDisabled = false
  private var nativeAccessDenied = false
  @Volatile private var nativeSessionGeneration = 0
  private var nativeSessionLoading = false
  private var awaitingOpeningSnapshot = false
  private val attachmentPanelVisible get() = sharedAttachmentPanel.visible
  private val attachmentClosing get() = sharedAttachmentPanel.closing
  private val sharedAttachmentPanel by lazy {
    NativeChatAttachmentPanel(
      this,
      requestPermissions = { permissions, done ->
        val requester = permissionRequester
        if (requester != null) requester(permissions, done)
        else {
          findActivity()?.let { ActivityCompat.requestPermissions(it, permissions, MEDIA_PERMISSION_REQUEST_CODE) }
          postDelayed(done, 800L)
        }
      },
      onAssets = { assets ->
        assets.chunked(10).forEach { batch ->
          val visual = batch.all { it.mime.startsWith("image/", true) || it.mime.startsWith("video/", true) }
          val albumId = if (visual && batch.size > 1) java.util.UUID.randomUUID().toString().replace("-", "") else null
          batch.forEachIndexed { index, asset ->
            exportGalleryAsset(asset, albumId?.let { ChatMediaAlbum(it, index, batch.size) })
          }
        }
      },
      onAction = { action -> onAttach(mapOf("action" to action)) },
      onDismiss = { restore -> if (restore) applyImeLift(animated = true) },
    )
  }
  private val homeGap = FrameLayout(context).apply {
    layoutParams = LinearLayout.LayoutParams(
      ViewGroup.LayoutParams.MATCH_PARENT,
      0,
    )
  }

  private var sendDisabled = false
  private var attachEnabled = true
  private var previousSoftInputMode: Int? = null
  private var softInputOwnerToken = 0L
  /** Stable nav / gesture inset when keyboard is closed (home-indicator gap). */
  private var navInset = 0
  /** Portion of the navigation inset that actually overlaps this ExpoView. */
  private var navOverlap = 0
  /**
   * Authoritative keyboard overlap height (Telegram SizeNotifier-style).
   * This is the composer-to-IME distance — not "IME + nav", not a % guess.
   */
  private var keyboardHeight = 0
  private var estimateHeight = 0
  private var lastMessageId: String? = null
  private var startReachedArmed = true
  /** Pagination is allowed only while a physical drag/settle gesture is active. */
  private var historyGestureActive = false
  private var historyPageRequestedAt = 0L
  private val historyRequestFallback =
    Runnable {
      startReachedArmed = true
      Log.i(TAG, "history request fallback rearmed")
    }
  private var lastFocusNonce = 0
  private var layoutListener: ViewTreeObserver.OnGlobalLayoutListener? = null
  private var layoutRoot: View? = null
  private var lastLoggedLift = -1
  private var focusPoll: Runnable? = null
  private var focusPollTicks = 0
  private var liftAnimator: ValueAnimator? = null
  private var tailGestureGeneration = 0L
  private var imeAnimationTarget = -1f
  /** During an IME transition, onProgress is the sole owner of sheet position. */
  private var imeAnimationRunning = false
  /**
   * Progress frames seen in the current WindowInsetsAnimation. Pixel delivers
   * a full curve; MIUI often delivers 0. Sole-owner rule: once >0, only WIA
   * may resize the spacer until settle + suppress elapses (no second animator).
   */
  private var imeWiaProgressFrames = 0
  /** First/last progress lift distinguishes a real close from Pixel's false end zero. */
  private var imeWiaStartLift = 0
  private var imeWiaLastLift = 0
  /** Peak lift during the current WIA — used if onEnd reports a false zero. */
  private var imeWiaPeakLift = 0
  /**
   * After a WIA settle (or while WIA owns the lift), ignore KeyboardController
   * / focus-poll / global-layout until this uptime. Prevents Pixel double jitter.
   * Recovery from lift=0 while IME is still up is still allowed (see recompute).
   */
  private var imeAssistSuppressUntil = 0L
  /**
   * The visible-frame measure can expose a partial keyboard height before
   * WindowInsetsAnimation.onPrepare. Hold that one frame; Pixel otherwise moves
   * 0 -> ~160 -> 0 -> full height, which is the visible first-open shake.
   */
  private var imeAnimationPending = false
  /** Native WIA owns the open keyboard until it closes. */
  private var imeWiaOwnsCurrentKeyboard = false
  private val imeAnimationPendingTask =
    Runnable {
      imeAnimationPending = false
      // Pending timed out without WIA — MIUI path. Measure + optional KC assist.
      if (!imeAnimationRunning) {
        recomputeKeyboardHeight(layoutRoot)
        messageUpdates.resume()
        if (imeDismissRequested && keyboardHeight > dp(48)) scheduleImeCloseProbe()
      }
    }
  private var appliedLift = 0f
  /**
   * Long threads share the composer's IME translation. Short threads only
   * return the distance previously scrolled to avoid the keyboard.
   */
  private var imeMotionShortChat = false
  private var imeMotionInFlight = false
  private var imeMotionStartLift = 0f
  private var imeShortStartTranslation = 0f
  private var imeCommittedListTravel = 0
  private var imePreviousLayerType: Int? = null
  /** KC has no end prop: commit once its last progress frame has settled. */
  private val imeControllerSettle = Runnable {
    if (isAttachedToWindow && !imeAnimationRunning && !imeAnimationPending && imeMotionInFlight) {
      finishImeMotion(keyboardHeight)
    }
  }
  /**
   * MIUI often keeps EditText focused after IME dismiss. Without this latch the
   * focus-poll estimate re-lifts the composer (collapse and expand again).
   */
  private var imeHiddenLatch = false
  /** Last good native keyboard measurement — never invent %-of-screen guesses. */
  private var lastGoodKeyboardHeight = 0
  /** Latest KeyboardController height (MIUI animation-frame assist only). */
  private var imeFromJs = 0
  /** Most recent KeyboardController frame; prevents a same-frame inset overwrite on MIUI. */
  private var imeFromJsUpdatedAt = 0L
  /** Final guard for MIUI: a cancelled close animator can leave IME space reserved. */
  private val imeHiddenSettle = Runnable {
    if (isAttachedToWindow && imeHiddenLatch && keyboardHeight == 0 && !imeAnimationRunning &&
      (imeSpacer.layoutParams?.height?.let { it > 1 } == true || composerShell.translationY != 0f)) {
      liftAnimator?.cancel()
      liftAnimator = null
      beginImeMotion()
      finishImeMotion(0)
      Log.i(TAG, "ime hidden settle → spacer=0")
    }
  }
  private var imeCloseProbeScheduled = false
  private var imeCloseProbeAttempts = 0
  /** MIUI can report the final KC zero before its last insets/layout callback. */
  private val imeCloseProbe = object : Runnable {
    override fun run() {
      imeCloseProbeScheduled = false
      if (!isAttachedToWindow || imeAnimationRunning || imeAnimationPending || imeOpeningGrace ||
        keyboardHeight <= dp(48)) return
      val insets = ViewCompat.getRootWindowInsets(this@NativeChatThreadView)
      val imeBottom = insets?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
      val geometry = insets?.let { imeLiftFromGeometry(it) } ?: 0
      val visibleFrame = layoutRoot?.let(::measureKeyboardHeightTelegram) ?: 0
      if (visibleFrame <= dp(48) &&
        (insets?.isVisible(WindowInsetsCompat.Type.ime()) != true ||
          (imeBottom <= dp(48) && geometry <= dp(48)))) {
        commitImeHidden()
      } else if (++imeCloseProbeAttempts < 8) {
        // A zero during an opening/closing animation is not an endpoint.
        scheduleImeCloseProbe()
      }
    }
  }
  private fun scheduleImeCloseProbe() {
    if (imeCloseProbeScheduled) return
    imeCloseProbeScheduled = true
    postDelayed(imeCloseProbe, 80)
  }
  private var lastImeShowRequestAt = 0L
  private var imeDismissRequested = false
  /** Attachment return must not restore IME; only an explicit composer action may. */
  private var mediaKeepsImeHidden = false
  private var groupMode = false
  /** Messages carried group chrome flags — blocks a late `groupMode=false` clobber. */
  private var messagesImplyGroup = false
  private val chatViewport = ChatActivityViewport(recycler, adapter, chatList)
  private val messageUpdates = org.telegram.ui.ChatActivityUpdates<ChatThreadMessage>(
    transitioning = { adapter.visualTransitionInProgress && initialLayoutReadySent },
    movingIme = { imeMotionInFlight || imeAnimationRunning || imeAnimationPending },
    busy = { recycler.isComputingLayout || recycler.hasPendingAdapterUpdates() },
    postFrame = { recycler.postOnAnimation(it) },
    remove = { recycler.removeCallbacks(it) },
    apply = ::applyMessages,
  )
  /** Prevent a new route from reusing the detached route's stale IME session. */
  private var inputConnectionNeedsRestart = true
  /** Opening grace: native measure can lag a few frames behind showSoftInput. */
  private var imeOpeningGrace = false
  /** Consecutive closed measure frames while focused — hysteresis before retract. */
  private var zeroMeasureStreak = 0
  /** Unread state driving the floating chip (agent.33 §2). */
  private var unreadCount = 0
  private var atBottom = true
  /** First-paint scroll target (unread separator / first-unread row) + alignment. */
  private var pendingScrollId: String? = null
  private var pendingScrollAlign = "end"
  /** Do not consume unread state from the provisional bottom before first placement. */
  private var initialPositionResolved = false
  /** Opening at the last read row keeps the unread chip until the user reaches the tail. */
  private var unreadAnchorPending = false
  /** Prop-value dedupe so re-pushes (colors / IME) don't re-yank scroll. */
  private var lastScrollAlign = "\u0000"
  private var lastScrollTargetId: String? = "\u0000"
  private var scrollTargetArmed = false
  /** JS-forced short-history top alignment (else auto-detected post-layout). */
  private var alignTopHint = false
  private var lastPinNonce = 0
  private var pendingRestoreDraft = ""
  private var lastRestoreDraftNonce = 0
  init {
    Log.i("LLCHAT_THREAD", "view-created view=${System.identityHashCode(this)}")
    ChatRenderTrace.start()
    // Native EditText embedded under RN needs explicit descendant focus.
    descendantFocusability = FOCUS_AFTER_DESCENDANTS
    isFocusable = false
    isFocusableInTouchMode = false
    clipChildren = true
    clipToPadding = true
    threadLayout.descendantFocusability = FOCUS_AFTER_DESCENDANTS
    threadLayout.clipChildren = false
    threadLayout.clipToPadding = false
    recycler.isFocusable = false
    recycler.isFocusableInTouchMode = false
    recycler.descendantFocusability = FOCUS_BLOCK_DESCENDANTS

    background = ChatWallpaperDrawable(colors.background, colors.tint, resources.displayMetrics.density)
    recycler.layoutManager = layoutManager
    recycler.adapter = adapter

    replyBar.addView(
      replyLabel,
      LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
    )
    replyBar.addView(replyClear)
    replyClear.setOnClickListener {
      replyPreviewLocal = null
      setReplyPreview("", force = true)
      onClearReply(emptyMap<String, Any>())
    }

    // Reply grows only the text column; actions never wrap or shift horizontally.
    messageColumn.addView(replyBar)
    composerInputRow.addView(input)
    messageColumn.addView(composerInputRow)
    composerRow.addView(messageColumn)
    // Stack expansion above attachment. The bottom action row stays aligned
    // with Send as the editor grows, and expansion never steals text width.
    composerRow.addView(LinearLayout(context).apply {
      orientation = LinearLayout.VERTICAL
      gravity = Gravity.CENTER_HORIZONTAL
      addView(expandComposerButton)
      addView(attachButton)
    }, LinearLayout.LayoutParams(dp(36), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
      gravity = Gravity.BOTTOM
      marginEnd = dp(4)
    })
    composerRow.addView(sendButton)
    inputShell.addView(
      composerRow,
      LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
    )
    composerShell.addView(inputShell)
    composerShell.addView(homeGap)

    recyclerHost.addView(recycler)
    recyclerHost.addView(loadingBubbles, FrameLayout.LayoutParams(-1, -1))
    recyclerHost.addView(unreadChip)
    recyclerViewport.addView(recyclerHost)
    threadLayout.addView(recyclerViewport)
    threadLayout.addView(nativeHeader, 0)
    threadLayout.addView(friendWarning, 1)
    threadLayout.addView(composerShell)
    threadLayout.addView(imeSpacer)
    addView(threadLayout)
    // An empty-state hint belongs to the fixed screen, not the IME-resized
    // message sheet. Otherwise its CENTER gravity moves it twice per cycle.
    addView(statusLabel)
    buildMenuCells(includeSave = false)
    applyHeaderColors()

    unreadChip.setOnClickListener {
      jumpToNativeTail()
      onUnreadJump(emptyMap<String, Any>())
    }

    applyComposerColors()
    updateSendEnabled()

    listOf(sendButton, attachButton, replyClear, expandComposerButton).forEach { applyPressFeedback(it) }
    sendButton.setOnClickListener { submit() }
    attachButton.setOnClickListener {
      Log.i(TAG, "attachButton click enabled=$attachEnabled sendDisabled=$sendDisabled panelVisible=$attachmentPanelVisible closing=$attachmentClosing")
      if (attachEnabled && !sendDisabled) {
        toggleAttachmentPanel()
      }
    }
    input.setOnClickListener {
      requestComposerFocus(showIme = true)
    }
    input.setOnFocusChangeListener { _, hasFocus ->
      if (hasFocus) {
        // System may show IME without our click path — always clear latch + poll.
        showIme()
      } else if (mediaKeepsImeHidden || attachmentPanelVisible) {
        // Let the real IME close animation retract the list and composer together.
      } else {
        commitImeHidden()
      }
    }
    inputShell.beforeTouch = ::resumeComposerIme
    inputShell.beforeBack = ::handleComposerBack
    inputShell.onSend = ::submit
    input.addTextChangedListener(SimpleTextWatcher { updateSendEnabled() })
    input.addTextChangedListener(SimpleTextWatcher {
      input.post { updateExpandComposerButton() }
    })
    expandComposerButton.setOnClickListener { showExpandedComposer() }

    recycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
      override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
        when (newState) {
          RecyclerView.SCROLL_STATE_DRAGGING -> {
            historyGestureActive = true
            chatViewport.position.interrupt()
          }
          RecyclerView.SCROLL_STATE_IDLE -> historyGestureActive = false
          RecyclerView.SCROLL_STATE_SETTLING -> Unit
        }
      }

      override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
        if (historyGestureActive && dy > 0 && !recyclerView.canScrollVertically(1)) {
          unreadAnchorPending = false
        }
        updateUnreadChip()
        updateInlineVideoOverlay()
        if (dy > 0 && historyGestureActive && nativeHasNewerWindow && !nativeSessionLoading &&
          layoutManager.findLastVisibleItemPosition() >= adapter.itemCount - 8) {
          val config = sessionConfiguration() ?: return
          historyGestureActive = false
          config.put("unreadWindowAfter", NativeUnreadWindowPolicy.extend(config.optInt("unreadWindowAfter", NativeUnreadWindowPolicy.AFTER)))
          setNativeSessionConfig(config.toString())
          return
        }
        if (dy >= 0 || !historyGestureActive) return
        val first = layoutManager.findFirstVisibleItemPosition()
        // Ask JS for the next page well before the finger reaches the hard top.
        // Text rows are compact, so eight rows were not a full viewport on Mi11.
        if (first <= HISTORY_PREFETCH_THRESHOLD_ROWS && startReachedArmed) {
          startReachedArmed = false
          // Prepending a page also dispatches scroll deltas. One real gesture
          // gets one page; another page requires the next DRAGGING transition.
          historyGestureActive = false
          historyPageRequestedAt = SystemClock.uptimeMillis()
          recyclerView.removeCallbacks(historyRequestFallback)
          // Only a failed/empty JS request needs this safety net. A successful
          // prepend rearms immediately in applyMessages below.
          recyclerView.postDelayed(historyRequestFallback, HISTORY_REQUEST_FALLBACK_MS)
          Log.i(
            TAG,
            "history request first=$first last=${layoutManager.findLastVisibleItemPosition()} n=${adapter.itemCount}",
          )
          val config = sessionConfiguration()
          if (config != null) {
            if (config.optString("unreadWindowAnchorId").isNotBlank()) {
              config.put("unreadWindowBefore", NativeUnreadWindowPolicy.extend(config.optInt("unreadWindowBefore", NativeUnreadWindowPolicy.BEFORE)))
            } else {
              nativeHistoryWindowSize = maxOf(nativeHistoryWindowSize, config.optInt("windowSize", 12)) + 50
              config.put("windowSize", nativeHistoryWindowSize)
            }
            setNativeSessionConfig(config.toString())
          } else onStartReached(emptyMap<String, Any>())
        }
      }
    })

    // Insets animation is authoritative; this listener supplies settled system
    // bar geometry and a fallback signal on MIUI builds without progress frames.
    ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
      val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
      if (nav > 0) navInset = nav
      val nextNavOverlap = bottomInsetOverlap(nav)
      if (nextNavOverlap != null && nextNavOverlap != navOverlap) {
        navOverlap = nextNavOverlap
        applyImeLift(animated = false)
      }
      // Don't latch "IME gone" from a transient focused Pixel frame.
      if (!imeAnimationPending &&
        !imeAnimationRunning &&
        !imeOpeningGrace &&
        !insets.isVisible(WindowInsetsCompat.Type.ime()) &&
        !input.hasFocus()
      ) {
        imeHiddenLatch = true
      }
      if (!imeAnimationRunning) recomputeKeyboardHeight(layoutRoot)
      insets
    }
    ViewCompat.setWindowInsetsAnimationCallback(
      this,
      object : WindowInsetsAnimationCompat.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
        override fun onPrepare(animation: WindowInsetsAnimationCompat) {
          super.onPrepare(animation)
          if (animation.typeMask and WindowInsetsCompat.Type.ime() != 0) {
            cancelTailMotion()
            removeCallbacks(imeControllerSettle)
            imeAnimationPending = false
            removeCallbacks(imeAnimationPendingTask)
            imeAnimationRunning = true
            imeWiaProgressFrames = 0
            imeWiaStartLift = keyboardHeight
            imeWiaLastLift = keyboardHeight
            imeWiaPeakLift = 0
            // Navigation can dispatch a prepare/end pair while the IME stays
            // hidden. Defer a zero-lift opening until the first positive frame;
            // the zero-to-zero close path can otherwise corrupt a short list's
            // saved RecyclerView anchor.
            if (imeWiaStartLift > 1 || imeSpacer.height > 1 ||
              kotlin.math.abs(composerShell.translationY) > 1f ||
              kotlin.math.abs(recyclerHost.translationY) > 1f) {
              beginImeMotion()
            }
            liftAnimator?.cancel()
            liftAnimator = null
          }
        }

        override fun onProgress(
          insets: WindowInsetsCompat,
          runningAnimations: MutableList<WindowInsetsAnimationCompat>,
        ): WindowInsetsCompat {
          if (runningAnimations.none { it.typeMask and WindowInsetsCompat.Type.ime() != 0 }) {
            return insets
          }
          imeAnimationPending = false
          removeCallbacks(imeAnimationPendingTask)
          imeAnimationRunning = true
          imeWiaProgressFrames += 1
          val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
          if (nav > 0) navInset = nav
          bottomInsetOverlap(nav)?.let { navOverlap = it }
          // Skip homeGap reflow during IME motion: spacer/list already track the
          // keyboard via translation, and a mid-animation layout thrash jitters rows.
          // Window Insets are window-relative, but this view can underlap the
          // bars (Pixel) or already end above them (MIUI). Window-coordinate
          // geometry makes both layouts land exactly on the IME top edge.
          val overlap = imeLiftFromGeometry(insets)
            ?: imeLiftFromVisibleFrame()
            ?: (insets.getInsets(WindowInsetsCompat.Type.ime()).bottom - nav).coerceAtLeast(0)
          // A zero first/last frame is part of the animation, not a definitive
          // hidden state. Commit that latch only after the IME animation ends.
          imeHiddenLatch = false
          imeWiaLastLift = overlap
          if (overlap > imeWiaPeakLift) imeWiaPeakLift = overlap
          if (overlap > dp(48)) lastGoodKeyboardHeight = overlap
          keyboardHeight = overlap
          // Move list + composer as one sheet. Commit the final viewport only
          // after the platform animation ends, avoiding per-frame re-layout.
          if (overlap > 1 && !imeMotionInFlight) beginImeMotion()
          if (imeMotionInFlight) updateImeMotion(overlap)
          return insets
        }

        override fun onEnd(animation: WindowInsetsAnimationCompat) {
          if (animation.typeMask and WindowInsetsCompat.Type.ime() != 0) {
            imeAnimationPending = false
            removeCallbacks(imeAnimationPendingTask)
            imeAnimationRunning = false
            val hadWiaFrames = imeWiaProgressFrames > 0
            val priorGood = maxOf(lastGoodKeyboardHeight, imeWiaPeakLift, keyboardHeight)
            val finalInsets = ViewCompat.getRootWindowInsets(this@NativeChatThreadView)
            val geometryLift = finalInsets?.let { imeLiftFromGeometry(it) } ?: 0
            val imeBottom = finalInsets?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
            val visibleFrameLift = imeLiftFromVisibleFrame() ?: 0
            val platformVisible =
              finalInsets?.isVisible(WindowInsetsCompat.Type.ime()) == true && imeBottom > dp(48)
            // Use the view-local composer→IME distance whenever possible.
            // A raw window inset includes the Stack header offset and can
            // over-lift this child view by that entire amount.
            val settledLift = when {
              geometryLift > dp(48) -> geometryLift
              visibleFrameLift > dp(48) -> visibleFrameLift
              else -> (imeBottom - navInset).coerceAtLeast(0)
            }
            val threshold = dp(48)
            val closingCurve =
              hadWiaFrames && imeWiaStartLift > threshold && imeWiaLastLift <= threshold
            // Pixel can end WIA with a false zero while Gboard is still up
            // (agent.69 / screenshot: composer under keyboard). While focused,
            // preserve an opening curve's peak, but never revive a curve that
            // demonstrably moved from open to closed.
            val focusedOpen =
              !closingCurve && input.hasFocus() && !imeDismissRequested && priorGood > threshold &&
                (hadWiaFrames || imeFromJs > threshold)
            val open =
              !closingCurve && !imeDismissRequested &&
                (platformVisible || settledLift > threshold || focusedOpen)
            val target =
              when {
                !open -> 0
                settledLift > threshold -> settledLift
                priorGood > threshold -> priorGood
                else -> 0
              }
            imeHiddenLatch = !open
            imeWiaOwnsCurrentKeyboard = hadWiaFrames && open
            imeOpeningGrace = false
            zeroMeasureStreak = 0
            if (open) {
              lastGoodKeyboardHeight = target
              // Keep a light poll so a stuck-under-IME state can self-heal after
              // suppress; do not invent %-of-screen estimates.
              if (target <= threshold) startFocusImePoll() else stopFocusImePoll()
            } else {
              lastGoodKeyboardHeight = 0
              stopFocusImePoll()
            }
            estimateHeight = 0
            keyboardHeight = target
            // Some OEMs deliver prepare/end but no native progress frames.
            // If KC is still on its curve, hand it the same transaction instead
            // of first snapping to the final native inset and moving back again.
            val controllerInFlight = !hadWiaFrames && imeFromJsUpdatedAt > 0L &&
              SystemClock.uptimeMillis() - imeFromJsUpdatedAt < IME_CONTROLLER_FRAME_PRIORITY_MS &&
              kotlin.math.abs(imeFromJs - target) > 1
            if (target <= 1 && !imeMotionInFlight) {
              // No lift was applied during this callback; avoid a zero-to-zero
              // viewport commit that can turn a retained anchor into a large
              // negative offset on a short conversation.
              recyclerHost.translationY = 0f
              composerShell.translationY = 0f
              appliedLift = 0f
              imeCommittedListTravel = 0
              imeMotionShortChat = false
              releaseImeSheet()
              Log.i(TAG, "imeWiaEnd ignored zero-motion viewport rows=${adapter.itemCount}")
            } else if (controllerInFlight) {
              if (!imeMotionInFlight) beginImeMotion()
              keyboardHeight = imeFromJs
              updateImeMotion(imeFromJs)
              postDelayed(imeControllerSettle, IME_CONTROLLER_SETTLE_MS)
            } else {
              if (target > 1 && !imeMotionInFlight) beginImeMotion()
              finishImeMotion(target)
            }
            if (open && (!hadWiaFrames || imeWiaStartLift > threshold)) scheduleImeCloseProbe()
            Log.i(
              TAG,
              "imeWiaEnd open=$open target=$target settled=$settledLift peak=$imeWiaPeakLift prior=$priorGood geom=$geometryLift frame=$visibleFrameLift imeBottom=$imeBottom visible=$platformVisible frames=$imeWiaProgressFrames controllerHandoff=$controllerInFlight",
            )
            // Suppress competing animates; recovery from lift=0 is still allowed.
            imeAssistSuppressUntil =
              if (controllerInFlight) 0L else SystemClock.uptimeMillis() + if (hadWiaFrames) 220L else 80L
            if (!open) imeDismissRequested = false
            imeWiaProgressFrames = 0
            imeWiaStartLift = 0
            imeWiaLastLift = 0
            imeWiaPeakLift = 0
          }
          super.onEnd(animation)
        }
      },
    )
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    removeCallbacks(headerPresenceTick); post(headerPresenceTick)
    scheduleInitialLayoutReadyIfNeeded()
    val imeVisibleOnAttach = ViewCompat.getRootWindowInsets(this)
      ?.isVisible(WindowInsetsCompat.Type.ime()) == true
    if (!imeVisibleOnAttach) resetImeViewportForChatEntry()
    updateNativeChangeSubscription()
    Log.i(
      "LLCHAT_THREAD",
      "attached view=${System.identityHashCode(this)} parentChain=${diagnosticParentChain()} " +
        "size=${width}x${height} visibility=$visibility rows=${adapter.itemCount} windowToken=${windowToken != null}",
    )
    inputConnectionNeedsRestart = true
    recycler.itemAnimator = messageAnimator
    val activity = findActivity()
    if (activity != null) {
      attachLayoutLift(activity)
      // Do not change the Activity window mode just because Chat was pushed.
      // Native-stack animates this screen while the window is shared with the
      // underlay; adjustResize -> adjustNothing here forces a window/insets
      // relayout on every entry and can flash the entire surface. Claim the
      // window only when the IME is already visible (e.g. handoff from search).
      val imeVisible = ViewCompat.getRootWindowInsets(this)
        ?.isVisible(WindowInsetsCompat.Type.ime()) == true
      if (imeVisible) claimWindowForChatIme(activity)
    }
    ViewCompat.requestApplyInsets(this)
  }

  override fun onWindowVisibilityChanged(visibility: Int) {
    super.onWindowVisibilityChanged(visibility)
    // Android may invoke this during View construction, before field initialization.
    if (isAttachedToWindow) updateNativeChangeSubscription()
  }

  private fun updateNativeChangeSubscription() {
    if (isAttachedToWindow && windowVisibility == View.VISIBLE) {
      NativeChatChanges.subscribeWithMessage(this, context) changes@{ sentConversationId, sentMessageId ->
        val currentId = sessionConfiguration()?.optString("conversationId")
        if (!sentConversationId.isNullOrBlank() && sentConversationId != currentId) return@changes
        if (!sentConversationId.isNullOrBlank() && !sentMessageId.isNullOrBlank() &&
          currentId == sentConversationId) {
          if (nativeHasNewerWindow) {
            jumpToNativeTail()
            return@changes
          }
          pinNativeOutgoingMessage(sentMessageId)
        }
        refreshNativeHistory()
        refreshNativeGroupSubtitle()
      }
      NativeChatChanges.subscribeFileProgress(this) { updates -> adapter.updateFileProgress(updates) }
      NativeDiscoverySnapshot.subscribe(nativeGroupSummaryListener)
      refreshNativeGroupSubtitle()
    } else {
      NativeChatChanges.unsubscribe(this)
      NativeDiscoverySnapshot.unsubscribe(nativeGroupSummaryListener)
    }
  }

  private fun refreshNativeGroupSubtitle() {
    val config = sessionConfiguration() ?: return
    val conversationId = config.optString("conversationId")
    if (!conversationId.startsWith("group:")) return
    if (!isAttachedToWindow) return
    groupSummaryDirty = true
    if (groupSummaryInFlight) return
    groupSummaryMain.removeCallbacks(groupSummaryTask)
    val delay = (500L - (SystemClock.uptimeMillis() - groupSummaryLastStartedAt)).coerceAtLeast(0L)
    if (delay == 0L) runNativeGroupSubtitleRefresh()
    else groupSummaryMain.postDelayed(groupSummaryTask, delay)
  }

  private fun runNativeGroupSubtitleRefresh() {
    if (!isAttachedToWindow || !groupSummaryDirty || groupSummaryInFlight) return
    val conversationId = sessionConfiguration()?.optString("conversationId")
    if (conversationId == null || !conversationId.startsWith("group:")) {
      groupSummaryDirty = false
      return
    }
    groupSummaryDirty = false
    groupSummaryInFlight = true
    groupSummaryLastStartedAt = SystemClock.uptimeMillis()
    val appContext = context.applicationContext
    NativeChatSessionStore.executeMaintenance {
      val summary = runCatching {
        NativeChatSessionStore.groupPresenceSummaryForConversation(appContext, conversationId)
      }.getOrNull()
      groupSummaryMain.post {
        groupSummaryInFlight = false
        if (summary != null && isAttachedToWindow && sessionConfiguration()?.optString("conversationId") == conversationId) {
          setNativeGroupHeaderSummary(summary.first, summary.second)
        }
        if (groupSummaryDirty) refreshNativeGroupSubtitle()
      }
    }
  }

  private fun refreshNativeHistory() {
    if (profileContextOnly || !isShown || nativeSessionConfig == null) return
    if (nativeSessionLoading || adapter.visualTransitionInProgress) { nativeRefreshPending = true; return }
    val config = sessionConfiguration() ?: return
    config.put("nativeRevision", SystemClock.elapsedRealtimeNanos().toString())
    setNativeSessionConfig(config.toString())
  }

  private fun jumpToNativeTail() {
    val config = sessionConfiguration() ?: return
    unreadAnchorPending = false
    nativeLocalTarget = null
    ignoreExternalTarget = true
    nativeTailAfterReady = true
    config.remove("targetMessageId")
    config.remove("unreadWindowAnchorId")
    config.remove("unreadWindowBefore")
    config.remove("unreadWindowAfter")
    config.put("forceTail", true)
    nativeHistoryWindowSize = 64
    config.put("windowSize", 64)
    setNativeSessionConfig(config.toString())
  }

  private fun drainNativeRefresh() {
    if (!nativeRefreshPending || adapter.visualTransitionInProgress) return
    nativeRefreshPending = false
    val owner = nativeSessionGeneration
    post { if (owner == nativeSessionGeneration) refreshNativeHistory() }
  }

  override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
    super.onWindowFocusChanged(hasWindowFocus)
    if (!hasWindowFocus) {
      val hostIsResumed = (findActivity() as? LifecycleOwner)?.lifecycle?.currentState
        ?.isAtLeast(Lifecycle.State.RESUMED) == true
      if (videoDialog?.isShowing == true && hostIsResumed) {
        // A visible media Dialog takes focus from its chat view by design.
        // That is not an app-background event and must not pause autoplay.
        Log.i(TAG, "video host lost focus to visible preview; keep playback")
      } else {
        videoPlayer?.let { player ->
          resumeVideoOnFocus = player.isPlaying
          activeVideoUri?.let { videoPositionsMs[it] = player.currentPosition.coerceAtLeast(0L) }
          player.pause()
        }
        audioPlayer?.pause()
      }
    } else if (videoDialog?.isShowing == true) {
      if (resumeVideoOnFocus) videoPlayer?.play()
      resumeVideoOnFocus = false
    }
    if (hasWindowFocus && attachmentPanelVisible) sharedAttachmentPanel.refreshPermissions()
  }

  private fun toggleAttachmentPanel() {
    if (attachmentPanelVisible) {
      closeAttachmentPanel(showIme = false)
      return
    }
    openAttachmentOverlay()
  }

  private fun openAttachmentOverlay() {
    if (actionPopup != null) hideNativeActionMenu()
    sharedAttachmentPanel.show(colors.attachmentPalette(), ::dismissImeForMedia)
  }

  private fun closeAttachmentPanel(showIme: Boolean, animated: Boolean = true, restoreComposer: Boolean = true) {
    if (!attachmentPanelVisible && !attachmentClosing) {
      if (showIme) requestComposerFocus(showIme = true)
      return
    }
    sharedAttachmentPanel.dismiss(animated, restoreComposer) {
      if (restoreComposer && showIme) requestComposerFocus(showIme = true)
    }
  }

  /**
   * Same cadence as text submit: emit the event on this tap, do I/O later.
   * JS persistOutgoingChatFile already copies into app storage — do not block
   * the bubble on a second native copy of the whole file.
   */
  private fun exportGalleryAsset(asset: GalleryAsset, album: ChatMediaAlbum? = null) {
    val uri = asset.uri.toString()
    Log.i(TAG, "attachGalleryAsset selected mime=${asset.mime.substringBefore('/')}")
    onAttach(
      mapOf(
        "action" to "asset",
        "uri" to uri,
        "name" to asset.name,
        "mimeType" to asset.mime,
        "size" to asset.size.toDouble(),
        "width" to asset.width,
        "height" to asset.height,
        "album" to album?.json()?.toString(),
      ),
    )
    if (asset.mime.startsWith("image/", ignoreCase = true) ||
      asset.mime.startsWith("video/", ignoreCase = true)
    ) {
      mediaThumbExecutor.execute {
        MediaBitmapCache.load(context, uri)
      }
    }
  }

  override fun onDetachedFromWindow() {
    removeCallbacks(headerPresenceTick)
    cancelInitialLayoutListener()
    selectionDialog?.dismiss()
    selectionDialog = null
    cancelTextHandoffs()
    NativeChatChanges.unsubscribe(this)
    NativeDiscoverySnapshot.unsubscribe(nativeGroupSummaryListener)
    groupSummaryMain.removeCallbacks(groupSummaryTask)
    groupSummaryDirty = false
    val detachStartedAt = SystemClock.uptimeMillis()
    Log.i(
      "LLCHAT_THREAD",
      "detaching view=${System.identityHashCode(this)} parentChain=${diagnosticParentChain()} " +
        "size=${width}x${height} visibility=$visibility rows=${adapter.itemCount} windowToken=${windowToken != null}",
    )
    // Native-stack keeps the Activity window while replacing this route. End
    // this EditText's IME session before its view token becomes invalid, or
    // Gboard can stay visible while writing to an inactive InputConnection.
    val inputMethodManager =
      context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
    if (softInputOwnerToken != 0L && activeSoftInputOwner == softInputOwnerToken) {
      inputMethodManager?.hideSoftInputFromWindow(input.windowToken, 0)
    }
    input.clearFocus()
    inputConnectionNeedsRestart = true
    hideNativeActionMenu()
    videoDialog?.dismiss()
    videoDialog = null
    audioDialog?.dismiss()
    audioDialog = null
    fileDialog?.dismiss()
    fileDialog = null
    imageDialog?.dismiss()
    imageDialog = null
    imageOpenGeneration++
    clearInlineVideo(savePosition = true)
    stopFocusImePoll()
    removeCallbacks(imeCloseProbe)
    imeCloseProbeScheduled = false
    removeCallbacks(imeHiddenSettle)
    removeCallbacks(imeControllerSettle)
    adapter.discardSessionUpdates()
    messageUpdates.reset()
    nativeRefreshPending = false
    recycler.removeCallbacks(refreshBubbleColorsTask)
    recycler.removeCallbacks(historyRequestFallback)
    chatOwnerEpoch++
    chatViewport.reset()
    liftAnimator?.cancel()
    liftAnimator = null
    closeAttachmentPanel(showIme = false, animated = false, restoreComposer = false)
    resetImeViewportForChatEntry()
    removeCallbacks(imeAnimationPendingTask)
    imeAnimationPending = false
    imeAnimationRunning = false
    imeMotionInFlight = false
    releaseImeSheet()
    clearOpenAnchorResolver()
    chatList.cancel()
    clearLoadingBubbles()
    recyclerHost.animate().cancel()
    detachLayoutLift()
    val activity = findActivity()
    val restore = previousSoftInputMode
    val restoreOwnerToken = softInputOwnerToken
    if (activity != null && restore != null) {
      // A window-mode change forces a complete inset/layout traversal. Running
      // it synchronously inside native-stack detach steals a frame from the pop
      // animation and makes the RN conversation list hitch on reveal. Restore
      // after two display frames, when the outgoing screen is already gone.
      val window = (hostWindow ?: activity.window)
      val decor = window.decorView
      decor.postOnAnimation {
        decor.postOnAnimation {
          // A newly attached chat has already claimed the window and set its own
          // mode. Never let this outgoing instance overwrite that newer owner.
          if (activeSoftInputOwner == restoreOwnerToken) {
            activeSoftInputOwner = 0L
            if (window.attributes.softInputMode != restore) {
              window.setSoftInputMode(restore)
            }
            Log.i(TAG, "softInputMode restored deferred")
          }
        }
      }
    }
    previousSoftInputMode = null
    softInputOwnerToken = 0L
    super.onDetachedFromWindow()
    Log.i(TAG, "detached cleanupMs=${SystemClock.uptimeMillis() - detachStartedAt}")
  }

  private fun attachLayoutLift(activity: Activity) {
    detachLayoutLift()
    val root = (hostWindow ?: activity.window)?.decorView ?: return
    layoutRoot = root
    val listener =
      ViewTreeObserver.OnGlobalLayoutListener {
        recomputeKeyboardHeight(root)
      }
    layoutListener = listener
    root.viewTreeObserver.addOnGlobalLayoutListener(listener)
    root.post { recomputeKeyboardHeight(root) }
  }

  private fun diagnosticParentChain(): String {
    val names = mutableListOf<String>()
    var current: ViewParent? = parent
    while (current != null && names.size < 10) {
      names += current.javaClass.simpleName
      current = (current as? View)?.parent
    }
    return names.joinToString(">>").ifEmpty { "none" }
  }

  private fun detachLayoutLift() {
    val root = layoutRoot
    val listener = layoutListener
    if (root != null && listener != null) {
      val vto = root.viewTreeObserver
      if (vto.isAlive) {
        vto.removeOnGlobalLayoutListener(listener)
      }
    }
    layoutRoot = null
    layoutListener = null
  }

  /**
   * Telegram SizeNotifierFrameLayout.measureKeyboardHeight pattern:
   *   usable = rootH - statusBar - navInset
   *   keyboard = usable - visibleFrameHeight
   * Plus WindowInsets Type.ime() when the platform reports it (Pixel does).
   *
   * Single owner: Android native insets/visible-frame geometry. Opening grace
   * only bridges OEMs that omit intermediate WindowInsetsAnimation frames.
   */
  private fun recomputeKeyboardHeight(root: View?) {
    // WindowInsetsAnimation.onProgress owns every intermediate frame. Global
    // layout and assist callbacks must not fight it (Pixel double jitter).
    if (imeAnimationPending || imeAnimationRunning) return
    // MIUI can dispatch a global-layout/insets callback between two
    // KeyboardController animation frames. Applying its endpoint there makes
    // the list briefly jump ahead, then snap back to the next keyboard frame.
    // Let the controller's continuously animated height own this short window.
    if (input.hasFocus() && imeFromJs > dp(48) &&
      SystemClock.uptimeMillis() - imeFromJsUpdatedAt < IME_CONTROLLER_FRAME_PRIORITY_MS
    ) return
    val r = root ?: layoutRoot
    var measured = 0
    var imeBottom = 0
    if (r != null) {
      val rootInsets = ViewCompat.getRootWindowInsets(r)
      if (rootInsets != null) {
        val nav = rootInsets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
        if (nav > 0) navInset = nav
        bottomInsetOverlap(nav)?.let { navOverlap = it }
        imeBottom = rootInsets.getInsets(WindowInsetsCompat.Type.ime()).bottom
        imeLiftFromGeometry(rootInsets)?.let { measured = it }
        // Only latch "hidden" when IME is clearly gone. Pixel can flip
        // isVisible=false for a beat ~2s after first open while Gboard is still
        // up — latching then sinks the list and it bounces back (agent.66 §2).
        val imeClearlyGone =
          !rootInsets.isVisible(WindowInsetsCompat.Type.ime()) && imeBottom <= dp(48)
        if (imeClearlyGone && !imeOpeningGrace && !input.hasFocus()) {
          imeHiddenLatch = true
          measured = 0
        }
      }
      // Older MIUI versions can omit Type.ime while the keyboard is visible.
      // Keep the visible-frame formula only as a fallback; it must not override
      // the exact per-view/window geometry above.
      if (measured <= dp(48) && !imeHiddenLatch) {
        measured = imeLiftFromVisibleFrame() ?: measureKeyboardHeightTelegram(r)
      }
    }

    val threshold = dp(48)
    val next =
      when {
        measured > threshold -> {
          zeroMeasureStreak = 0
          imeHiddenLatch = false
          imeOpeningGrace = false
          estimateHeight = 0
          lastGoodKeyboardHeight = measured
          measured
        }
        // Insets still report an IME band — never retract on a bad measure frame.
        imeBottom > threshold -> {
          zeroMeasureStreak = 0
          imeHiddenLatch = false
          val lift =
            measured.takeIf { it > threshold }
              ?: (imeBottom - navInset).coerceAtLeast(0).takeIf { it > threshold }
              ?: lastGoodKeyboardHeight
          if (lift > threshold) lastGoodKeyboardHeight = lift
          lift
        }
        // Opening grace: wait for WIA / KC / measure — keep last good, never
        // invent a %-of-screen guess (that was the first Pixel bounce).
        imeOpeningGrace &&
          input.hasFocus() &&
          !imeHiddenLatch &&
          focusPollTicks in 1..20 -> {
          when {
            imeFromJs > threshold -> {
              lastGoodKeyboardHeight = imeFromJs
              imeFromJs
            }
            lastGoodKeyboardHeight > threshold -> lastGoodKeyboardHeight
            else -> keyboardHeight
          }
        }
        imeHiddenLatch -> {
          zeroMeasureStreak = 0
          0
        }
        // Tolerate two transient zero frames while focused, then trust native
        // geometry. Retaining lastGood indefinitely is what left MIUI lifted
        // after a gesture/back dismissal.
        input.hasFocus() && lastGoodKeyboardHeight > threshold -> {
          zeroMeasureStreak += 1
          if (zeroMeasureStreak <= 2) lastGoodKeyboardHeight else 0
        }
        else -> {
          zeroMeasureStreak = 0
          estimateHeight = 0
          lastGoodKeyboardHeight = 0
          0
        }
      }

    // MIUI may omit KeyboardController's final zero even after native geometry
    // has been closed for several layout frames. Finish the same close path as
    // BACK/KC so a cancelled spacer animator cannot leave the composer floating.
    if (next == 0 && !imeOpeningGrace && imeBottom <= threshold &&
      (!imeHiddenLatch || keyboardHeight != 0) &&
      (keyboardHeight != 0 || imeSpacer.height > 1 || imeSpacer.layoutParams.height > 1 ||
        composerShell.translationY != 0f)) {
      commitImeHidden()
      return
    }
    if (next == keyboardHeight) return
    val recoveringUnderIme = keyboardHeight <= threshold && next > threshold && input.hasFocus()
    if (imeAssistSuppressUntil != 0L &&
      SystemClock.uptimeMillis() < imeAssistSuppressUntil &&
      !recoveringUnderIme
    ) {
      return
    }
    keyboardHeight = next
    // Recovery snaps; other endpoint changes on MIUI may blend.
    applyImeLift(animated = !recoveringUnderIme)
  }

  /**
   * KeyboardController assist for OEMs that omit WindowInsetsAnimation progress
   * (notably MIUI). Pixel already has WIA — never apply KC on top of it.
   */
  fun setKeyboardHeightDp(heightDp: Double) {
    imeFromJsUpdatedAt = SystemClock.uptimeMillis()
    // react-native-keyboard-controller emits heights in React Native points
    // (dp), while native insets and View coordinates below are physical px.
    val reportedHeight =
      (heightDp * resources.displayMetrics.density + 0.5).toInt().coerceAtLeast(0)
    // KeyboardController reports a window-level keyboard height. This view is
    // laid out below the native Stack header, so translating it by that whole
    // height can overshoot and leave the composer floating high on MIUI (where
    // WindowInsetsAnimation is often absent). Prefer the measured distance
    // from this composer's resting position to the visible keyboard edge.
    val rootInsets = if (reportedHeight > 0) ViewCompat.getRootWindowInsets(this) else null
    val windowNavInset = rootInsets?.getInsets(WindowInsetsCompat.Type.navigationBars())?.bottom
      ?.takeIf { it > 0 } ?: navInset
    val estimatedLocalLift = (reportedHeight - windowNavInset).coerceAtLeast(0)
    // RootWindowInsets can already expose the final height while KC is still
    // reporting its intermediate curve. Convert KC's own height using the same
    // resting composer coordinates; substituting the final inset here skips
    // ahead and then rebounds on the next progress frame.
    val next =
      if (reportedHeight == 0) 0
      else imeLiftFromWindowHeight(reportedHeight) ?: estimatedLocalLift
    // KeyboardController is process-global and can replay the previous route's
    // last height. A chat with no focused composer must always start unlifted.
    if (next > 0 && !input.hasFocus() && !attachmentPanelVisible) {
      imeFromJs = 0
      return
    }
    if (imeAnimationRunning || imeAnimationPending) {
      imeFromJs = next
      return
    }
    if (imeWiaOwnsCurrentKeyboard && reportedHeight > 0) {
      // Pixel's JS keyboard controller can replay a window-level height after
      // WIA settles. Its coordinate origin differs and used to lift the composer
      // a second time; native insets remain authoritative until IME closes.
      imeFromJs = next
      return
    }
    val recoveringUnderIme =
      next > dp(48) && keyboardHeight <= dp(48) && input.hasFocus()
    if (imeAssistSuppressUntil != 0L &&
      SystemClock.uptimeMillis() < imeAssistSuppressUntil &&
      !recoveringUnderIme
    ) {
      imeFromJs = next
      return
    }
    if (next > 0) {
      removeCallbacks(imeCloseProbe)
      imeCloseProbeScheduled = false
      imeCloseProbeAttempts = 0
      imeHiddenLatch = false
      imeDismissRequested = false
      if (next != imeFromJs) {
        imeFromJs = next
        lastGoodKeyboardHeight = next
        Log.i(TAG, "keyboardHeightPx=$next")
      }
      if (next != keyboardHeight) {
        liftAnimator?.cancel()
        liftAnimator = null
        keyboardHeight = next
        // One transaction for the complete curve. A begin/finish on every
        // progress frame repeatedly resized/rebound RecyclerView (MIUI jitter).
        if (!imeMotionInFlight) beginImeMotion()
        updateImeMotion(next)
        removeCallbacks(imeControllerSettle)
        postDelayed(imeControllerSettle, IME_CONTROLLER_SETTLE_MS)
      }
      return
    }
    imeFromJs = 0
    if (imeOpeningGrace && input.hasFocus() && !imeHiddenLatch) {
      Log.i(TAG, "keyboardHeightPx=0 ignored (opening grace)")
      return
    }
    if (input.hasFocus() && !imeHiddenLatch) {
      val insets = layoutRoot?.let { ViewCompat.getRootWindowInsets(it) }
      val imeBottom = insets?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
      val geom = insets?.let { imeLiftFromGeometry(it) } ?: 0
      if (imeBottom > dp(48) || geom > dp(48)) {
        Log.i(TAG, "keyboardHeightPx=0 ignored (focused / geometry still open)")
        scheduleImeCloseProbe()
        return
      }
    }
    Log.i(TAG, "keyboardHeightPx=0 → retract")
    commitImeHidden()
  }

  private fun commitImeHidden() {
    removeCallbacks(imeControllerSettle)
    removeCallbacks(imeCloseProbe)
    imeCloseProbeScheduled = false
    imeCloseProbeAttempts = 0
    imeHiddenLatch = true
    imeOpeningGrace = false
    imeFromJs = 0
    stopFocusImePoll()
    estimateHeight = 0
    lastGoodKeyboardHeight = 0
    imeWiaOwnsCurrentKeyboard = false
    zeroMeasureStreak = 0
    val stillLifted = keyboardHeight != 0 || imeSpacer.height > 1 || imeSpacer.layoutParams.height > 1 ||
      composerShell.translationY != 0f || liftAnimator?.isRunning == true
    keyboardHeight = 0
    if (stillLifted) {
      if (imeMotionInFlight && !imeAnimationRunning &&
        SystemClock.uptimeMillis() - imeFromJsUpdatedAt < IME_CONTROLLER_FRAME_PRIORITY_MS) {
        // KC already delivered the closing curve; do not replay a fallback
        // animation after the real keyboard has reached its final zero.
        updateImeMotion(0)
        finishImeMotion(0)
      } else applyImeLift(animated = true)
      removeCallbacks(imeHiddenSettle)
      postDelayed(imeHiddenSettle, IME_FALLBACK_DURATION_MS + 32L)
    }
  }

  /** Drop keyboard-owned geometry before a chat surface is retained or reused. */
  private fun resetImeViewportForChatEntry() {
    inputShell.resetSend()
    liftAnimator?.cancel()
    liftAnimator = null
    recyclerHost.animate().cancel()
    composerShell.animate().cancel()
    val spacerLp = imeSpacer.layoutParams as? LinearLayout.LayoutParams
    if (spacerLp != null && spacerLp.height != 0) {
      spacerLp.height = 0
      imeSpacer.layoutParams = spacerLp
    }
    recyclerHost.translationY = 0f
    composerShell.translationY = 0f
    appliedLift = 0f
    imeCommittedListTravel = 0
    imeShortStartTranslation = 0f
    imeMotionStartLift = 0f
    imeMotionShortChat = false
    imeMotionInFlight = false
    imeAnimationRunning = false
    imeAnimationPending = false
    imeHiddenLatch = true
    imeDismissRequested = false
    imeWiaOwnsCurrentKeyboard = false
    imeFromJs = 0
    estimateHeight = 0
    keyboardHeight = 0
    lastGoodKeyboardHeight = 0
    imeOpeningGrace = false
    zeroMeasureStreak = 0
    imeCloseProbeAttempts = 0
    removeCallbacks(imeAnimationPendingTask)
    removeCallbacks(imeControllerSettle)
    removeCallbacks(imeHiddenSettle)
    removeCallbacks(imeCloseProbe)
    imeCloseProbeScheduled = false
  }

  /** Mirrors Telegram SizeNotifierFrameLayout.measureKeyboardHeight (pattern only). */
  private fun measureKeyboardHeightTelegram(root: View): Int {
    val rect = Rect()
    root.getWindowVisibleDisplayFrame(rect)
    if (rect.bottom == 0 && rect.top == 0) return 0

    val rootInsets = ViewCompat.getRootWindowInsets(root)
    val statusBar =
      if (rect.top != 0) {
        rootInsets?.getInsets(WindowInsetsCompat.Type.statusBars())?.top?.takeIf { it > 0 }
          ?: rect.top
      } else {
        0
      }
    val viewInset =
      rootInsets?.getInsets(WindowInsetsCompat.Type.navigationBars())?.bottom
        ?: navInset
    if (viewInset > 0) navInset = viewInset

    val rootH = root.rootView.height.coerceAtLeast(root.height)
    val usable = rootH - statusBar - viewInset
    val visible = (rect.bottom - rect.top).coerceAtLeast(0)
    return (usable - visible).coerceAtLeast(0)
  }

  /** Local composer-to-IME distance, used when OEMs omit IME window insets. */
  private fun imeLiftFromVisibleFrame(): Int? {
    if (inputShell.height <= 0) return null
    val root = layoutRoot ?: rootView
    val rect = Rect()
    root.getWindowVisibleDisplayFrame(rect)
    if (rect.bottom <= rect.top) return null
    val inputLocation = IntArray(2)
    inputShell.getLocationOnScreen(inputLocation)
    // The spacer changes the input's measured screen position. Add its actual
    // laid-out height back to recover the resting composer coordinate.
    val inputRestBottom = ImeViewportPolicy.restBottom(inputLocation[1], inputShell.height, imeSpacer.height, composerShell.translationY)
    val lift = (inputRestBottom - rect.bottom).toInt().coerceAtLeast(0)
    return lift.takeIf { it > dp(48) }
  }

  /** Actual intersection of this ExpoView with a bottom window inset. */
  private fun bottomInsetOverlap(insetBottom: Int): Int? {
    if (insetBottom <= 0) return 0
    if (height <= 0) return null
    val root = layoutRoot ?: rootView
    if (root.height <= 0) return null
    val rootLocation = IntArray(2)
    val viewLocation = IntArray(2)
    root.getLocationInWindow(rootLocation)
    getLocationInWindow(viewLocation)
    val insetTop = rootLocation[1] + root.height - insetBottom
    val viewBottom = viewLocation[1] + height
    return (viewBottom - insetTop).coerceIn(0, insetBottom)
  }

  /** Translation needed to place the composer exactly on the IME top edge. */
  private fun imeLiftFromGeometry(insets: WindowInsetsCompat): Int? {
    val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
    if (imeBottom <= 0 || !insets.isVisible(WindowInsetsCompat.Type.ime())) return 0
    return imeLiftFromWindowHeight(imeBottom)
  }

  private fun imeLiftFromWindowHeight(imeBottom: Int): Int? {
    val root = layoutRoot ?: rootView
    if (root.height <= 0 || inputShell.height <= 0) return null
    val rootLocation = IntArray(2)
    val inputLocation = IntArray(2)
    root.getLocationInWindow(rootLocation)
    inputShell.getLocationInWindow(inputLocation)
    // The input location reflects the currently laid-out spacer; remove that
    // displacement to compare against the stable resting position.
    val inputRestBottom = ImeViewportPolicy.restBottom(inputLocation[1], inputShell.height, imeSpacer.height, composerShell.translationY)
    return ImeViewportPolicy.windowHeightToLocalLift(inputRestBottom, rootLocation[1] + root.height, imeBottom)
  }

  fun setGroupMode(enabled: Boolean) {
    if (enabled) {
      groupAvatar.visibility = View.VISIBLE
      headerAvatar.visibility = View.GONE
      if (groupMode && adapter.groupMode) return
      groupMode = true
      adapter.groupMode = true
      refreshBubbleColors()
      Log.i(TAG, "groupMode=true")
      return
    }
    // Prop order: messages may infer group, then a null/false groupMode arrives
    // and used to wipe avatars. Never clear when messages already imply group.
    if (messagesImplyGroup) {
      groupAvatar.visibility = View.VISIBLE
      headerAvatar.visibility = View.GONE
      groupMode = true
      adapter.groupMode = true
      Log.i(TAG, "groupMode=false ignored (messages imply group)")
      return
    }
    if (!groupMode && !adapter.groupMode) return
    groupAvatar.visibility = View.GONE
    headerAvatar.visibility = View.VISIBLE
    groupMode = false
    adapter.groupMode = false
    refreshBubbleColors()
    Log.i(TAG, "groupMode=false")
  }

  fun setMessages(messages: List<ChatThreadMessage>) {
    // While a native session is configured, React sends revisions and actions
    // only; even the initial load bypasses full message arrays.
    if (nativeSessionConfig != null) return
    // RN can push optimistic insert + persisted id + ACK status in adjacent
    // main-thread turns. Never mutate adapter data while RecyclerView still
    // owns attached scrap from the previous layout; coalesce to the newest
    // immutable snapshot and drain after that layout has committed.
    messageUpdates.submit(messages)
    scheduleInitialLayoutReadyIfNeeded()
  }

  fun setNativeSessionConfig(rawValue: String?) {
    profileContextOnly = false
    val previous = nativeSessionConfig?.let { JSONObject(it) }
    val incoming = rawValue?.takeIf { it.isNotBlank() }?.let { JSONObject(it) }
    val sameRetainedConversation = previous != null && incoming != null &&
      previous.optString("conversationId") == incoming.optString("conversationId") &&
      previous.optString("selfIdentityId") == incoming.optString("selfIdentityId") &&
      previous.optString("targetMessageId") == incoming.optString("targetMessageId")
    val reopening = reopenRetainedSurface
    reopenRetainedSurface = false
    val openingSession = reopening || previous == null || incoming == null || !sameRetainedConversation
    if (openingSession) {
      awaitingOpeningSnapshot = incoming != null
      nativeRefreshPending = false
      adapter.discardSessionUpdates()
      messageUpdates.reset()
      if (incoming != null) ChatRenderTrace.start(if (reopening) "retained-open" else "chat-open")
      nativeHasNewerWindow = false
      pendingNativeTailId = null
      clearLoadingBubbles()
      // A retained surface can return after the keyboard window has closed.
      // Clear its IME viewport before loading another opening snapshot so a
      // stale spacer cannot move short history rows offscreen.
      resetImeViewportForChatEntry()
      nativeHistoryWindowSize = 0
      nativeLocalTarget = incoming?.optString("targetMessageId")?.takeIf { it.isNotBlank() && it != "null" }
      ignoreExternalTarget = false
      cancelTailMotion()
      cancelTextHandoffs()
      // Revoke queued work only when ownership changes. Revisions within the
      // same conversation must keep their current reading position.
      chatOwnerEpoch++
      chatViewport.reset()
      clearOpenAnchorResolver()
      scrollTargetArmed = false
      pendingScrollId = null
      pendingScrollAlign = "end"
      lastScrollTargetId = null
      lastScrollAlign = "\u0000"
      initialPositionResolved = false
      unreadAnchorPending = false
      Log.i("LLCHAT_UNREAD", "open-reset view=${System.identityHashCode(this)} session=${incoming?.optString("sessionId")?.takeLast(8) ?: "-"} " +
        "conv=${incoming?.optString("conversationId")?.takeLast(10) ?: "-"} unread=${incoming?.optInt("unreadCount", 0) ?: 0} " +
        "explicit=${incoming?.optString("targetMessageId")?.takeLast(8)?.takeIf { it.isNotBlank() && it != "null" } ?: "-"} " +
        "forceTail=${incoming?.optBoolean("forceTail") ?: false} reopening=$reopening")
    }
    if (incoming == null) {
      nativeSessionGeneration++
      nativeSessionConfig = null
      nativeSessionLoading = false
      return
    }
    nativeHistoryWindowSize = maxOf(nativeHistoryWindowSize, incoming.optInt("windowSize", 12))
    incoming.put("windowSize", nativeHistoryWindowSize)
    if (nativeLocalTarget != null) incoming.put("targetMessageId", nativeLocalTarget)
    else if (ignoreExternalTarget) incoming.remove("targetMessageId")
    val value = incoming.toString()
    if (!reopening && value == nativeSessionConfig) return
    nativeSessionConfig = value
    loadHeaderPresence(incoming?.optString("conversationId").orEmpty())
    refreshNativeGroupSubtitle()
    val generation = ++nativeSessionGeneration
    nativeSessionLoading = true
    // A configuration revision can supersede the opening query before its
    // result reaches the UI. Its successor must still resolve the first anchor.
    val firstSnapshot = awaitingOpeningSnapshot
    if (openingSession && !reopening && adapter.itemCount == 0 && !initialLayoutReadySent) {
      // Fast local reads never show a placeholder. Slow reads can enter with
      // stable bubbles while the real opening anchor is resolved offscreen.
      postDelayed({
        if (generation == nativeSessionGeneration && nativeSessionLoading &&
          adapter.itemCount == 0 && isAttachedToWindow && !initialLayoutReadySent) {
          loadingBubbles.bind(colors, groupMode)
          loadingBubbles.visibility = View.VISIBLE
          recycler.alpha = 0f
          recycler.requestLayout()
        }
      }, 80L)
      scheduleInitialLayoutReadyIfNeeded()
    }
    // A fresh native window is already gated by markReady. Synthetic rows
    // would force a second layout and a second round of media binding.
    // A retained window is staged behind the directory until the fresh query
    // succeeds. Keep its adapter so unchanged rows retain their decoded frames.
    if (openingSession && adapter.itemCount > 0) {
      if (reopening && sameRetainedConversation) {
        ChatRenderTrace.log("retain-opening-rows count=${adapter.itemCount}")
      } else setMessagesFromNativeSession(emptyList())
    }
    NativeChatSessionStore.execute {
      if (generation != nativeSessionGeneration) return@execute
      try {
        val queryStarted = SystemClock.elapsedRealtimeNanos()
        val snapshot = if (firstSnapshot) NativeChatSessionStore.loadOpeningSnapshot(context, JSONObject(value))
          else NativeChatSessionStore.load(context, JSONObject(value))
        ChatRenderTrace.log("snapshot-ready rows=${snapshot.messages.size} queryUs=${ChatRenderTrace.durationUs(queryStarted)}")
        post {
          if (generation != nativeSessionGeneration) return@post
          nativeSessionLoading = false
          awaitingOpeningSnapshot = false
          drainNativeRefresh()
          nativeAccessDenied = false
          nativeHasNewerWindow = snapshot.hasNewerWindow
          if (firstSnapshot) {
            Log.i("LLCHAT_UNREAD", "opening view=${System.identityHashCode(this)} session=${JSONObject(value).optString("sessionId").takeLast(8)} " +
              "unread=${snapshot.unreadCount} anchor=${snapshot.unreadWindowAnchorId?.takeLast(8) ?: "-"} " +
              "divider=${snapshot.messages.indexOfFirst { it.id == "sys-unread-separator" }} newer=${snapshot.hasNewerWindow} " +
              "rows=${snapshot.messages.size} explicit=${JSONObject(value).optString("targetMessageId").takeLast(8)}")
          }
          snapshot.unreadWindowAnchorId?.let { anchorId ->
            // Keep the reading anchor after mark-read changes the DB counter.
            nativeSessionConfig = JSONObject(value).put("unreadWindowAnchorId", anchorId).toString()
          }
          val conversationId = JSONObject(value).optString("conversationId")
          setProfileBlocked(snapshot.blocked)
          // Runtime presentation disables the composer until the local native
          // session is ready. Re-enable it only after a successful snapshot.
          setSendDisabled(false)
          setAttachEnabled(true)
          setHeader(snapshot.headerTitle, null, snapshot.headerAvatarId, null)
          if (snapshot.unreadWindowAnchorId == null || snapshot.unreadCount > 0) setUnreadCount(snapshot.unreadCount)
          val targetMessageId = JSONObject(value).optString("targetMessageId")
            .takeIf { it.isNotBlank() && it != "null" }
          if ((firstSnapshot || nativeTargetNeedsPosition) && targetMessageId != null) {
            nativeTargetNeedsPosition = false
            val anchor = nativeChatOpeningAnchor(
              requestedMessageId = targetMessageId,
              requestedMessageExists = snapshot.messages.any { it.id == targetMessageId || it.sourceMessageId == targetMessageId },
              unreadCount = 0,
              unreadSeparatorExists = false,
            )
            Log.i("LLCHAT_UNREAD", "opening-choice view=${System.identityHashCode(this)} align=${anchor.alignment} " +
              "target=${anchor.messageId?.takeLast(8) ?: "-"} targetIndex=${anchor.messageId?.let { id -> snapshot.messages.indexOfFirst { it.id == id || it.sourceMessageId == id } } ?: -1}")
            val actualUiId = snapshot.messages.firstOrNull {
              it.id == targetMessageId || it.sourceMessageId == targetMessageId
            }?.id
            if (actualUiId == null) {
              nativeLocalTarget = null
              nativeTargetNeedsPosition = false
              ignoreExternalTarget = true
              nativeSessionConfig = JSONObject(value).apply { remove("targetMessageId") }.toString()
            }
            setScrollToMessageId(actualUiId ?: anchor.messageId)
            setScrollAlign(anchor.alignment)
            // The same target can be requested again after an earlier locate
            // consumed its one-shot alignment, so explicitly re-arm it here.
            scrollTargetArmed = true
          } else if (firstSnapshot) {
            val anchor = nativeChatOpeningAnchor(
              requestedMessageId = null,
              requestedMessageExists = false,
              unreadCount = snapshot.unreadCount,
              unreadSeparatorExists = snapshot.messages.any { it.id == "sys-unread-separator" },
              unreadAnchorId = snapshot.unreadWindowAnchorId,
              unreadReadAnchorId = snapshot.unreadReadAnchorId,
            )
            unreadAnchorPending = snapshot.unreadCount > 0 &&
              (anchor.alignment == "bottom" || anchor.alignment == "auto-unread")
            Log.i("LLCHAT_UNREAD", "opening-choice view=${System.identityHashCode(this)} align=${anchor.alignment} " +
              "lastRead=${snapshot.unreadReadAnchorId?.takeLast(8) ?: "-"} " +
              "firstUnread=${snapshot.unreadWindowAnchorId?.takeLast(8) ?: "-"} " +
              "target=${anchor.messageId?.takeLast(8) ?: "-"} " +
              "targetIndex=${anchor.messageId?.let { id -> snapshot.messages.indexOfFirst { it.id == id || it.sourceMessageId == id } } ?: -1}")
            setScrollToMessageId(anchor.messageId)
            setScrollAlign(anchor.alignment)
          }
          if (nativeTailAfterReady) {
            nativeTailAfterReady = false
            // Wait for the new tail snapshot to commit before positioning.
            pendingNativeTailId = snapshot.messages.lastOrNull()?.id
          }
          setStatusText(if (snapshot.messages.isEmpty()) "Say hello" else "")
          setMessagesFromNativeSession(snapshot.messages)
          if (conversationId.startsWith("p2p:")) {
            NativeChatSessionStore.execute {
              runCatching { NativeChatSessionStore.ensureP2pSession(context, conversationId) }
                .onFailure { Log.w(TAG, "native P2P send session warmup failed", it) }
            }
          }
          nativeLocateAfterReady?.let { ready ->
            nativeLocateAfterReady = null
            recycler.postOnAnimation { recycler.postOnAnimation { ready() } }
          }
          scheduleInitialLayoutReadyIfNeeded()
        }
      } catch (error: Exception) {
        Log.e(TAG, "native session load failed", error)
        post {
          if (generation != nativeSessionGeneration) return@post
          nativeSessionLoading = false
          awaitingOpeningSnapshot = false
          drainNativeRefresh()
          if (firstSnapshot || adapter.indexOfId("ph-a") >= 0) setMessagesFromNativeSession(emptyList())
          nativeAccessDenied = error is NativeChatAccessException
          setSendDisabled(requestedSendDisabled)
          setAttachEnabled(attachEnabled)
          setStatusText(if (nativeAccessDenied) "Chat is not available to this identity" else "Chat history unavailable")
          val failedConversationId = runCatching { JSONObject(value).optString("conversationId") }.getOrDefault("")
          onNativeSessionError(mapOf(
            "conversationId" to failedConversationId,
            "code" to if (nativeAccessDenied) "E_NATIVE_CHAT_ACCESS" else "E_NATIVE_CHAT_STORAGE",
            "message" to (error.message ?: "SQLite open failed"),
          ))
          scheduleInitialLayoutReadyIfNeeded()
        }
      }
    }
  }

  fun setReplyToJson(value: String?) {
    replyToJson = value?.takeIf { it.isNotBlank() }
  }

  private fun setNativeReplyFromMessage(id: String, preview: String): Boolean {
    val message = adapter.messageForId(id) ?: return false
    if (message.kind == "system" || message.kind == "unread") return false
    val messageId = message.sourceMessageId?.takeIf { it.isNotBlank() } ?: message.id
    val senderId = message.senderIdentityId?.takeIf { it.isNotBlank() } ?: return false
    val replyKind = when {
      message.mediaKind == "image" -> "image"
      message.mediaKind == "video" -> "video"
      message.kind == "file" -> "file"
      else -> "text"
    }
    val body = when (replyKind) {
      "image" -> "Photo"
      "video" -> "Video"
      "file" -> message.fileName?.takeIf { it.isNotBlank() } ?: "File"
      else -> message.text.replace(Regex("\\s+"), " ").trim().ifBlank { "Message" }
    }
    val characters = body.codePoints().toArray()
    val clipped = if (characters.size > 80) String(characters, 0, 80).trimEnd() + "…" else body
    val session = sessionConfiguration()
    val selfLabel = session?.optString("selfNickname")?.trim()?.takeIf { it.isNotBlank() }
    val senderLabel = if (message.mine) selfLabel ?: message.sender?.trim()?.takeIf { it.isNotBlank() } ?: "Me" else
      message.sender?.trim()?.takeIf { it.isNotBlank() }
        ?: session?.optString("title")?.trim()?.takeIf { it.isNotBlank() }
        ?: senderId.take(8)
    replyToJson = JSONObject()
      .put("messageId", messageId)
      .put("senderIdentityId", senderId)
      .put("senderLabel", senderLabel)
      .put("preview", clipped)
      .put("kind", replyKind)
      .toString()
    setReplyPreview(preview)
    return true
  }

  fun replyFromNativeMessage(id: String): Boolean {
    val message = adapter.messageForId(id) ?: return false
    val preview = when {
      message.mediaKind == "image" -> "Photo"
      message.mediaKind == "video" -> "Video"
      message.kind == "file" -> message.fileName?.takeIf { it.isNotBlank() } ?: "File"
      else -> message.text.replace(Regex("\\s+"), " ").trim().ifBlank { "Message" }
    }
    return setNativeReplyFromMessage(id, preview)
  }

  fun currentReplyToJson(): String? = replyToJson

  fun clearReplyFromNative() {
    replyToJson = null
    replyPreviewLocal = null
    setReplyPreview("", force = true)
    onClearReply(emptyMap<String, Any>())
  }

  fun pinNativeOutgoingMessage(messageId: String) {
    if (!chatViewport.position.acceptNativeSend(messageId)) return
    setPinToEndMessageId(messageId)
    setPinToEndNonce(if (lastPinNonce == Int.MAX_VALUE) 1 else lastPinNonce + 1)
  }

  private fun setMessagesFromNativeSession(messages: List<ChatThreadMessage>) {
    messageUpdates.submit(messages)
  }

  fun setTransitionReady(ready: Boolean) {
    transitionReady = ready
    scheduleInitialLayoutReadyIfNeeded()
  }

  private fun cancelInitialLayoutListener() {
    val listener = initialLayoutListener ?: return
    initialLayoutListener = null
    val observer = recycler.viewTreeObserver
    if (observer.isAlive) observer.removeOnPreDrawListener(listener)
  }

  private fun scheduleInitialLayoutReadyIfNeeded() {
    if (!transitionReady || initialLayoutReadySent || initialLayoutListener != null) return
    val openingGeneration = openingLayoutGeneration
    var deferredFrames = 0
    var waitingForContentLogged = false
    var contentReadyAt = 0L
    var scrollFallbackAttempted = false
    var waitLogged = false
    val listener = object : ViewTreeObserver.OnPreDrawListener {
      override fun onPreDraw(): Boolean {
        if (openingGeneration != openingLayoutGeneration) {
          val observer = recycler.viewTreeObserver
          if (observer.isAlive) observer.removeOnPreDrawListener(this)
          return true
        }
        if (!isAttachedToWindow || !recycler.isAttachedToWindow) return true
        if (!transitionReady) return true
        if (nativeSessionLoading) {
          // Do not start the page transition with a provisional list. The
          // real rows and their opening anchor must be laid out together.
          return true
        }
        // Native prop setters can arrive in either order. Do not announce a
        // ready opening frame while messages are still about to be submitted.
        // An actually empty conversation is ready once its empty-state text is set.
        val hasColdPlaceholderRows = adapter.indexOfId("ph-a") >= 0
        if (hasColdPlaceholderRows ||
          (adapter.itemCount == 0 && statusLabel.text.isNullOrBlank())) {
          if (!waitingForContentLogged) {
            waitingForContentLogged = true
            ChatRenderTrace.log("initial-layout-waiting-for-messages")
          }
          return true
        }
        if (contentReadyAt == 0L) contentReadyAt = SystemClock.uptimeMillis()
        val waitingForFirstRows = adapter.itemCount > 0 && recycler.childCount == 0
        // Consume the primed anchor during this traversal instead of holding
        // a stable surface for the adapter's next animation callback.
        if (scrollTargetArmed && !chatViewport.resolving && adapter.itemCount > 0 &&
          !waitingForFirstRows && messageUpdates.snapshot == null && !recycler.isLayoutRequested &&
          !recycler.isComputingLayout && !recycler.hasPendingAdapterUpdates() &&
          (pendingScrollAlign == "end" || pendingScrollAlign == "auto" || pendingScrollAlign == "auto-unread")) {
          consumeScrollTarget()
        }
        if (!scrollFallbackAttempted && scrollTargetArmed && adapter.itemCount > 0 &&
          SystemClock.uptimeMillis() - contentReadyAt >= INITIAL_SCROLL_RESOLVE_TIMEOUT_MS
        ) {
          // Never start the page transition with an intermediate list position.
          // Usually applyMessages consumes this latch immediately after adapter
          // layout. If that callback was skipped, resolve the same target here;
          // a missing explicit anchor falls back to the canonical tail position.
          val targetId = pendingScrollId
          val requiresTarget = pendingScrollAlign == "auto-unread" ||
            pendingScrollAlign == "quote" ||
            ((pendingScrollAlign == "top" || pendingScrollAlign == "bottom") && targetId != null)
          val targetMissing = requiresTarget &&
            (targetId == null || adapter.indexOfId(targetId) < 0)
          Log.w("LLCHAT_UNREAD", "opening-timeout view=${System.identityHashCode(this)} align=$pendingScrollAlign " +
            "target=${targetId?.takeLast(8) ?: "-"} adapterIndex=${targetId?.let(adapter::indexOfId) ?: -1} " +
            "rows=${adapter.itemCount} targetMissing=$targetMissing resolving=${chatViewport.resolving} " +
            "pendingUpdates=${recycler.hasPendingAdapterUpdates()} layoutRequested=${recycler.isLayoutRequested}")
          if (targetMissing) {
            ChatRenderTrace.log(
              "initial-scroll-target-missing align=$pendingScrollAlign id=${targetId?.take(8)} fallback=auto",
            )
            pendingScrollAlign = "auto"
            pendingScrollId = null
          }
          ChatRenderTrace.log("initial-scroll-resolve-timeout align=$pendingScrollAlign")
          scrollFallbackAttempted = true
          consumeScrollTarget()
        }
        val settling = recycler.isComputingLayout || recycler.isLayoutRequested || waitingForFirstRows ||
          messageUpdates.snapshot != null ||
          recycler.hasPendingAdapterUpdates() ||
          (scrollTargetArmed && adapter.itemCount > 0) || chatViewport.resolving
        // Keep the route at its prepared start position until the native list has
        // consumed its opening target and completed anchor correction. A fixed
        // frame-count escape exposed real historical rows at a provisional
        // position during the slide, then the list jumped to its final position.
        if (settling) {
          deferredFrames += 1
          if (!waitLogged && SystemClock.uptimeMillis() - contentReadyAt > 250L) {
            waitLogged = true
            Log.i("LLCHAT_NAV", "opening-settling layout=${recycler.isLayoutRequested} " +
              "computing=${recycler.isComputingLayout} firstRows=$waitingForFirstRows " +
              "snapshot=${messageUpdates.snapshot != null} updates=${recycler.hasPendingAdapterUpdates()} " +
              "target=$scrollTargetArmed resolving=${chatViewport.resolving}")
          }
          // A staged surface may have alpha=0. Invalidating the recycler
          // alone can be discarded by its transparent ancestor, leaving
          // readiness waiting until the next touch. Wake the window root.
          rootView.postInvalidateOnAnimation()
          return true
        }
        // Local media normally has a cached thumbnail. Give visible local
        // decodes a short shared window before presenting the opening frame.
        // Missing remote files never hold navigation.
        if (!alreadyMediaWaitExpired(contentReadyAt) && !adapter.visibleMediaReady(recycler)) {
          rootView.postInvalidateOnAnimation()
          return true
        }
        val alreadyPresented = initialLayoutReadySent
        initialLayoutReadySent = true
        cancelInitialLayoutListener()
        Log.i("LLCHAT_THREAD", "initial-layout-ready view=${System.identityHashCode(this)} rows=${adapter.itemCount} recycler=${recycler.width}x${recycler.height} transitionReady=$transitionReady")
        ChatRenderTrace.log(
          "initial-layout-ready rows=${adapter.itemCount} recycler=${recycler.width}x${recycler.height} " +
            "pending=${recycler.hasPendingAdapterUpdates()} deferred=$deferredFrames",
        )
        clearLoadingBubbles()
        // The opening anchor is already resolved. Show its unread affordance
        // in the first presented frame without waiting for a scroll callback.
        updateUnreadChip()
        if (!alreadyPresented) dispatchInitialLayoutReady()
        return true
      }
    }
    initialLayoutListener = listener
    recycler.viewTreeObserver.addOnPreDrawListener(listener)
    recycler.requestLayout()
  }

  private fun alreadyMediaWaitExpired(readyAt: Long): Boolean =
    readyAt != 0L && SystemClock.uptimeMillis() - readyAt >= 120L

  private fun dispatchInitialLayoutReady() {
    ChatRenderTrace.log("initial-layout-ready rows=${adapter.itemCount} newerWindow=$nativeHasNewerWindow")
    // The native host owns its insets. RN hosts start on the next frame.
    if (hostWindow != null) {
      onInitialLayoutReady(emptyMap<String, Any>())
      return
    }
    recycler.postOnAnimation {
      if (isAttachedToWindow && recycler.isAttachedToWindow) {
        startNativeHostTransitionIfPrepared()
        onInitialLayoutReady(emptyMap<String, Any>())
      }
    }
  }

  private fun clearLoadingBubbles() {
    // Switch the prepared list and placeholder in the same frame. Fading the
    // entire list from partial opacity makes history appear a second time.
    loadingBubbles.animate().cancel()
    recycler.animate().cancel()
    loadingBubbles.visibility = View.GONE
    loadingBubbles.alpha = 1f
    recycler.alpha = 1f
  }

  /** Start the route host on the UI thread; JS still updates navigation state. */
  private fun startNativeHostTransitionIfPrepared() {
    var parentView: ViewParent? = parent
    while (parentView != null) {
      if (parentView is ChatTransitionHostView) {
        parentView.startOpeningFromListReady()
        return
      }
      parentView = (parentView as? View)?.parent
    }
  }

  private fun applyMessages(rawMessages: List<ChatThreadMessage>) {
    val messages = VerticalAlbumProjection.project(rawMessages)
    val applyStartedAt = SystemClock.elapsedRealtimeNanos()
    // showAvatar + sender are the reliable group signals (avatarLabel is set on DMs too).
    messagesImplyGroup =
      messages.any { !it.sender.isNullOrBlank() }
    if (messagesImplyGroup || groupMode) {
      if (!adapter.groupMode) {
        adapter.groupMode = true
        groupMode = true
        Log.i(TAG, "groupMode inferred from messages")
      }
    }
    ChatRenderTrace.detail {
      val sample = messages.firstOrNull { !it.mine && it.kind == "text" }
      "messages n=${messages.size} groupMode=${adapter.groupMode} " +
        "sampleSender=${sample?.sender?.take(12)} showAvatar=${sample?.showAvatar}"
    }
    val nextLast = messages.lastOrNull()?.id
    val previousCount = adapter.itemCount
    val replacingColdPlaceholders =
      adapter.indexOfId("ph-a") >= 0 && messages.none { it.kind == "placeholder" }
    if (replacingColdPlaceholders) {
      // The placeholder snapshot may already have completed an initial tail
      // layout. That is not a real reading position and must not consume the
      // unread state before the database rows and unread divider arrive.
      initialPositionResolved = false
    }
    if (replacingColdPlaceholders &&
      (pendingScrollAlign == "auto" || pendingScrollAlign == "auto-unread")
    ) {
      scrollTargetArmed = true
    }
    val retainedOpening = !initialLayoutReadySent && scrollTargetArmed && previousCount > 0
    val prepended = !retainedOpening && previousCount > 0 && messages.size > previousCount && nextLast == lastMessageId
    // The first adapter snapshot is existing history, not a newly arrived
    // tail row. Animating it makes a long thread visibly scroll after the
    // native-stack push has already begun.
    val grew = !retainedOpening && previousCount > 0 && !replacingColdPlaceholders &&
      nextLast != null && nextLast != lastMessageId && messages.size >= adapter.itemCount
    // Capture the displayed positions before RecyclerView consumes the insert.
    // A reader parked in history must never be pulled to the new tail.
    // The end of a bounded unread window is not the end of the conversation.
    // Neither a refresh nor a media rebind may pull that reader to the tail.
    val wasFollowingTail = !nativeHasNewerWindow && nativeLocalTarget == null &&
      (nativeSessionConfig == null || initialPositionResolved) &&
      (previousCount == 0 || !recycler.canScrollVertically(1))
    val firstSend = previousCount == 0 && chatViewport.position.firstBatch(messages)
    // A local send can arrive before its database completion callback or the
    // viewport's pin request. Only reserved outgoing IDs qualify here.
    val localArrivals = messages.filter { row ->
      row.mine && pendingOrigins.keys.any { row.containsMessageId(it) }
    }.mapTo(linkedSetOf()) { it.id }
    val reshape = wasFollowingTail && !scrollTargetArmed && !prepended &&
      !replacingColdPlaceholders && adapter.reshapesTail(messages.lastOrNull())
    val liveIds = when {
      !canAnimateTail() -> emptySet()
      localArrivals.isNotEmpty() && wasFollowingTail -> localArrivals
      scrollTargetArmed -> emptySet()
      firstSend -> messages.mapTo(linkedSetOf()) { it.id }
      grew && !prepended && wasFollowingTail -> adapter.liveTailIds(messages)
      else -> emptySet()
    }
    ChatRenderTrace.log(
      "apply-messages old=$previousCount new=${messages.size} last=${nextLast?.take(8)} " +
        "prepend=$prepended grew=$grew coldPlaceholders=$replacingColdPlaceholders atEnd=$wasFollowingTail " +
        "scroll=${pendingScrollAlign}",
    )
    val initialOpenRows = retainedOpening || (previousCount == 0 && !firstSend && localArrivals.isEmpty()) || replacingColdPlaceholders
    val needsInitialAnchor = initialOpenRows && messages.isNotEmpty() &&
      (scrollTargetArmed || pendingScrollAlign == "auto" || pendingScrollAlign == "end" || pendingScrollAlign == "auto-unread")
    val alreadyAtTail = retainedOpening && wasFollowingTail && (pendingScrollAlign == "auto" || pendingScrollAlign == "end") &&
      previousCount == messages.size && lastMessageId == nextLast && recycler.childCount > 0
    if (needsInitialAnchor && !alreadyAtTail) {
      // Prime RecyclerView before submitting rows, so its first layout starts
      // at the intended part of the conversation without hiding the viewport.
      // Subsequent measured corrections happen in pre-draw before the route
      // transition is allowed to begin.
      val requestedIndex = pendingScrollId?.let { ChatPosition.index(messages, it) } ?: -1
      // A provisional window may not contain the unread divider yet. Keep
      // the target armed until its row arrives instead of choosing the tail.
      val waitingForUnread = pendingScrollAlign == "auto-unread" && requestedIndex < 0
      if (pendingScrollAlign == "auto-unread") {
        Log.i("LLCHAT_UNREAD", "prime view=${System.identityHashCode(this)} target=${pendingScrollId?.takeLast(8) ?: "-"} " +
          "index=$requestedIndex rows=${messages.size} waiting=$waitingForUnread retained=$retainedOpening")
      }
      val tail = if (waitingForUnread) false
        else chatViewport.prime(pendingScrollAlign, requestedIndex, messages.lastIndex, ::quoteAnchorOffset)
      if (tail && pendingScrollAlign == "quote") {
        pendingScrollAlign = "end"
        pendingScrollId = null
      }
      scrollTargetArmed = true
      ChatRenderTrace.log(
        "initial-scroll-prime rows=${messages.size} align=$pendingScrollAlign " +
          "position=${requestedIndex.takeIf { it >= 0 } ?: messages.lastIndex}",
      )
    }
    if (prepended && recycler.scrollState != RecyclerView.SCROLL_STATE_IDLE) {
      // A history page can resolve while a fast upward fling is still running.
      // Letting ViewFlinger continue through notifyItemRangeInserted(0, n) can
      // make LinearLayoutManager recycle an attached holder on Android 11/MIUI.
      // The user's drag already requested this page; stop only the stale fling
      // before changing the adapter's coordinate space.
      recycler.stopScroll()
    }
    val adapterSubmitStartedAt = SystemClock.elapsedRealtimeNanos()
    val gestureAtSubmit = tailGestureGeneration
    chatViewport.submit(
      messages,
      allowAsyncDiff = !scrollTargetArmed && !nativeTailAfterReady && !nativeTargetNeedsPosition,
      whenStable = { apply ->
        messageUpdates.submitDiff(apply)
      },
      movingIme = { imeMotionInFlight || imeAnimationRunning || imeAnimationPending },
      onCommitted = {
        ChatRenderTrace.log(
          "adapter-submit-finished rows=${messages.size} " +
            "submitUs=${ChatRenderTrace.durationUs(adapterSubmitStartedAt)} " +
            "applyUs=${ChatRenderTrace.durationUs(applyStartedAt)}",
        )
        inputShell.rowsBound { adapter.indexOfId(it) >= 0 }
        // A first row or a non-animated list update may have no batch clock.
        // Start the same text handoff before its first draw in that case.
        if (pendingOrigins.isNotEmpty()) recycler.doOnPreDraw {
          val flights = beginTextHandoffs()
          if (flights.isNotEmpty()) {
            ValueAnimator.ofFloat(0f, 1f).apply {
              duration = messageAnimator.moveDuration
              interpolator = android.view.animation.LinearInterpolator()
              addUpdateListener { animation -> flights.forEach { it.advance(animation.animatedValue as Float, 0f) } }
              start()
            }
          }
        }
        lastMessageId = nextLast
        pendingNativeTailId?.let { tailId ->
          positionNativeTailAfterCommit(tailId, chatOwnerEpoch)
        }
        if (prepended) {
          recycler.removeCallbacks(historyRequestFallback)
          startReachedArmed = true
          val elapsed = (SystemClock.uptimeMillis() - historyPageRequestedAt).coerceAtLeast(0L)
          Log.i(TAG, "history prepend added=${messages.size - previousCount} n=${messages.size} ms=$elapsed")
        }
      },
      animate = { positioned ->
        if (gestureAtSubmit == tailGestureGeneration && canAnimateTail()) {
          chatList.update(
            recycler,
            changes = !scrollTargetArmed && !prepended && !initialOpenRows && recycler.hasPendingAdapterUpdates(),
            reshape = reshape,
            arrivals = liveIds.map(::stableId),
            capture = { adapter.captureVisibleChanges(recycler, messageAnimator) },
            finishLayout = adapter::finishAlbumLayout,
            allowed = { gestureAtSubmit == tailGestureGeneration && canAnimateTail() },
            seekEnd = { scrollToEnd(animated = false) },
            begin = {
              val flights = beginTextHandoffs()
              ChatListItemAnimator.Frame { fraction, offset ->
                for (flight in flights) flight.advance(fraction, offset)
              }
            },
            positioned = { positioned(); updateUnreadChip() }
          )
        }
      },
      settle = { positioned, forced ->
        when (ChatPosition.destination(forced, scrollTargetArmed, grew || reshape,
            wasFollowingTail, gestureAtSubmit != tailGestureGeneration)) {
          ChatPosition.Destination.TARGET -> consumeScrollTarget()
          ChatPosition.Destination.TAIL -> {
            scrollTargetArmed = false
            if (!positioned && !contentFitsViewport()) settleTailAfterUpdate(wasFollowingTail, forced)
          }
          ChatPosition.Destination.ALIGN -> applyAlignment()
          ChatPosition.Destination.KEEP -> Unit
        }
        updateUnreadChip()
      }
    )
  }

  fun setUnreadCount(value: Int) {
    if (value == unreadCount) return
    unreadCount = value
    updateUnreadChip()
  }

  /** Opening a chat at an unread boundary does not mean the tail was read. */
  fun isReadingLatest(): Boolean = initialPositionResolved && !scrollTargetArmed &&
    !chatViewport.resolving && !recycler.isLayoutRequested && !recycler.hasPendingAdapterUpdates() &&
    nativeLocalTarget == null && !nativeHasNewerWindow && !unreadAnchorPending && !recycler.canScrollVertically(1)

  private fun positionNativeTailAfterCommit(tailId: String, owner: Long) {
    val position = object : Runnable {
      var attempts = 0
      override fun run() {
        if (owner != chatOwnerEpoch || pendingNativeTailId != tailId) return
        val index = adapter.indexOfId(tailId)
        if (index < 0 || index != adapter.itemCount - 1) return
        if (recycler.isComputingLayout || recycler.hasPendingAdapterUpdates() || recycler.isLayoutRequested) {
          if (++attempts < 30) recycler.postOnAnimation(this)
          return
        }
        if (recycler.canScrollVertically(1)) {
          scrollToEnd(animated = false)
          if (++attempts < 30) recycler.postOnAnimation(this)
          return
        }
        pendingNativeTailId = null
        nativeSessionConfig = nativeSessionConfig?.let { JSONObject(it).apply { remove("forceTail") }.toString() }
        updateUnreadChip()
        if (isReadingLatest()) onAtBottomChange(mapOf("atBottom" to true, "initialPositionResolved" to true))
      }
    }
    recycler.postOnAnimation(position)
  }

  fun setScrollAlign(value: String?) {
    val v = value ?: "end"
    if (v == lastScrollAlign) return
    lastScrollAlign = v
    pendingScrollAlign = v
    if (v != "auto" && v != "auto-unread") {
      clearOpenAnchorResolver()
    }
    // An end-aligned cold open must wait for its first measured tail layout.
    // Later "end" updates retain the usual natural tail-follow behavior.
    if (v != "end" || !initialPositionResolved) {
      scrollTargetArmed = true
      if (adapter.itemCount > 0 && initialLayoutReadySent) recycler.post { consumeScrollTarget() }
    } else {
      recycler.post { applyAlignment() }
    }
  }

  fun setScrollToMessageId(value: String?) {
    if (value == lastScrollTargetId) return
    lastScrollTargetId = value
    pendingScrollId = value
    if (value != null) {
      scrollTargetArmed = true
      if (adapter.itemCount > 0 && initialLayoutReadySent) recycler.post { consumeScrollTarget() }
    }
  }

  fun setAlignTop(value: Boolean) {
    if (value == alignTopHint) return
    alignTopHint = value
    recycler.post { applyAlignment(explicit = true) }
  }

  /** Bumped on send — Telegram sheet shift by the newest row's measured height. */
  fun setPinToEndNonce(nonce: Int) {
    if (nonce <= 0 || nonce == lastPinNonce) return
    lastPinNonce = nonce
    // The freshly sent row clears any unread anchor; drop the chip too.
    clearOpenAnchorResolver()
    unreadAnchorPending = false
    pendingScrollId = null
    scrollTargetArmed = false
    unreadCount = 0
    chatViewport.position.request()
    // `messages` is registered before this prop, so its adapter transaction is
    // normally already queued and consumes this latch on the next frame.
    updateUnreadChip()
  }

  fun setPinToEndMessageId(id: String?) {
    chatViewport.position.requestedId = id?.takeIf { it.isNotBlank() }
  }

  /**
   * Consume the one-shot open scroll target (unread separator / first-unread).
   * Bails (leaving it armed) when the anchor row is not in the list yet so a
   * later setMessages carrying the separator can retry.
   */
  private fun consumeScrollTarget() {
    if (!scrollTargetArmed || chatViewport.resolving) return
    val id = pendingScrollId
    when (pendingScrollAlign) {
      "auto", "end" -> resolveInitialTailOrFit()
      "auto-unread" -> {
        val pos = if (id != null) adapter.indexOfSourceMessageId(id) else -1
        if (id == null || pos < 0) {
          Log.w("LLCHAT_UNREAD", "consume-miss view=${System.identityHashCode(this)} target=${id?.takeLast(8) ?: "-"} " +
            "sourceIndex=$pos adapterIndex=${id?.let(adapter::indexOfId) ?: -1} rows=${adapter.itemCount}")
          return
        }
        Log.i("LLCHAT_UNREAD", "consume-target view=${System.identityHashCode(this)} target=${id.takeLast(8)} pos=$pos rows=${adapter.itemCount}")
        resolveInitialUnreadAnchor(pos)
      }
      "quote" -> {
        val pos = if (id != null) adapter.indexOfSourceMessageId(id) else -1
        if (id == null || pos < 0) return
        layoutManager.stackFromEnd = false
        recycler.stopScroll()
        layoutManager.scrollToPositionWithOffset(pos, quoteAnchorOffset())
        adapter.highlightMessage(adapter.messageForId(id)?.id ?: id, recycler)
        scrollTargetArmed = false
      }
      "top" -> {
        val pos = if (id != null) adapter.indexOfId(id) else 0
        if (id != null && pos < 0) return
        layoutManager.stackFromEnd = false
        layoutManager.scrollToPositionWithOffset(pos.coerceAtLeast(0), 0)
        scrollTargetArmed = false
      }
      "bottom" -> {
        val pos = if (id != null) adapter.indexOfId(id) else -1
        if (id != null && pos < 0) return
        if (pos < 0) {
          scrollToEnd(animated = false)
          scrollTargetArmed = false
          return
        }
        // The opening unread contract parks the last read row at the composer;
        // unread rows remain below the viewport until the user taps the chip.
        val targetId = id ?: return
        Log.i("LLCHAT_UNREAD", "resolve-last-read view=${System.identityHashCode(this)} id=${targetId.takeLast(8)} pos=$pos")
        chatViewport.resolveOpeningBottom(pos, targetId, ::finishInitialUnreadAnchor)
      }
      else -> {
        scrollToEnd(animated = false)
        scrollTargetArmed = false
      }
    }
    updateUnreadChip()
  }

  private fun resolveInitialUnreadAnchor(separatorPosition: Int) {
    chatViewport.resolveOpening(separatorPosition, pendingScrollId, false, ::finishInitialUnreadAnchor)
  }

  private fun resolveInitialTailOrFit() {
    chatViewport.resolveOpening(null, null, chatViewport.position.pinnedId != lastMessageId, ::finishInitialUnreadAnchor)
  }

  private fun finishInitialUnreadAnchor() {
    clearOpenAnchorResolver()
    scrollTargetArmed = false
    // A provisional cold-open skeleton can be laid out before the real DB
    // window is committed. Keep it from authorizing unread consumption.
    if (adapter.indexOfId("ph-a") >= 0) {
      initialPositionResolved = false
      updateUnreadChip()
      return
    }
    initialPositionResolved = true
    val separator = adapter.indexOfId("sys-unread-separator")
    val divider = if (separator >= 0) layoutManager.findViewByPosition(separator) else null
    Log.i("LLCHAT_UNREAD", "position-resolved view=${System.identityHashCode(this)} unread=$unreadCount separator=$separator " +
      "dividerTop=${divider?.let { layoutManager.getDecoratedTop(it) - recycler.paddingTop }} " +
      "first=${layoutManager.findFirstVisibleItemPosition()} last=${layoutManager.findLastVisibleItemPosition()} " +
      "canUp=${recycler.canScrollVertically(-1)} canDown=${recycler.canScrollVertically(1)} newer=$nativeHasNewerWindow")
    onAtBottomChange(
      mapOf(
        "atBottom" to !recycler.canScrollVertically(1),
        "initialPositionResolved" to true,
      ),
    )
    updateUnreadChip()
    // The anchor can resolve in a pre-draw callback on a staged, transparent
    // page. Ensure the readiness listener gets the next traversal.
    if (!initialLayoutReadySent) rootView.postInvalidateOnAnimation()
  }

  private fun clearOpenAnchorResolver() = chatViewport.cancelOpening()

  /**
   * Short history (< one pane) with no unread → top-align (stackFromEnd=false);
   * otherwise pin to bottom. Skipped while an explicit target owns alignment.
   */
  private fun applyAlignment(explicit: Boolean = false) {
    if (scrollTargetArmed) return
    // Status and media refreshes must preserve the resolved opening anchor.
    // Intermediate viewport sizes are unreliable for choosing stackFromEnd.
    if (initialPositionResolved && !explicit) return
    // IME commit owns the composer-adjacent row. Flipping stackFromEnd after
    // the viewport shrinks would yank a short thread to the new bottom edge.
    if (imeOwnsViewport()) return
    // Preserve the measured unread reading point across ACK/status rebinds.
    if (unreadCount > 0) return
    // Sending must bring that exact outgoing tail into view, even when the
    // conversation is short and normally top-aligned. Keep the short-history
    // policy for opening/reading; do not let ACK/status rebinds undo a send.
    val shortContent = contentFitsViewport()
    if (!shortContent && chatViewport.position.pinnedId != null && chatViewport.position.pinnedId == lastMessageId) return
    val top = alignTopHint || (shortContent && unreadCount <= 0)
    val want = !top
    if (layoutManager.stackFromEnd != want) {
      layoutManager.stackFromEnd = want
    }
  }

  private fun contentFitsViewport(): Boolean {
    if (recycler.height <= 0) return false
    val range = recycler.computeVerticalScrollRange()
    return range in 1..recycler.height &&
      !recycler.canScrollVertically(-1) && !recycler.canScrollVertically(1)
  }

  /** Sync at-bottom state (emit + drop unread at tail) then render the chip. */
  private fun updateUnreadChip() {
    val nowBottom = !recycler.canScrollVertically(1) && nativeLocalTarget == null && !nativeHasNewerWindow
    if (nowBottom != atBottom) {
      atBottom = nowBottom
      onAtBottomChange(
        mapOf("atBottom" to nowBottom, "initialPositionResolved" to initialPositionResolved),
      )
    }
    // Reaching the tail clears unread, but never let the provisional opening
    // position consume unread before its first target has been resolved.
    if (nowBottom && unreadCount > 0 && initialPositionResolved && !unreadAnchorPending) unreadCount = 0
    val show = (unreadCount > 0 && (unreadAnchorPending || !atBottom)) ||
      nativeLocalTarget != null || nativeHasNewerWindow
    val chipTrace = "$unreadCount:$atBottom:$nowBottom:$unreadAnchorPending:$show"
    if (initialPositionResolved && unreadCount > 0 && chipTrace != lastUnreadChipTrace) {
      lastUnreadChipTrace = chipTrace
      Log.i("LLCHAT_UNREAD", "chip-state view=${System.identityHashCode(this)} count=$unreadCount " +
        "atBottom=$atBottom physicalBottom=$nowBottom anchorPending=$unreadAnchorPending show=$show " +
        "canDown=${recycler.canScrollVertically(1)} visibility=${unreadChip.visibility}")
    }
    if (show) {
      val label = if (unreadCount > 0) "Unread ($unreadCount)" else "Latest messages"
      if (unreadChip.text != label) unreadChip.text = label
    }
    if (show == unreadChipShown) {
      // A retained page may have been detached during a previous fade.
      // Restore the actual view state along with the logical state.
      if (show && !initialLayoutReadySent) {
        unreadChip.animate().withEndAction(null).cancel()
        unreadChip.visibility = View.VISIBLE
        unreadChip.alpha = 1f
        unreadChip.translationY = 0f
      }
      return
    }
    unreadChipShown = show
    unreadChip.animate().withEndAction(null).cancel()
    unreadChip.isEnabled = show
    if (show && unreadChip.visibility != View.VISIBLE) {
      unreadChip.alpha = 0f
      unreadChip.translationY = dp(6).toFloat()
      unreadChip.visibility = View.VISIBLE
    }
    val opacity = if (show) 1f else 0f
    val offset = if (show) 0f else dp(6).toFloat()
    if (!initialLayoutReadySent || !isShown || !isLaidOut || motionDuration(140L) == 0L) {
      if (show) unreadChip.visibility = View.VISIBLE
      unreadChip.alpha = opacity
      unreadChip.translationY = offset
      if (!show) unreadChip.visibility = View.GONE
      return
    }
    unreadChip.animate().alpha(opacity).translationY(offset)
      .setDuration(if (show) 140L else 105L).setInterpolator(ChatMotion.easing)
      .withEndAction { if (!unreadChipShown) unreadChip.visibility = View.GONE }.start()
  }

  private fun applyChipColors() {
    unreadChip.setTextColor(colors.text)
    unreadChip.compoundDrawablePadding = dp(6)
    unreadChip.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, ProfileActionIconDrawable("down", colors.tint, dp(17)), null)
    unreadChip.background = actionSurface(colors.composerBackground, colors.tint, dp(24))
    unreadChip.elevation = dp(2).toFloat()
  }

  private fun showTextSelection(value: String) {
    val activity = findActivity() ?: return
    if (activity.isFinishing || activity.isDestroyed) return
    selectionDialog?.dismiss()
    val selectable = TextView(activity).apply {
      textSize = 16f
      setTextColor(colors.text)
      setTextIsSelectable(true)
      text = value
      setPadding(dp(20), dp(12), dp(20), dp(12))
    }
    val scroll = android.widget.ScrollView(activity).apply { addView(selectable) }
    val dialog = NativeDialogs.builder(activity, colors)
      .setTitle(NativeUiStrings.display("Select text"))
      .setView(scroll)
      .setNegativeButton(android.R.string.cancel, null)
      .setPositiveButton(android.R.string.copy) { _, _ ->
        val start = minOf(selectable.selectionStart, selectable.selectionEnd)
        val end = maxOf(selectable.selectionStart, selectable.selectionEnd)
        val selected = if (start >= 0 && end > start && end <= value.length) value.substring(start, end) else value
        (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
          .setPrimaryClip(ClipData.newPlainText("Message", selected))
        Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
      }.create()
    selectionDialog = dialog
    dialog.setOnDismissListener { if (selectionDialog === dialog) selectionDialog = null }
    dialog.show()
    NativeDialogs.style(dialog, colors)
  }

  private fun buildMenuCells(includeSave: Boolean, allowSelection: Boolean = false) {
    menuCard.removeAllViews()
    // Compact WRAP_CONTENT card (not near full-width): fixed narrow cells with a
    // small vertical padding so the card is short and tight around the icons.
    menuCard.layoutParams =
      LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
      )
    menuCard.setPadding(dp(4), dp(4), dp(4), dp(4))
    val actions = mutableListOf("reply", "copy", "forward", "share")
    val selected = menuMessageId?.let { adapter.messageForId(it) }
    if (selected?.mine == true) {
      val expired = selected.status?.contains("expired", ignoreCase = true) == true
      val queued = selected.status?.contains("queued", ignoreCase = true) == true
      if (selected.kind == "file" && (expired || queued) &&
        selected.createdAtMs + NativeDeliveryRetention.FILE_MAX_TTL > System.currentTimeMillis()) {
        actions.add("extend")
      } else if (expired && selected.kind != "file") {
        actions.add("retry")
      }
    }
    if (allowSelection) actions.add("select")
    if (includeSave) actions.add("save")
    actions.add("delete")
    val available = (width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels) - dp(32)
    val cellWidth = (available / actions.size).coerceIn(dp(40), dp(58))
    for (action in actions) {
      val label = NativeUiStrings.display(action.replaceFirstChar { it.uppercase() })
      val tone = if (action == "delete") colors.danger else colors.text
      val cell = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        minimumHeight = dp(52)
        setPadding(dp(1), dp(5), dp(1), dp(5))
        layoutParams = LinearLayout.LayoutParams(cellWidth, LinearLayout.LayoutParams.WRAP_CONTENT)
        isClickable = true
        isFocusable = true
        contentDescription = label
        background = actionSurface(Color.TRANSPARENT, tone, dp(10))
      }
      val icon = android.widget.ImageView(context).apply {
        setImageDrawable(ProfileActionIconDrawable(if (action == "retry" || action == "extend") "refresh" else action, tone, dp(20)))
      }
      val text = TextView(context).apply {
        this.text = label
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        setTextColor(tone)
      }
      cell.addView(icon)
      cell.addView(text, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) })
      cell.setOnClickListener {
        if (actionMenuClosing) return@setOnClickListener
        val id = menuMessageId ?: return@setOnClickListener
        val preview = menuReplyPreview
        val message = adapter.messageForId(id)
        if (action == "retry" || action == "extend") {
          val owner = sessionConfiguration()?.optString("selfIdentityId").orEmpty()
          hideNativeActionMenu(animated = true)
          NativeChatMutations.retryOrExtendDelivery(context, id, owner, action == "extend") { error ->
            if (error != null) Toast.makeText(context, error.message ?: "Retry unavailable", Toast.LENGTH_LONG).show()
            else {
              NativeChatOutboxScheduler.requestImmediateFlush(context) { }
              Toast.makeText(context, if (action == "extend") "Retry period extended" else "Queued for retry", Toast.LENGTH_SHORT).show()
            }
          }
          return@setOnClickListener
        }
        if (action == "select") {
          hideNativeActionMenu()
          post {
            val position = adapter.indexOfId(id)
            val row = if (position >= 0) layoutManager.findViewByPosition(position) else null
            val started = when (row) {
              is CanvasTextMessageCell -> row.startTextSelection(id)
              is CanvasMediaMessageCell -> row.startCaptionSelection(id)
              else -> false
            }
            if (!started) {
              adapter.messageForId(id)?.text?.takeIf { it.isNotBlank() }?.let { showTextSelection(it) }
            }
          }
          return@setOnClickListener
        }
        if (action == "copy") {
          val copied = if (message?.kind == "file") message.fileName.orEmpty() else message?.text.orEmpty()
          if (copied.isNotBlank()) {
            (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
              .setPrimaryClip(ClipData.newPlainText("Message", copied))
            Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
          }
          hideNativeActionMenu(animated = true)
          return@setOnClickListener
        }
        if (action == "share") {
          val text = message?.takeIf { it.kind == "text" }?.text.orEmpty()
          if (text.isNotBlank()) {
            val send = Intent(Intent.ACTION_SEND).apply {
              type = "text/plain"
              putExtra(Intent.EXTRA_TEXT, text)
            }
            context.startActivity(Intent.createChooser(send, "Share message").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            hideNativeActionMenu(animated = true)
            return@setOnClickListener
          }
          val mediaMessage = message?.takeIf { it.kind == "file" }
          val mediaUri = mediaMessage?.fileUri?.takeIf { it.isNotBlank() }
            ?: mediaMessage?.imageUri?.takeIf { it.isNotBlank() }
          if (mediaMessage != null && mediaUri != null) {
            LanFileIntents.share(context, mediaUri, mediaMessage.fileMime,
              mediaMessage.fileName?.takeIf { it.isNotBlank() } ?: "shared-file") { error ->
              post { Toast.makeText(context, error.message ?: "Could not share file", Toast.LENGTH_LONG).show() }
            }
            hideNativeActionMenu(animated = true)
            return@setOnClickListener
          }
        }
        if (action == "save") {
          val mediaMessage = message?.takeIf { it.kind == "file" }
          val mediaUri = mediaMessage?.fileUri?.takeIf { it.isNotBlank() }
            ?: mediaMessage?.imageUri?.takeIf { it.isNotBlank() }
          if (mediaMessage == null || mediaUri == null) {
            Toast.makeText(context, "File is not ready to save", Toast.LENGTH_SHORT).show()
          } else {
            LanFileIntents.save(context, mediaUri, mediaMessage.fileMime,
              mediaMessage.fileName?.takeIf { it.isNotBlank() } ?: "saved-file",
              onSaved = { Toast.makeText(context, "Saved to gallery / Files", Toast.LENGTH_SHORT).show() },
              onError = { error -> Toast.makeText(context, error.message ?: "Save failed", Toast.LENGTH_LONG).show() })
          }
          hideNativeActionMenu(animated = true)
          return@setOnClickListener
        }
        if (action == "delete") {
          NativeChatMutations.deleteMessage(context, id) { error ->
            if (error != null) Toast.makeText(context, error.message ?: "Delete failed", Toast.LENGTH_LONG).show()
          }
          hideNativeActionMenu(animated = true)
          return@setOnClickListener
        }
        if (action == "forward") {
          // Return the already-bound native row data so the Expo navigation
          // boundary does not re-read the message from SQLite just to open the
          // share-target route.
          onLongPress(
            mapOf(
              "id" to id,
              "action" to action,
              "preview" to (preview ?: ""),
              "text" to message?.takeIf { it.kind == "text" }?.text.orEmpty(),
              "kind" to (message?.kind ?: ""),
              "fileUri" to (message?.fileUri ?: message?.imageUri ?: ""),
              "fileName" to (message?.fileName ?: ""),
              "fileMime" to (message?.fileMime ?: ""),
              "mediaKind" to (message?.mediaKind ?: ""),
              "x" to 0f,
              "y" to 0f,
              "width" to 1f,
              "height" to 1f,
            ),
          )
          hideNativeActionMenu(animated = true)
          return@setOnClickListener
        }
        // Reply: show the native reply strip IMMEDIATELY (before the JS round-trip)
        // so the quote appears with no perceptible gap.
        if (action == "reply" && !preview.isNullOrBlank()) {
          if (sessionConfiguration() != null && setNativeReplyFromMessage(id, preview)) {
            hideNativeActionMenu(animated = true)
            return@setOnClickListener
          }
          setReplyPreview(preview)
        }
        hideNativeActionMenu(animated = true)
        onLongPress(
          mapOf(
            "id" to id,
            "action" to action,
            "preview" to (preview ?: ""),
            "x" to 0f,
            "y" to 0f,
            "width" to 1f,
            "height" to 1f,
          ),
        )
      }
      menuCard.addView(cell)
    }
    val fill = colors.composerBackground
    menuCard.background =
      GradientDrawable().apply {
        cornerRadius = dp(14).toFloat()
        setColor(fill)
      }
  }

  private fun showNativeActionMenu(id: String, x: Float, y: Float, width: Float, height: Float) {
    if (attachmentPanelVisible) return
    hideNativeActionMenu()
    menuMessageId = id
    // Capture preview + media state so Reply / Save act without a JS round-trip.
    menuReplyPreview = adapter.previewForId(id)
    val menuMessage = adapter.messageForId(id)
    menuHasImage = !menuMessage?.imageUri.isNullOrBlank()
    buildMenuCells(includeSave = menuHasImage || menuMessage?.mediaKind == "video",
      allowSelection = (menuMessage?.kind == "text" || menuMessage?.kind == "file") &&
        !menuMessage.text.isBlank())

    // WRAP_CONTENT card — measure with UNSPECIFIED to read its natural size.
    menuCard.measure(
      View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
      View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
    )
    val mw = menuCard.measuredWidth.coerceAtLeast(dp(120))
    val mh = menuCard.measuredHeight.coerceAtLeast(dp(56))

    val anchor = findActivity()?.window?.decorView ?: this
    // Bubble coords are getLocationOnScreen; popup content is relative to the
    // anchor's top-left. Mixing them without subtracting the anchor origin
    // pushes the arrow down by ~status-bar height → looks mid-bubble.
    val anchorLoc = IntArray(2)
    anchor.getLocationOnScreen(anchorLoc)
    val localX = x - anchorLoc[0]
    val localY = y - anchorLoc[1]
    val popupW = anchor.width.coerceAtLeast(resources.displayMetrics.widthPixels)
    val popupH = anchor.height.coerceAtLeast(resources.displayMetrics.heightPixels)

    val bubbleCenterX = (localX + width / 2f).toInt()
    val left =
      (bubbleCenterX - mw / 2).coerceIn(dp(12), (popupW - mw - dp(12)).coerceAtLeast(dp(12)))

    // Arrow tip sits just ABOVE the bubble top (localY), not mid-bubble.
    val arrowW = dp(16)
    val arrowH = dp(8)
    val tipGap = dp(6)
    val needAbove = mh + arrowH + tipGap
    val menuAbove = localY.toInt() - needAbove >= dp(48)
    val tipY =
      if (menuAbove) {
        localY.toInt() - tipGap
      } else {
        (localY + height).toInt() + tipGap
      }
    val cardTop =
      if (menuAbove) {
        tipY - arrowH - mh
      } else {
        tipY + arrowH
      }
    val arrowTop = if (menuAbove) tipY - arrowH else tipY
    val arrowLeft = (bubbleCenterX - arrowW / 2).coerceIn(dp(8), popupW - arrowW - dp(8))

    (menuCard.parent as? ViewGroup)?.removeView(menuCard)

    val arrow = TriangleView(context, pointDown = menuAbove, colors.composerBackground)

    val dim =
      FrameLayout(context).apply {
        layoutParams =
          ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
          )
        setBackgroundColor(0x00000000)
        isClickable = true
        setOnClickListener { hideNativeActionMenu(animated = true) }
      }
    val scrim = View(context).apply {
      alpha = 0f
      tag = "action-menu-scrim"
      setBackgroundColor(0x30000000)
    }
    dim.addView(scrim, FrameLayout.LayoutParams(-1, -1))
    dim.addView(
      menuCard,
      FrameLayout.LayoutParams(mw, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
        leftMargin = left
        topMargin = cardTop.coerceIn(dp(8), (popupH - mh - dp(8)).coerceAtLeast(dp(8)))
      },
    )
    dim.addView(
      arrow,
      FrameLayout.LayoutParams(arrowW, arrowH).apply {
        leftMargin = arrowLeft
        topMargin = arrowTop.coerceIn(0, popupH - arrowH)
      },
    )

    val popup =
      PopupWindow(
        dim,
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT,
        false,
      ).apply {
        isOutsideTouchable = true
        // Non-focusable + INPUT_METHOD_NOT_NEEDED so long-press / dismiss never
        // steals focus from the composer and the soft keyboard stays up.
        isFocusable = false
        inputMethodMode = PopupWindow.INPUT_METHOD_NOT_NEEDED
        elevation = dp(28).toFloat()
        setBackgroundDrawable(ColorDrawable(0x00000000))
        setOnDismissListener {
          if (Build.VERSION.SDK_INT >= 33) {
            actionBackCallback?.let { findActivity()?.onBackInvokedDispatcher?.unregisterOnBackInvokedCallback(it) }
            actionBackCallback = null
          }
          menuMessageId = null
          actionPopup = null
        }
      }
    actionPopup = popup
    // Keep the card hidden until PopupWindow reports its true coordinate space;
    // otherwise its provisional position flashes for one frame near the bubble.
    menuCard.alpha = 0f
    menuCard.scaleX = 0.96f
    menuCard.scaleY = 0.96f
    arrow.tag = "action-menu-arrow"
    arrow.alpha = 0f
    try {
      popup.showAtLocation(anchor, Gravity.NO_GRAVITY, 0, 0)
      if (Build.VERSION.SDK_INT >= 33) {
        val callback = OnBackInvokedCallback { hideNativeActionMenu(animated = true) }
        actionBackCallback = callback
        findActivity()?.onBackInvokedDispatcher?.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, callback)
      }
      // PopupWindow's content origin is device/window dependent (not reliably
      // decorView's origin). Once attached, calculate both card and arrow from
      // the overlay's actual screen location so the tip remains on the bubble.
      dim.post {
        if (actionPopup !== popup || !popup.isShowing || actionMenuClosing) return@post
        val dimLoc = IntArray(2)
        dim.getLocationOnScreen(dimLoc)
        val exactX = x - dimLoc[0]
        val exactY = y - dimLoc[1]
        val exactCenterX = (exactX + width / 2f).toInt()
        val exactLeft =
          (exactCenterX - mw / 2).coerceIn(dp(12), (dim.width - mw - dp(12)).coerceAtLeast(dp(12)))
        val exactAbove = exactY.toInt() - needAbove >= dp(48)
        val exactTipY = if (exactAbove) exactY.toInt() - tipGap else (exactY + height).toInt() + tipGap
        val exactCardTop = if (exactAbove) exactTipY - arrowH - mh else exactTipY + arrowH
        val exactArrowTop = if (exactAbove) exactTipY - arrowH else exactTipY
        (menuCard.layoutParams as? FrameLayout.LayoutParams)?.let {
          it.leftMargin = exactLeft
          it.topMargin = exactCardTop.coerceIn(dp(8), (dim.height - mh - dp(8)).coerceAtLeast(dp(8)))
          menuCard.layoutParams = it
        }
        (arrow.layoutParams as? FrameLayout.LayoutParams)?.let {
          it.leftMargin = (exactCenterX - arrowW / 2).coerceIn(dp(8), dim.width - arrowW - dp(8))
          it.topMargin = exactArrowTop.coerceIn(0, dim.height - arrowH)
          arrow.layoutParams = it
        }
        menuCard.pivotX = (exactCenterX - exactLeft).toFloat().coerceIn(0f, mw.toFloat())
        menuCard.pivotY = if (exactAbove) mh.toFloat() else 0f
        menuCard.animate()
          .alpha(1f)
          .scaleX(1f)
          .scaleY(1f)
          .setDuration(motionDuration(170L))
          .setInterpolator(DecelerateInterpolator(1.35f))
          .start()
        scrim.animate().alpha(1f).setDuration(motionDuration(150L)).start()
        arrow.animate().alpha(1f).setDuration(motionDuration(170L)).start()
      }
      Log.i(
        TAG,
        "actionMenu show id=${id.take(8)} cardTop=$cardTop tipY=$tipY " +
          "bubbleLocalY=${localY.toInt()} anchorY=${anchorLoc[1]} above=$menuAbove",
      )
    } catch (e: Exception) {
      Log.w(TAG, "actionMenu popup failed: ${e.message}")
      actionPopup = null
      onLongPress(
        mapOf(
          "id" to id,
          "action" to "open",
          "x" to x,
          "y" to y,
          "width" to width,
          "height" to height,
        ),
      )
    }
  }

  private fun hideNativeActionMenu(animated: Boolean = false) {
    val popup = actionPopup
    if (animated && popup?.isShowing == true && menuCard.alpha > 0f) {
      if (actionMenuClosing) return
      actionMenuClosing = true
      menuCard.animate().cancel()
      popup.contentView.findViewWithTag<View>("action-menu-scrim")?.animate()?.alpha(0f)?.setDuration(motionDuration(140L))?.start()
      popup.contentView.findViewWithTag<View>("action-menu-arrow")?.animate()?.alpha(0f)?.setDuration(motionDuration(140L))?.start()
      menuCard.animate().alpha(0f).scaleX(0.96f).scaleY(0.96f)
        .setDuration(motionDuration(140L)).setInterpolator(DecelerateInterpolator(1.35f))
        .withEndAction { if (actionPopup === popup) hideNativeActionMenu() }.start()
      return
    }
    actionMenuClosing = false
    if (Build.VERSION.SDK_INT >= 33) {
      actionBackCallback?.let { findActivity()?.onBackInvokedDispatcher?.unregisterOnBackInvokedCallback(it) }
      actionBackCallback = null
    }
    menuCard.animate().cancel()
    if (popup != null) {
      try {
        if (popup.isShowing) popup.dismiss()
      } catch (_: Exception) {
      }
      actionPopup = null
    }
    menuMessageId = null
    menuReplyPreview = null
    menuHasImage = false
    (menuCard.parent as? ViewGroup)?.removeView(menuCard)
  }

  fun setPlaceholder(value: String) {
    input.hint = if (value == "Message" || value == "Group message") NativeUiStrings.get("message", value) else value
  }

  fun setStatusText(value: String?) {
    val next = value?.trim().orEmpty()
    statusLabel.text = next
    statusLabel.visibility = if (next.isEmpty()) View.GONE else View.VISIBLE
    statusLabel.setTextColor(colors.textSecondary)
    scheduleInitialLayoutReadyIfNeeded()
  }

  fun setSendLabel(value: String) {
    sendButton.text = if (value == "Send") NativeUiStrings.get("send", value) else value
  }

  fun setRestoreDraftText(value: String) {
    pendingRestoreDraft = value
  }

  fun setRestoreDraftNonce(nonce: Int) {
    if (nonce <= 0 || nonce == lastRestoreDraftNonce) return
    lastRestoreDraftNonce = nonce
    input.setText(pendingRestoreDraft)
    input.setSelection(input.text?.length ?: 0)
    updateSendEnabled()
    requestComposerFocus(showIme = true)
  }

  fun setReplyPreview(value: String?, force: Boolean = false) {
    val text = value?.trim().orEmpty()
    if (text.isEmpty()) {
      // Ignore empty prop while we still hold a menu-initiated preview (JS race).
      if (!force && replyPreviewLocal != null) return
      if (replyPreviewLocal == null && replyBar.visibility == View.GONE) return
      replyPreviewLocal = null
      replyBar.visibility = View.GONE
      replyLabel.text = ""
      replyBar.requestLayout()
    } else {
      if (replyPreviewLocal == text && replyBar.visibility == View.VISIBLE) return
      replyPreviewLocal = text
      replyBar.minimumHeight = dp(36)
      replyBar.visibility = View.VISIBLE
      replyLabel.text = text
      replyLabel.maxLines = 1
      Log.i(TAG, "replyPreview len=${text.length}")
      replyBar.requestLayout()
      inputShell.requestLayout()
      // If the composer is already focused / IME is up, do NOT touch focus —
      // any requestFocus round-trip can bounce the keyboard (agent.33 §4).
      if (!input.hasFocus() && keyboardHeight <= dp(48)) {
        post { input.requestFocus() }
      }
    }
  }

  /** Bumped from JS after Reply / attach return so MIUI reliably opens IME. */
  fun setFocusNonce(nonce: Int) {
    if (nonce <= 0 || nonce == lastFocusNonce) return
    lastFocusNonce = nonce
    post { requestComposerFocus(showIme = true) }
  }

  fun setThreadBackground(hex: String?) {
    colors.background = parseColor(hex, colors.background)
    applyThreadBackground()
  }

  private fun applyThreadBackground() {
    background = ChatWallpaperDrawable(colors.background, colors.tint, resources.displayMetrics.density)
    composerShell.background = roundedField(colors.composerBackground)
  }

  fun setHeader(title: String?, subtitle: String?, avatarId: Int?, warning: Boolean?) {
    if (title != null && title != headerTitleView.text.toString()) {
      headerTitleView.text = title
      groupAvatar.text = title.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "G"
    }
    if (subtitle != null && nativeSessionConfig == null) {
      headerSubtitleView.text = subtitle
      headerSubtitleView.visibility = if (subtitle.isBlank()) View.GONE else View.VISIBLE
    }
    if (avatarId != null && (headerAvatar.drawable == null || avatarId.coerceIn(1, 3) != headerAvatarId)) {
      headerAvatarId = avatarId.coerceIn(1, 3)
      headerAvatar.setImageBitmap(AvatarBitmapCache.get(resources, headerAvatarId))
    }
    if (warning != null) friendWarning.visibility = if (warning) View.VISIBLE else View.GONE
    applyHeaderColors()
  }

  fun refreshAvatarTheme() {
    headerAvatar.setImageBitmap(AvatarBitmapCache.get(resources, headerAvatarId))
    invalidate()
  }

  private fun setNativeHeaderSubtitle(subtitle: String) {
    if (subtitle == headerSubtitleView.text.toString()) return
    headerSubtitleView.text = subtitle
    headerSubtitleView.visibility = if (subtitle.isBlank()) View.GONE else View.VISIBLE
    applyHeaderColors()
  }

  private fun setNativeGroupHeaderSummary(total: Int, online: Int) {
    val prefix = "$total members · "
    val label = "${prefix}● $online"
    if (headerSubtitleView.text.toString() == label) return
    val styled = android.text.SpannableString(label)
    styled.setSpan(android.text.style.ForegroundColorSpan(
      if (online > 0) android.graphics.Color.parseColor("#239B59") else android.graphics.Color.parseColor("#778594")
    ), prefix.length, prefix.length + 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    styled.setSpan(android.text.style.RelativeSizeSpan(.8f), prefix.length, prefix.length + 1,
      android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    headerSubtitleView.text = styled
    headerSubtitleView.contentDescription = "$total members, $online online"
    headerSubtitleView.visibility = View.VISIBLE
    applyHeaderColors()
  }

  fun setHeaderBackground(hex: String?) {
    headerBackgroundColor = parseColor(hex, colors.background)
    applyHeaderColors()
  }

  private var headerBackgroundColor = colors.background

  fun applyHeaderColors() {
    nativeHeader.setBackgroundColor(Color.TRANSPARENT)
    friendWarning.setTextColor(colors.textSecondary)
    friendWarning.setBackgroundColor(colors.background)
    headerTitleView.setTextColor(colors.text)
    headerSubtitleView.setTextColor(colors.textSecondary)
    groupAvatar.setTextColor(NativeUiStyle.onFill(colors.tint))
    groupAvatar.background = GradientDrawable().apply {
      shape = GradientDrawable.OVAL
      setColor(this@NativeChatThreadView.colors.tint)
    }
    for (index in 0 until nativeHeader.childCount) {
      val child = nativeHeader.getChildAt(index)
      if (child is android.widget.ImageView) {
        child.setImageDrawable(ProfileActionIconDrawable(if (index == 0) "back" else "more", colors.text, dp(24)))
      }
      child.background = actionSurface(colors.composerBackground, colors.tint, dp(24))
      child.elevation = dp(1).toFloat()
    }
  }

  fun setSendDisabled(requested: Boolean) {
    requestedSendDisabled = requested
    val disabled = requested || nativeProfileBlocked || nativeAccessDenied
    if (sendDisabled != disabled) Log.i(TAG, "composer disabled=$disabled requested=$requested nativeBlocked=$nativeProfileBlocked accessDenied=$nativeAccessDenied attachEnabled=$attachEnabled")
    sendDisabled = disabled
    updateSendEnabled()
  }

  fun setAttachEnabled(enabled: Boolean) {
    if (attachEnabled != enabled) Log.i(TAG, "attach enabled=$enabled sendDisabled=$sendDisabled")
    attachEnabled = enabled
    attachButton.alpha = if (enabled && !sendDisabled) 1f else 0.35f
    attachButton.isEnabled = enabled && !sendDisabled
  }

  private val refreshBubbleColorsTask =
    object : Runnable {
      override fun run() {
        if (imeMotionInFlight || imeAnimationRunning || recycler.isComputingLayout || recycler.hasPendingAdapterUpdates()) {
          recycler.postOnAnimation(this)
          return
        }
        adapter.refreshColors()
      }
    }

  fun refreshBubbleColors() {
    // Expo delivers each color prop separately; merge a prop batch into one
    // rebind instead of invalidating the whole list for every color.
    recycler.removeCallbacks(refreshBubbleColorsTask)
    recycler.post(refreshBubbleColorsTask)
  }

  fun applyComposerColors() {
    applyHeaderColors()
    composerShell.background = roundedField(colors.composerBackground)
    composerShell.elevation = dp(3).toFloat()
    inputShell.background = roundedField(colors.composerField)
    val replyBg = ColorUtils.withAlpha(colors.text, 0.06f)
    replyBar.background =
      GradientDrawable().apply {
        cornerRadius = dp(10).toFloat()
        // backgroundSelected stand-in: slightly darker field tint
        setColor(replyBg)
      }
    val replyLp = replyBar.layoutParams as? LinearLayout.LayoutParams
    if (replyLp != null) {
      replyLp.setMargins(dp(6), dp(6), dp(6), 0)
      replyBar.layoutParams = replyLp
    }
    replyLabel.setTextColor(colors.textSecondary)
    replyClear.setTextColor(colors.textSecondary)
    input.setTextColor(colors.text)
    input.setHintTextColor(colors.textSecondary)
    statusLabel.setTextColor(colors.textSecondary)
    input.background = null
    applyThreadBackground()
    attachButton.setTextColor(colors.tint)
    attachButton.background = actionSurface(colors.tintMuted, colors.tint, dp(22))
    expandComposerButton.setTextColor(colors.tint)
    expandComposerButton.background = actionSurface(colors.tintMuted, colors.tint, dp(22))
    applyChipColors()
    updateSendEnabled()
    updateExpandComposerButton()
    applyImeLift(animated = false)
  }

  fun scrollToEnd(animated: Boolean) {
    val count = adapter.itemCount
    if (count <= 0) return
    if (animated) {
      recycler.smoothScrollToPosition(count - 1)
    } else {
      // On a normal LinearLayoutManager, offset=0 pins the TOP of the last
      // row. During IME resize that can leave a freshly sent bubble behind the
      // keyboard until it closes. Materialize the tail, then align its bottom;
      // RecyclerView scrolls the older rows as one stable sheet.
      recycler.scrollToPosition(count - 1)
      recycler.post {
        val last = layoutManager.findViewByPosition(count - 1) ?: return@post
        val targetBottom = recycler.height - recycler.paddingBottom
        val delta = last.bottom - targetBottom
        if (delta != 0) recycler.scrollBy(0, delta)
      }
    }
  }

  /** Keep attachment selection/return out of the editor's IME session. */
  private fun dismissImeForMedia() {
    mediaKeepsImeHidden = true
    imeDismissRequested = true
    imeOpeningGrace = false
    stopFocusImePoll()
    if (keyboardHeight > dp(48) || lastGoodKeyboardHeight > dp(48)) {
      imeAnimationPending = true
      removeCallbacks(imeAnimationPendingTask)
      postDelayed(imeAnimationPendingTask, 120L)
    }
    // A touch-focusable clickable button consumes the first tap to acquire
    // focus (View.onTouchEvent skips performClick when focus is taken).
    // Park focus on the chat container instead, keeping the draft intact.
    isFocusable = true
    isFocusableInTouchMode = true
    requestFocus()
    if (input.hasFocus()) input.clearFocus()
    val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
    imm?.hideSoftInputFromWindow(input.windowToken, 0)
    ChatRenderTrace.log("media-ime-dismiss kb=$keyboardHeight focused=${input.hasFocus()}")
  }

  /** Settle existing history at the bottom before JS inserts a media row. */
  fun prepareMediaSend(onReady: () -> Unit) {
    ChatRenderTrace.start("media-send")
    if (!mediaKeepsImeHidden || input.hasFocus()) dismissImeForMedia()
    cancelTailMotion()
    recycler.stopScroll()
    scrollTargetArmed = false
    pendingScrollId = null
    val startedAt = SystemClock.uptimeMillis()
    var stableFrames = 0
    var previousHeight = -1
    val settle = object : Runnable {
      override fun run() {
        if (!isAttachedToWindow || !recycler.isAttachedToWindow) {
          onReady()
          return
        }
        val elapsed = SystemClock.uptimeMillis() - startedAt
        // Wait for keyboard closure and the committed bottom viewport before
        // inserting. Picker dismissal must not reopen the editor's keyboard.
        val moving = keyboardHeight > dp(48) || imeAnimationRunning || imeAnimationPending ||
          liftAnimator?.isRunning == true || recycler.isComputingLayout ||
          recycler.hasPendingAdapterUpdates()
        stableFrames = if (!moving && elapsed >= 80L && recycler.height == previousHeight) {
          stableFrames + 1
        } else 0
        previousHeight = recycler.height
        if (stableFrames < 2 && elapsed < 2_000L) {
          recycler.postOnAnimation(this)
          return
        }
        ChatRenderTrace.log("media-send-ready wait=${elapsed}ms height=${recycler.height} ime=$keyboardHeight moving=$moving")
        if (contentFitsViewport()) {
          // A one-screen thread stays top-aligned; there is no tail to seek.
          layoutManager.stackFromEnd = false
          layoutManager.scrollToPositionWithOffset(0, 0)
        } else {
          scrollToEnd(animated = false)
        }
        // Resolve after scrollToEnd's measured correction has completed.
        recycler.postOnAnimation { recycler.postOnAnimation { onReady() } }
      }
    }
    recycler.postOnAnimation(settle)
  }

  private fun submit() {
    if (sendDisabled) {
      Log.w("LLCHAT_SEND", "composer submit blocked disabled=true config=${sessionConfiguration()?.optString("conversationId")?.take(10)}")
      return
    }
    val text = input.text?.toString()?.trim().orEmpty()
    if (text.isEmpty()) {
      Log.w("LLCHAT_SEND", "composer submit ignored empty=true")
      return
    }
    val origin = TelegramTextMessageHandoff.capture(input, this, text)
    val draft = inputShell.sendMessageInternal(text, replyToJson, replyPreviewLocal, replyBar.visibility == View.VISIBLE, origin?.layout)
    // Detach this reply before dispatch. An older completion cannot erase a
    // new reply, and rapid sends cannot reuse the preceding quotation.
    replyToJson = null
    setReplyPreview("", force = true)
    updateSendEnabled()
    onSend(draft, origin)
    // Keep the existing input connection when sending from the open keyboard.
    if (!input.hasFocus()) {
      requestComposerFocus(showIme = true)
    }
  }

  private fun resumeComposerIme() {
    if (mediaKeepsImeHidden) ChatRenderTrace.start("media-composer-resume")
    mediaKeepsImeHidden = false
    imeDismissRequested = false
    imeHiddenLatch = false
    removeCallbacks(imeHiddenSettle)
    removeCallbacks(imeCloseProbe)
    imeCloseProbeScheduled = false
    imeCloseProbeAttempts = 0
  }

  fun requestComposerFocus(showIme: Boolean) {
    if (showIme) resumeComposerIme()
    input.isFocusable = true
    input.isFocusableInTouchMode = true
    val alreadyFocused = input.hasFocus()
    val focused = input.requestFocus()
    Log.i(TAG, "requestComposerFocus focused=$focused showIme=$showIme")
    // A new focus synchronously invokes onFocusChange, which owns the first
    // show request. Only explicitly show when focus was already present.
    if (showIme && alreadyFocused) showIme()
  }

  private fun showIme() {
    if (mediaKeepsImeHidden) return
    // A rapid explicit reopen still revokes a prior close, even if the IME
    // request itself is throttled below.
    imeDismissRequested = false
    imeHiddenLatch = false
    removeCallbacks(imeHiddenSettle)
    val now = SystemClock.uptimeMillis()
    if (now - lastImeShowRequestAt < 80L) return
    lastImeShowRequestAt = now
    imeOpeningGrace = true
    imeWiaProgressFrames = 0
    imeWiaPeakLift = 0
    imeAssistSuppressUntil = 0L
    if (keyboardHeight <= dp(48)) {
      imeAnimationPending = true
      removeCallbacks(imeAnimationPendingTask)
      // Pixel will hand ownership to WindowInsetsAnimation before this fires.
      // MIUI builds without animation callbacks fall back to KC + measured height.
      postDelayed(imeAnimationPendingTask, 120L)
    }
    val activity = findActivity() ?: return
    claimWindowForChatIme(activity)
    val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
    if (imm == null) {
      Log.w(TAG, "showIme: no InputMethodManager")
      return
    }
    if (inputConnectionNeedsRestart) {
      imm.restartInput(input)
      inputConnectionNeedsRestart = false
    }
    val shown = imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
    Log.i(TAG, "showIme shown=$shown kb=$keyboardHeight nav=$navInset")
    if (!shown) {
      input.postDelayed({
        if (input.hasFocus() && !mediaKeepsImeHidden) {
          imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
      }, 32L)
    }
    startFocusImePoll()
  }

  /** Save the previous mode once, then use the chat's insets-driven IME layout. */
  private fun claimWindowForChatIme(activity: Activity) {
    val window = (hostWindow ?: activity.window)
    if (softInputOwnerToken == 0L) {
      previousSoftInputMode = window.attributes.softInputMode
      softInputOwnerToken = ++softInputOwnerSequence
      activeSoftInputOwner = softInputOwnerToken
    }
    if (window.attributes.softInputMode != WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING) {
      window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
    }
    Log.i(TAG, "claimed softInputMode=ADJUST_NOTHING")
  }

  private fun startFocusImePoll() {
    stopFocusImePoll()
    focusPollTicks = 0
    val poll =
      object : Runnable {
        override fun run() {
          if (imeHiddenLatch || !input.hasFocus()) {
            imeOpeningGrace = false
            focusPoll = null
            return
          }
          // WIA owns the lift — do not recompute / invent heights underneath.
          if (imeAnimationRunning || imeAnimationPending) {
            focusPoll = this
            postDelayed(this, 100)
            return
          }
          focusPollTicks += 1
          // Suppress blocks jittery nudges, but recompute still recovers lift=0
          // under a live IME (screenshot / agent.69).
          recomputeKeyboardHeight(layoutRoot)
          if (focusPollTicks >= 20) {
            imeOpeningGrace = false
          }
          // Once the keyboard is stably measured, stop polling — continued
          // recomputes around the 2s mark caused a late sink on Pixel (agent.66 §2).
          val stable = keyboardHeight > dp(48) && !imeOpeningGrace && focusPollTicks >= 10
          if (!imeHiddenLatch && input.hasFocus() && focusPollTicks < 40 && !stable) {
            focusPoll = this
            postDelayed(this, 100)
          } else {
            imeOpeningGrace = false
            focusPoll = null
          }
        }
      }
    focusPoll = poll
    postDelayed(poll, 32)
  }

  private fun stopFocusImePoll() {
    focusPoll?.let { removeCallbacks(it) }
    focusPoll = null
    focusPollTicks = 0
  }

  private fun updateSendEnabled() {
    val hasText = !input.text.isNullOrBlank()
    val enabled = hasText && !sendDisabled
    if (sendButton.isEnabled != enabled) sendButton.isEnabled = enabled
    val fill = if (enabled) colors.tint else ColorUtils.withAlpha(colors.textSecondary, 0.20f)
    if (sendButtonFill != fill) {
      sendButtonFill = fill
      sendButton.background = roundedField(fill)
    }
    val ink = if (enabled) NativeUiStyle.onFill(colors.tint) else ColorUtils.withAlpha(colors.textSecondary, 0.72f)
    if (sendButton.currentTextColor != ink) sendButton.setTextColor(ink)
    val canAttach = attachEnabled && !sendDisabled
    val attachAlpha = if (canAttach) 1f else 0.35f
    if (attachButton.alpha != attachAlpha) attachButton.alpha = attachAlpha
    if (attachButton.isEnabled != canAttach) attachButton.isEnabled = canAttach
  }

  /** Measure the unrestricted layout to detect overflow beyond the inline editor. */
  private fun updateExpandComposerButton() {
    if (input.width <= 0 || input.text.isNullOrEmpty()) {
      expandComposerButton.visibility = View.GONE
      return
    }
    val availableWidth = (input.width - input.paddingLeft - input.paddingRight).coerceAtLeast(1)
    val fullLayout = android.text.StaticLayout.Builder
      .obtain(input.text, 0, input.text.length, input.paint, availableWidth)
      .setAlignment(android.text.Layout.Alignment.ALIGN_NORMAL)
      .setIncludePad(input.includeFontPadding)
      .build()
    val shouldExpand = fullLayout.lineCount > ChatActivityEnterView.MAX_INLINE_LINES
    val nextVisibility = if (shouldExpand) View.VISIBLE else View.GONE
    if (expandComposerButton.visibility != nextVisibility) {
      expandComposerButton.visibility = nextVisibility
      composerInputRow.requestLayout()
    }
  }

  /** Open an in-place native editor while keeping the same draft and send flow. */
  private fun showExpandedComposer() {
    val dialog = Dialog(context)
    val panel = LinearLayout(context).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(16), dp(12), dp(16), dp(14))
      background = GradientDrawable().apply {
        cornerRadius = dp(18).toFloat()
        setColor(this@NativeChatThreadView.colors.composerBackground)
      }
    }
    val toolbar = LinearLayout(context).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
    }
    val title = TextView(context).apply {
      text = "Message"
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
      setTextColor(colors.text)
      layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f)
      gravity = Gravity.CENTER_VERTICAL
    }
    val done = TextView(context).apply {
      text = "Done"
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
      setTextColor(colors.tint)
      gravity = Gravity.CENTER
      setPadding(dp(12), 0, dp(4), 0)
      minHeight = dp(42)
      isClickable = true
      isFocusable = true
    }
    val expandedInput = EditText(context).apply {
      setText(input.text)
      setSelection(selectionEnd.coerceAtLeast(0))
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
      setTextColor(colors.text)
      setHintTextColor(colors.textSecondary)
      hint = input.hint
      inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
        InputType.TYPE_TEXT_FLAG_MULTI_LINE
      imeOptions = EditorInfo.IME_ACTION_NONE or EditorInfo.IME_FLAG_NO_ENTER_ACTION
      setSingleLine(false)
      minLines = 5
      maxLines = 12
      gravity = Gravity.TOP or Gravity.START
      setPadding(dp(12), dp(12), dp(12), dp(12))
      background = roundedField(colors.composerField)
      layoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
      ).apply {
        topMargin = dp(8)
      }
    }
    toolbar.addView(title)
    toolbar.addView(done)
    panel.addView(toolbar)
    panel.addView(expandedInput)
    dialog.setContentView(panel)
    dialog.window?.let { window ->
      window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
      window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
      window.setDimAmount(0.24f)
      window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
      window.setSoftInputMode(
        WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
          WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE,
      )
    }
    done.setOnClickListener { dialog.dismiss() }
    dialog.setOnDismissListener {
      val draft = expandedInput.text?.toString().orEmpty()
      input.setText(draft)
      input.setSelection(draft.length)
      updateSendEnabled()
      updateExpandComposerButton()
      requestComposerFocus(showIme = true)
    }
    dialog.show()
    dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    expandedInput.requestFocus()
    expandedInput.post {
      (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
        ?.showSoftInput(expandedInput, InputMethodManager.SHOW_IMPLICIT)
    }
  }

  private fun applyImeLift(animated: Boolean) {
    // Media selection intentionally closes IME; allow that close to finish
    // under the overlay instead of deferring another motion until dismissal.
    if (attachmentPanelVisible && !mediaKeepsImeHidden) return
    val kb = keyboardHeight.coerceAtLeast(0)
    val liftTarget = kb.toFloat()

    if (liftTarget.toInt() != lastLoggedLift) {
      lastLoggedLift = liftTarget.toInt()
      Log.i(
        TAG,
        "imeLayout spacer=$liftTarget gap=$navOverlap kb=$kb est=$estimateHeight nav=$navInset overlap=$navOverlap latch=$imeHiddenLatch grace=$imeOpeningGrace focused=${input.hasFocus()}",
      )
    }
    recycler.setPadding(0, dp(8), 0, 0)

    updateHomeGap()
    val platformImeVisible = ViewCompat.getRootWindowInsets(this)
      ?.isVisible(WindowInsetsCompat.Type.ime()) == true
    val hasImeViewportState = imeMotionInFlight || imeAnimationRunning || imeAnimationPending ||
      appliedLift > 1f || imeCommittedListTravel != 0 ||
      (imeSpacer.layoutParams?.height ?: 0) > 1 ||
      kotlin.math.abs(composerShell.translationY) > 1f ||
      kotlin.math.abs(recyclerHost.translationY) > 1f
    if (liftTarget <= 1f && !platformImeVisible && !hasImeViewportState) {
      imeHiddenLatch = true
      return
    }
    if (!animated) {
      liftAnimator?.cancel()
      liftAnimator = null
      imeAnimationTarget = liftTarget
      if (!imeAnimationRunning) {
        beginImeMotion()
        finishImeMotion(liftTarget.toInt())
      }
      return
    }
    if (liftAnimator?.isRunning == true && imeAnimationTarget == liftTarget) return
    imeAnimationTarget = liftTarget
    val currentLift = ((imeSpacer.layoutParams?.height ?: 0) - composerShell.translationY).coerceAtLeast(0f)
    if (kotlin.math.abs(currentLift - liftTarget) < 1f) return
    liftAnimator?.cancel()
    beginImeMotion()
    var cancelled = false
    liftAnimator = ValueAnimator.ofFloat(currentLift, liftTarget).apply {
      duration = IME_FALLBACK_DURATION_MS
      interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
      addUpdateListener { frame ->
        val value = frame.animatedValue as Float
        updateImeMotion(value.toInt())
      }
      addListener(object : android.animation.AnimatorListenerAdapter() {
        override fun onAnimationCancel(animation: android.animation.Animator) {
          cancelled = true
        }

        override fun onAnimationEnd(animation: android.animation.Animator) {
          if (!cancelled) finishImeMotion(liftTarget.toInt())
        }
      })
      start()
    }
  }

  private fun beginImeMotion() {
    val spacerLp = imeSpacer.layoutParams as? LinearLayout.LayoutParams
    val committedSpacer = (spacerLp?.height ?: imeSpacer.height).coerceAtLeast(0)
    recyclerHost.animate().cancel()
    if (!imeMotionInFlight) {
      cancelTailMotion()
      recycler.stopScroll()
      // Translate the painted sheet as a texture while the keyboard owns it.
      // Keep text/media rasterization stable across all intermediate frames.
      imePreviousLayerType = recyclerHost.layerType
      recyclerHost.setLayerType(View.LAYER_TYPE_HARDWARE, null)
      // Re-evaluate on closing too: messages may have arrived while IME was
      // open. An empty adapter has range=0 and is explicitly a short thread.
      imeMotionShortChat = ImeViewportPolicy.isShortThread(
        adapter.itemCount,
        measuredImeContentHeight(),
        recycler.height + committedSpacer,
      )
    }
    imeMotionInFlight = true
    val visibleLift = (committedSpacer - composerShell.translationY).coerceAtLeast(0f)
    imeMotionStartLift = visibleLift
    if (imeMotionShortChat) {
      // Expand before the first closing frame. RecyclerView may clamp the old
      // scroll offset as the full-height pane returns; preserve that exact
      // visual position with translation, then release it with the IME curve.
      // Deferring this expansion until onEnd caused a second 240ms return.
      val anchor = imeAnchorRow()
      val priorTop = anchor?.let { it.second + recyclerHost.translationY }
      commitImeViewport(spacer = 0, listTranslation = 0f)
      val afterTop = anchor?.let { imeAnchorTop(it.first) }
      imeShortStartTranslation =
        if (priorTop != null && afterTop != null) priorTop - afterTop else 0f
      recyclerHost.translationY = imeShortStartTranslation
      composerShell.translationY = -visibleLift
      imeCommittedListTravel = 0
      Log.i(TAG, "imeShortStart lift=$visibleLift translation=$imeShortStartTranslation rows=${adapter.itemCount}")
      return
    }
    val visibleListTravel = imeCommittedListTravel - recyclerHost.translationY.toInt()
    // Animate inside the full-height viewport. A reduced viewport translated
    // downward exposes an unlaid-out strip above the oldest visible row, which
    // then pops in when the final layout lands.
    commitImeViewport(spacer = 0, listTranslation = -visibleListTravel.toFloat())
    imeCommittedListTravel = 0
    composerShell.translationY = -visibleLift
  }

  private fun measuredImeContentHeight(): Int {
    if (adapter.itemCount == 0) return 0
    val first = layoutManager.findViewByPosition(0)
    val last = layoutManager.findViewByPosition(adapter.itemCount - 1)
    if (first == null || last == null) {
      val scrollRange = recycler.computeVerticalScrollRange()
      // During the first IME frame, RecyclerView may not yet expose adapter
      // position 0/last even though every short-thread row has been laid out.
      // Use the actual visible child bounds in that case instead of allowing a
      // transient zero scroll range to classify the thread as long.
      if (recycler.childCount >= adapter.itemCount && recycler.childCount > 0) {
        var top = Int.MAX_VALUE
        var bottom = Int.MIN_VALUE
        for (index in 0 until recycler.childCount) {
          val child = recycler.getChildAt(index) ?: continue
          val params = child.layoutParams as? ViewGroup.MarginLayoutParams
          top = minOf(top, layoutManager.getDecoratedTop(child) - (params?.topMargin ?: 0))
          bottom = maxOf(bottom, layoutManager.getDecoratedBottom(child) + (params?.bottomMargin ?: 0))
        }
        if (top != Int.MAX_VALUE && bottom != Int.MIN_VALUE) {
          return (bottom - top + recycler.paddingTop + recycler.paddingBottom).coerceAtLeast(0)
        }
      }
      return scrollRange
    }
    val topMargin = (first.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin ?: 0
    val bottomMargin = (last.layoutParams as? ViewGroup.MarginLayoutParams)?.bottomMargin ?: 0
    return (layoutManager.getDecoratedBottom(last) + bottomMargin -
      layoutManager.getDecoratedTop(first) + topMargin + recycler.paddingTop + recycler.paddingBottom)
      .coerceAtLeast(0)
  }

  /**
   * Swaps the IME spacer for an equivalent list translation (or back) without
   * moving any visible row.
   *
   * Long threads use stackFromEnd: LinearLayoutManager already keeps the
   * composer-adjacent edge stable across a height change (getTotalSpaceChange),
   * so an extra scrollToPositionWithOffset double-shifts the list and reads as
   * jitter at commit. Top-aligned short threads need an explicit top anchor.
   */
  private fun commitImeViewport(spacer: Int, listTranslation: Float) {
    val lp = imeSpacer.layoutParams as? LinearLayout.LayoutParams
    val spacerChanged = lp != null && lp.height != spacer
    val translationShift = Math.round(recyclerHost.translationY - listTranslation)
    if (!spacerChanged && translationShift == 0) {
      recyclerHost.translationY = listTranslation
      return
    }
    val stackFromEnd = layoutManager.stackFromEnd
    val observedAnchor = imeAnchorRow()
    val observedTop = observedAnchor?.let { it.second + recyclerHost.translationY }
    val anchor = if (stackFromEnd) null else observedAnchor
    if (lp != null && spacerChanged) {
      lp.height = spacer
      imeSpacer.layoutParams = lp
    }
    val restoreOffset = anchor?.let { it.second + translationShift }
    if (anchor != null && restoreOffset != null &&
      recycler.scrollState != RecyclerView.SCROLL_STATE_DRAGGING) {
      layoutManager.scrollToPositionWithOffset(anchor.first, restoreOffset)
    }
    layoutImeViewportNow()
    recyclerHost.translationY = listTranslation
    val anchorDelta = observedAnchor?.let { before ->
      layoutManager.findViewByPosition(before.first)?.let { view ->
        val margin = (view.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin ?: 0
        val top = layoutManager.getDecoratedTop(view) - margin - recycler.paddingTop
        observedTop?.let { top + listTranslation - it }
      }
    }
    Log.i(
      TAG,
      "imeViewport spacer=$spacer shift=$translationShift anchor=${anchor?.first}:${anchor?.second}->$restoreOffset anchorDelta=$anchorDelta stackFromEnd=$stackFromEnd short=$imeMotionShortChat",
    )
  }

  // A settled open keyboard owns its spacer, but does not own list motion.
  private fun canAnimateTail() = TelegramMessageBatchMotion.allowed(
    movingIme = imeMotionInFlight || imeAnimationRunning || imeAnimationPending,
    navigating = adapter.visualTransitionInProgress,
    attached = recycler.isAttachedToWindow && recycler.itemAnimator === messageAnimator,
    idle = recycler.scrollState == RecyclerView.SCROLL_STATE_IDLE,
    animations = ChatMotion.animationsEnabled(),
  )

  private fun imeOwnsViewport(): Boolean =
    imeAnimationRunning || imeMotionInFlight || appliedLift > 1f ||
      composerShell.translationY != 0f || recyclerHost.translationY != 0f ||
      (imeSpacer.layoutParams?.height ?: 0) > 1

  /** Adapter position and padded-top offset of the visible row nearest the composer. */
  private fun imeAnchorRow(): Pair<Int, Int>? {
    if (recycler.height <= 0) return null
    val position = layoutManager.findLastVisibleItemPosition()
    if (position == RecyclerView.NO_POSITION) return null
    val view = layoutManager.findViewByPosition(position) ?: return null
    val topMargin = (view.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin ?: 0
    return position to (layoutManager.getDecoratedTop(view) - topMargin - recycler.paddingTop)
  }

  private fun imeAnchorTop(position: Int): Float? {
    val view = layoutManager.findViewByPosition(position) ?: return null
    val margin = (view.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin ?: 0
    return (layoutManager.getDecoratedTop(view) - margin - recycler.paddingTop).toFloat()
  }

  private fun updateHomeGap() {
    // Reserve only the system-bar area intersecting this view. Fitted MIUI
    // content already ends above its nav bar; edge-to-edge Pixel may overlap it.
    val gapTarget = navOverlap.coerceAtLeast(0)
    val gapLp = homeGap.layoutParams as? LinearLayout.LayoutParams ?: return
    if (gapLp.height != gapTarget) {
      gapLp.height = gapTarget
      homeGap.layoutParams = gapLp
    }
  }

  private fun listTravelForIme(lift: Int): Int =
    if (imeMotionShortChat) 0 else lift.coerceAtLeast(0)

  /**
   * ExpoView defers requestLayout to a posted measure pass, which lands after
   * the next draw. Translations change immediately, so the viewport must be
   * laid out in the same turn or one frame shows the composer and rows jumping.
   */
  private fun layoutImeViewportNow() {
    if (width <= 0 || height <= 0) return
    measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
      MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
    layout(left, top, right, bottom)
  }

  private fun updateImeMotion(lift: Int) {
    composerShell.translationY = -lift.coerceAtLeast(0).toFloat()
    recyclerHost.translationY = if (imeMotionShortChat) {
      // On keyboard open, keep short history top-aligned until its tail would
      // overlap the raised composer. Moving the whole list by the full IME
      // height pushed a single message off the top of the screen. On close,
      // interpolate the measured anchor correction back to zero.
      if (imeMotionStartLift <= 1f) {
        val tail = layoutManager.findViewByPosition(adapter.itemCount - 1)
        if (tail == null || adapter.itemCount == 0) {
          0f
        } else {
          val tailLocation = IntArray(2)
          val composerLocation = IntArray(2)
          tail.getLocationOnScreen(tailLocation)
          composerShell.getLocationOnScreen(composerLocation)
          val tailBottom = tailLocation[1] + tail.height
          ImeViewportPolicy.shortThreadOverlapTranslation(
            tailBottom = tailBottom.toFloat(),
            composerTop = composerLocation[1].toFloat(),
            currentListTranslation = recyclerHost.translationY,
            gap = dp(8).toFloat(),
          )
        }
      } else {
        ImeViewportPolicy.shortReturnTranslation(imeShortStartTranslation, imeMotionStartLift, lift)
      }
    } else -listTravelForIme(lift).toFloat()
  }

  private fun finishImeMotion(targetLift: Int) {
    val target = targetLift.coerceAtLeast(0)
    if (imeMotionShortChat) {
      finishShortImeMotion(target)
      return
    }
    val targetTravel = listTravelForIme(target)
    commitImeViewport(spacer = target, listTranslation = 0f)
    imeCommittedListTravel = targetTravel
    composerShell.translationY = 0f
    appliedLift = target.toFloat()
    imeMotionInFlight = false
    releaseImeSheet()
    Log.i(TAG, "imeCommit target=$target travel=$targetTravel short=$imeMotionShortChat stackFromEnd=${layoutManager.stackFromEnd}")
    if (target <= dp(1)) {
      imeCommittedListTravel = 0
      imeMotionShortChat = false
    }
  }

  private fun finishShortImeMotion(target: Int) {
    // KC assist can deliver a closing frame without WIA.onProgress. Apply the
    // same curve before committing its viewport, rather than starting another
    // list animator after the keyboard has already disappeared.
    updateImeMotion(target)
    val anchor = imeAnchorRow()
    val priorTop = anchor?.let { it.second + recyclerHost.translationY }
    commitImeViewport(spacer = target, listTranslation = 0f)
    composerShell.translationY = 0f
    appliedLift = target.toFloat()
    imeCommittedListTravel = 0
    imeMotionInFlight = false

    // Keep the endpoint unchanged across the layout/translation swap. On a KC
    // intermediate close, any residual is carried into its next frame. At
    // lift=0 the full viewport is already laid out and the residual is zero.
    val afterTop = anchor?.let { imeAnchorTop(it.first) }
    val correction = if (priorTop != null && afterTop != null) priorTop - afterTop else 0f
    recyclerHost.translationY = correction
    val tail = layoutManager.findViewByPosition(adapter.itemCount - 1)
    val overflow = if (adapter.itemCount == 0) 0 else if (tail != null) {
      val margin = (tail.layoutParams as? ViewGroup.MarginLayoutParams)?.bottomMargin ?: 0
      (layoutManager.getDecoratedBottom(tail) + margin + correction.toInt() - recycler.height + recycler.paddingBottom)
        .coerceAtLeast(0)
    } else ImeViewportPolicy.tailOverflow(
      measuredImeContentHeight(), recycler.height - recycler.paddingBottom,
      recycler.computeVerticalScrollOffset(),
    )
    if (target > 0 && target >= imeMotionStartLift && overflow > 0 && adapter.itemCount > 0) {
      // The IME transition has already animated this change.
      alignMeasuredTail()
    }
    Log.i(TAG, "imeShortCommit target=$target start=$imeMotionStartLift rows=${adapter.itemCount} overflow=$overflow correction=$correction")
    if (target <= dp(1)) imeMotionShortChat = false
    releaseImeSheet()
  }

  private fun releaseImeSheet() {
    imePreviousLayerType?.let { recyclerHost.setLayerType(it, null) }
    imePreviousLayerType = null
    if (isAttachedToWindow) messageUpdates.resume()
  }

  /**
   * Only used when a live batch did not already resolve the final layout.
   */
  private fun settleTailAfterUpdate(wasAtEnd: Boolean, forceTail: Boolean) {
    if (!wasAtEnd && !forceTail) return
    if (!wasAtEnd) scrollToEnd(animated = false) else alignMeasuredTail()
  }

  // Fallback for disabled animations, IME commits and explicit tail jumps.
  private fun alignMeasuredTail() {
    val last = layoutManager.findViewByPosition(adapter.itemCount - 1)
    if (last == null) {
      scrollToEnd(animated = false)
      return
    }
    val overflow = layoutManager.getDecoratedBottom(last) - recycler.height + recycler.paddingBottom
    if (overflow > 0) recycler.scrollBy(0, overflow)
  }

  private fun cancelTailMotion() {
    adapter.finishAlbumLayout()
    chatList.cancel()
    if (recycler.scrollState == RecyclerView.SCROLL_STATE_SETTLING) {
      recycler.stopScroll()
    }
  }

  private fun roundedField(color: Int): GradientDrawable =
    GradientDrawable().apply {
      cornerRadius = dp(22).toFloat()
      setColor(color)
    }

  private fun findActivity(): Activity? {
    hostActivity?.let { return it }
    var ctx: Context? = context
    while (ctx is ContextWrapper) {
      if (ctx is Activity) return ctx
      ctx = ctx.baseContext
    }
    return null
  }

  private fun dp(value: Int): Int =
    TypedValue.applyDimension(
      TypedValue.COMPLEX_UNIT_DIP,
      value.toFloat(),
      resources.displayMetrics,
    ).toInt()

  companion object {
    /** ~0.78 alpha Chats action-card fill (shared by card + arrow). */
    private var softInputOwnerSequence = 0L
    private var activeSoftInputOwner = 0L
    private const val PAYLOAD_SELECTION = "selection"
    private const val HISTORY_PREFETCH_THRESHOLD_ROWS = 24
    private const val HISTORY_REQUEST_FALLBACK_MS = 1_500L
    private const val INITIAL_SCROLL_RESOLVE_TIMEOUT_MS = 900L
    /** MIUI endpoint-only IME fallback; matches the panel and avoids a fast ghosting settle. */
    private const val IME_FALLBACK_DURATION_MS = 320L
    private const val IME_CONTROLLER_FRAME_PRIORITY_MS = 160L
    private const val IME_CONTROLLER_SETTLE_MS = 80L
    private const val MEDIA_PERMISSION_REQUEST_CODE = 0xC417
    private const val CAMERA_CELL_TAG = "chat-camera-cell"
    private const val MEDIA_DIM_TAG = "chat-media-dim"
    private const val MEDIA_STATUS_SCRIM_TAG = "chat-media-status-scrim"
    private const val MEDIA_NAV_SCRIM_TAG = "chat-media-nav-scrim"
    private const val MEDIA_CLOSE_TAG = "chat-media-close"
    private const val MEDIA_VIDEO_CENTER_TAG = "chat-media-video-center-play"
    private const val MEDIA_VIDEO_CONTROLS_TAG = "chat-media-video-controls"
  }
}

/** Small filled triangle for the long-press card, pointing at the bubble. */
private class TriangleView(
  context: Context,
  private val pointDown: Boolean,
  fill: Int,
) : View(context) {
  private val trianglePaint =
    android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
      color = fill
      style = android.graphics.Paint.Style.FILL
    }
  private val path = android.graphics.Path()

  override fun onDraw(canvas: android.graphics.Canvas) {
    super.onDraw(canvas)
    val w = width.toFloat()
    val h = height.toFloat()
    path.reset()
    if (pointDown) {
      path.moveTo(0f, 0f)
      path.lineTo(w, 0f)
      path.lineTo(w / 2f, h)
    } else {
      path.moveTo(w / 2f, 0f)
      path.lineTo(0f, h)
      path.lineTo(w, h)
    }
    path.close()
    canvas.drawPath(path, trianglePaint)
  }
}

private class SimpleTextWatcher(
  private val onChanged: () -> Unit,
) : android.text.TextWatcher {
  override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
  override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
  override fun afterTextChanged(s: android.text.Editable?) = onChanged()
}

private const val TAG = "ChatThread"
