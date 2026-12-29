package expo.modules.chatthread

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.View

import android.widget.FrameLayout
import org.json.JSONObject

/** Owns the Chat window independently of Fabric/Expo route transitions. */
internal class NativeChatWindow(
  private val activityProvider: () -> Activity?,
  private val surface: NativeChatThreadView,
  private val onOpened: () -> Unit,
  private val onClosed: () -> Unit,
  private val transientContext: () -> org.json.JSONObject = { org.json.JSONObject() },
  private val profileOnly: Boolean = false,
  private val membersOnly: Boolean = false,
  private val initialPeer: String? = null,
  private val initialOrigin: Map<String, Any?>? = null,
) {
  private var hostedActivity: Activity? = null
  private var trace: NativeWindowTrace? = null
  private var rootMotion: TelegramPageMotion? = null
  private val createdAt = android.os.SystemClock.elapsedRealtime()
  private var pages: NativeChatPageLayout? = null
  private var profileLoading = false
  private var closing = false
  private var disposed = false
  private var ready = surface.presentationReady
  private var opened = false
  private var entering = false
  private var contentInsetsApplied = false
  private var initialContentPresented = false
  private var hostPresented = false
  private var generation = 0
  private data class Child(
    val surface: NativeChatThreadView,
    val staging: FrameLayout,
    val page: NativeChatPageLayout.Page,
    var ready: Boolean = false,
    var presented: Boolean = false,
  )
  private val children = LinkedHashMap<Double, Child>()

  /** Nested chats share this window's page stack and back gesture. */
  fun canHostChild(): Boolean = opened && !closing && !disposed && pages != null

  fun pushSurface(id: Double, child: NativeChatThreadView, onOpened: () -> Unit, onClosed: () -> Unit) {
    val stack = pages ?: error("Native page host is unavailable")
    check(canHostChild() && !children.containsKey(id))
    check(child.parent == null)
    val staging = FrameLayout(stack.context).apply {
      alpha = 0f
      importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }
    var openedOnce = false
    val page = object : NativeChatPageLayout.Page {
      override val key = "session-$id"
      override val view: View = staging
      override fun onEntering() { child.setVisualTransitionInProgress(true) }
      override fun onShown() {
        child.setVisualTransitionInProgress(false)
        if (!openedOnce) { openedOnce = true; onOpened() }
      }
      override fun onCovered() { child.setVisualTransitionInProgress(false) }
      override fun canPreviewBack() = child.canPreviewNativeBack()
      override fun consumeBack() = child.consumeNativeBack()
      override fun onRemoved() {
        child.setVisualTransitionInProgress(false)
        (child.parent as? android.view.ViewGroup)?.removeView(child)
        child.hostWindow = null
        child.hostActivity = null
        children.remove(id)
        onClosed()
      }
    }
    children[id] = Child(child, staging, page)
    child.hostActivity = surface.hostActivity
    child.hostWindow = hostedActivity?.window
    staging.addView(child, FrameLayout.LayoutParams(-1, -1))
    // Measure the new list under the visible page until its opening anchor is ready.
    stack.addView(staging, 0, FrameLayout.LayoutParams(-1, -1))
    if (child.presentationReady) markReady(child)
  }

  fun removeSurface(id: Double): Boolean {
    val child = children[id] ?: return false
    if (!child.presented) {
      (child.staging.parent as? android.view.ViewGroup)?.removeView(child.staging)
      child.staging.removeView(child.surface)
      children.remove(id)
      child.surface.hostWindow = null
      child.surface.hostActivity = null
      child.page.onRemoved()
      scheduleReadyChildren()
      return true
    }
    return pages?.removeFrom(child.page.key) == true
  }

  fun markReady(child: NativeChatThreadView) {
    if (child === surface) { markReady(); return }
    val entry = children.entries.firstOrNull { it.value.surface === child } ?: return
    entry.value.ready = true
    scheduleReadyChildren()
  }

  private fun scheduleReadyChildren() {
    val stack = pages ?: return
    stack.postOnAnimation(object : Runnable {
      override fun run() {
        if (disposed || closing) return
        val entry = children.entries.firstOrNull { !it.value.presented } ?: return
        val id = entry.key
        val item = entry.value
        if (!item.ready) return
        if (!stack.canDrag) { stack.postOnAnimation(this); return }
        item.presented = true
        item.staging.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        if (!stack.push(item.page, staged = true)) {
          stack.removeView(item.staging)
          children.remove(id)
          item.page.onRemoved()
        }
        scheduleReadyChildren()
      }
    })
  }

  private fun pushPage(page: NativeChatPageLayout.Page, fromKey: String?) {
    val stack = pages ?: run { page.onRemoved(); return }
    fun attempt() {
      if (disposed || closing || stack.topKey != fromKey) { page.onRemoved(); return }
      if (!stack.canDrag) { stack.postOnAnimation { attempt() }; return }
      val presentedPage = if (!hostPresented && (profileOnly || membersOnly)) object : NativeChatPageLayout.Page by page {
        override fun onEntering() {
          presentHost()
          if (ChatMotion.animationsEnabled()) hostedActivity?.let { NativeActivityPageHost.revealUnderlay(it, stack) }
          page.onEntering()
        }
        override fun onShown() {
          hostedActivity?.let { NativeActivityPageHost.hideUnderlay(it, stack) }
          page.onShown()
        }
      } else page
      if (!stack.push(presentedPage)) page.onRemoved()
    }
    attempt()
  }

  fun show() {
    if (disposed || closing) return
    val existingHost = hostedActivity
    val existingPages = pages
    if (existingHost != null && existingPages != null) {
      if (!hostPresented) return
      NativeActivityPageHost.show(existingHost, existingPages, isLightBars())
      return
    }
    val activity = activityProvider() ?: activity(surface.context) ?: return
    if (activity.isFinishing || activity.isDestroyed) return
    contentInsetsApplied = false
    initialContentPresented = false
    val content = NativeChatPageLayout(activity)
    content.slide = TelegramBackSlide(content, prepare = {
      if (closing || disposed || entering || !opened || !content.canPreviewBack() ||
        children.values.any { !it.presented } || content.visibility != View.VISIBLE) null
      else content.topView?.let { target ->
        val nested = NativeEdgeBackPolicy.hasPreviousPage(content.depth, profileOnly, membersOnly)
        val reveal: (Boolean) -> Unit = { show ->
          if (nested) content.revealUnderlay(show)
          else if (show) NativeActivityPageHost.revealUnderlay(activity, content)
          else NativeActivityPageHost.hideUnderlay(activity, content)
        }
        target to reveal
      }
    }, close = { close(edgeGesture = true) })
    pages = content
    hostedActivity = activity
    androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(content) { view, insets ->
      // Keep the chat page's top/bottom geometry stable while a media dialog
      // temporarily hides system bars. Visible insets become zero during the
      // photo viewer and otherwise make the header jump under the status bar
      // for one frame when that dialog is dismissed.
      val bars = insets.getInsetsIgnoringVisibility(androidx.core.view.WindowInsetsCompat.Type.systemBars())
      if (view.paddingLeft != bars.left || view.paddingTop != bars.top ||
        view.paddingRight != bars.right || view.paddingBottom != bars.bottom
      ) {
        view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
      }
      contentInsetsApplied = true
      presentInitialContent()
      insets
    }
    // Seed the layer from the Activity before its first layout.
    val hostInsets = androidx.core.view.ViewCompat.getRootWindowInsets(activity.window.decorView)
    val bars = hostInsets?.getInsetsIgnoringVisibility(androidx.core.view.WindowInsetsCompat.Type.systemBars())
    val statusHeightId = activity.resources.getIdentifier("status_bar_height", "dimen", "android")
    val fallbackTop = if (statusHeightId != 0) activity.resources.getDimensionPixelSize(statusHeightId)
      else (24f * activity.resources.displayMetrics.density).toInt()
    content.setPadding(0, bars?.top?.coerceAtLeast(fallbackTop) ?: fallbackTop, 0, bars?.bottom ?: 0)
    (surface.parent as? android.view.ViewGroup)?.removeView(surface)
    surface.hostActivity = activity
    surface.hostWindow = activity.window
    content.setRoot(object : NativeChatPageLayout.Page {
      override val key = "chat-${System.identityHashCode(surface)}"
      override val view: View = surface
      override fun canPreviewBack() = surface.canPreviewNativeBack()
    })
    // Wait for the host layer's insets before revealing the list.
    surface.alpha = 0f
    android.util.Log.i("LLCHAT_NAV", "window-show nativeOwner=true")
    trace = NativeWindowTrace(activity.window)
    trace?.begin("prepare")
    NativeActivityPageHost.attach(activity, content, isLightBars(), staged = true,
      backProgress = { content.slide?.progress(it) },
      backCancelled = { content.slide?.cancel() },
      onSuspended = { content.slide?.reset(); content.notifyCovered() },
      onPresented = { content.notifyShown() }) {
      close(edgeGesture = content.slide?.busy == true)
    }
    androidx.core.view.ViewCompat.requestApplyInsets(content)
    presentInitialContent()
  }

  private fun isLightBars(): Boolean =
    androidx.core.graphics.ColorUtils.calculateLuminance(surface.colors.background) > .5

  fun markReady() {
    ready = true
    if (!profileOnly && !membersOnly && contentInsetsApplied) reveal()
  }

  private fun presentHost() {
    val activity = hostedActivity ?: return
    val content = pages ?: return
    if (hostPresented) return
    hostPresented = true
    NativeActivityPageHost.show(activity, content, isLightBars())
  }

  private fun presentInitialContent() {
    if (!contentInsetsApplied || initialContentPresented || disposed || closing) return
    initialContentPresented = true
    if (membersOnly) {
      val config = surface.sessionConfiguration() ?: return close(forceExit = true)
      showMembers(config.optString("groupId"), config.optString("selfIdentityId"))
    } else if (profileOnly) {
      if (surface.sessionConfiguration() == null) return close(forceExit = true)
      showProfile(initialPeer, initialOrigin)
    } else if (ready) reveal()
  }

  private fun freezeDialogs(frozen: Boolean) {
    hostedActivity?.let { NativeConversationListView.setDialogsListFrozen(it, this, frozen) }
  }

  private fun reveal() {
    if (opened || closing || disposed || !contentInsetsApplied) return
    presentHost()
    opened = true
    entering = true
    freezeDialogs(true)
    android.util.Log.i("LLCHAT_NAV", "native-window-ready elapsedMs=${android.os.SystemClock.elapsedRealtime() - createdAt}")
    trace?.end(); trace?.begin("entry")
    val token = generation
    surface.setVisualTransitionInProgress(true)
    surface.alpha = 1f
    if (!ChatMotion.animationsEnabled()) {
      surface.translationX = 0f
      surface.setVisualTransitionInProgress(false)
      entering = false
      freezeDialogs(false)
      trace?.end()
      onOpened()
      return
    }
    hostedActivity?.let { activity -> pages?.let { NativeActivityPageHost.revealUnderlay(activity, it) } }
    surface.alpha = 0f
    surface.translationX = ChatMotion.travel(surface)
    // translationX is already a compositor property on the hardware-accelerated
    // Activity. Forcing a full-surface hardware layer here makes Android build
    // a texture for the entire RecyclerView at animation start; that work lands
    // on the first transition frame and is especially costly for image cells.
    // Telegram's normal ActionBarLayout open path animates its page containers
    // directly; it only promotes a layer for interactive edge tracking.
    rootMotion = TelegramPageMotion(surface, 0f, 1f, ChatMotion.CHAT_ENTER) {
      rootMotion = null
      entering = false
      surface.setVisualTransitionInProgress(false)
      if (token == generation && !disposed && !closing) {
        hostedActivity?.let { activity -> pages?.let { NativeActivityPageHost.hideUnderlay(activity, it) } }
        freezeDialogs(false)
        trace?.end(); onOpened()
      }
    }.also { it.start() }
  }

  fun showProfile(peerId: String? = null, source: Map<String, Any?>? = null, groupOverride: String? = null, sourceSurface: NativeChatThreadView = surface) {
    if (disposed || closing || profileLoading) return
    val config = sourceSurface.sessionConfiguration() ?: return
    if (groupOverride != null) config.put("groupMode", true).put("groupId", groupOverride).put("conversationId", "group:$groupOverride")
    profileLoading = true
    val token = generation
    val fromKey = pages?.topKey
    NativeChatSessionStore.execute {
      val result = runCatching { NativeProfileRepository.profile(sourceSurface.context, config, peerId) }
      pages?.post {
        profileLoading = false
        if (disposed || closing || token != generation || !sourceSurface.isAttachedToWindow || pages?.topKey != fromKey) return@post
        val profile = result.getOrNull()
        if (profile == null) {
          android.widget.Toast.makeText(sourceSurface.context, "Could not load profile", android.widget.Toast.LENGTH_SHORT).show()
          if (profileOnly && pages?.depth == 1) close(forceExit = true)
          return@post
        }
        (source?.get("avatarId") as? Number)?.let { profile.put("avatarId", it.toInt()) }
        val density = sourceSurface.resources.displayMetrics.density
        val origin = source?.let {
          val x = (it["x"] as? Number)?.toFloat() ?: return@let null
          val y = (it["y"] as? Number)?.toFloat() ?: return@let null
          val w = (it["width"] as? Number)?.toFloat() ?: return@let null
          val h = (it["height"] as? Number)?.toFloat() ?: return@let null
          android.graphics.RectF(x * density, y * density, (x + w) * density, (y + h) * density)
        }
        val profileContext = activityProvider() ?: sourceSurface.context
        val page = NativeProfilePage(profileContext, profile, sourceSurface.colors, origin,
          back = { if (profileOnly && pages?.depth == 2) close(forceExit = true) else pages?.pop() },
          message = { target ->
            if (sourceSurface !== surface && target.optString("conversationId") == sourceSurface.sessionConfiguration()?.optString("conversationId")) pages?.pop()
            else if (!profileOnly && !membersOnly && target.optString("conversationId") == sourceSurface.sessionConfiguration()?.optString("conversationId")) pages?.popToRoot()
            else sourceSurface.eventSink("onNativeOpenChat", mapOf("conversationId" to target.optString("conversationId"), "title" to target.optString("name")))
          },
          openPeer = { row -> showProfile(row.optString("id"), sourceSurface = sourceSurface) },
          openMedia = { media -> sourceSurface.openStoredMedia(media.optString("id"), media.optString("uri"), media.optString("mime"), media.optString("text")) },
          locate = { id ->
            if ((profileOnly || membersOnly) && sourceSurface === surface) sourceSurface.eventSink("onNativeOpenChat", mapOf("conversationId" to profile.optString("conversationId"), "title" to profile.optString("name"), "targetMessageId" to id))
            else sourceSurface.locateNativeMessage(id) { if (!disposed) { if (sourceSurface === surface) pages?.popToRoot() else pages?.pop() } }
          },
          blockedChanged = { blocked ->
            if (profile.optString("conversationId") == sourceSurface.sessionConfiguration()?.optString("conversationId")) sourceSurface.setProfileBlocked(blocked)
          },
          emitCommand = { action, payload ->
            val requestId = payload["requestId"] as? String
            if (action == "members") {
              showMembers(profile.optString("id"), profile.optString("selfId"), sourceSurface)
              requestId?.let { NativeProfileRequests.resolve(it, "", null) }
            } else if (action == "block" || action == "unblock") {
              NativeChatMutations.setBlocked(sourceSurface.context, profile.optString("selfId"),
                if (profile.optBoolean("group")) "group" else "peer", profile.optString("id"), action == "block") { error ->
                requestId?.let { id -> sourceSurface.post { NativeProfileRequests.resolve(id, if (error == null) "" else null, error?.message ?: if (error != null) "Could not update block state" else null) } }
              }
            } else if (action.startsWith("groupProfile:")) {
              showProfile(groupOverride = action.removePrefix("groupProfile:"), sourceSurface = sourceSurface)
              requestId?.let { NativeProfileRequests.resolve(it, "", null) }
            } else if (action == "acceptFriend" || action == "rejectFriend") {
              if (requestId != null) NativeProfileRequests.withActiveOwner(sourceSurface.context, requestId, profile.optString("selfId")) { owner ->
                dispatchNativeProfileFriendDecision(sourceSurface.context, profile.optString("id"),
                  if (action == "acceptFriend") "accept" else "reject") { changed, error ->
                  sourceSurface.post { NativeProfileRequests.resolve(requestId, if (changed) "" else null,
                    error?.message ?: if (!changed) "Friend request is no longer available" else null) }
                }
              }
            } else if (action == "addFriend") {
              if (requestId != null) NativeProfileRequests.withActiveOwner(sourceSurface.context, requestId, profile.optString("selfId")) { owner ->
                dispatchNativeProfileFriendRequest(sourceSurface.context, owner, profile.optString("id"),
                  profile.optString("publicKey"), profile.optString("encPublicKey"),
                  profile.optString("shareNickname", profile.optString("name"))) { changed, error ->
                  sourceSurface.post { NativeProfileRequests.resolve(requestId, if (changed) "" else null,
                    error?.message ?: if (!changed) "Could not send friend request" else null) }
                }
              }
            } else if (action == "joinGroup") {
              if (requestId != null) NativeProfileRequests.withActiveOwner(sourceSurface.context, requestId, profile.optString("selfId")) { owner ->
                NativeChatMutations.requestGroupJoinFromDiscovery(sourceSurface.context, profile.optString("id")) { changed, error ->
                  sourceSurface.post { NativeProfileRequests.resolve(requestId, if (changed) "" else null,
                    error?.message ?: if (!changed) "Group join request could not be queued" else null) }
                }
              }
            } else if (action == "rename") {
              if (requestId != null) NativeProfileRequests.withActiveOwner(sourceSurface.context, requestId, profile.optString("selfId")) { owner ->
                dispatchOwnGroupMemberNickname(sourceSurface.context, profile.optString("id"),
                  payload["nickname"] as? String ?: "") { error ->
                  sourceSurface.post { NativeProfileRequests.resolve(requestId, if (error == null) "" else null, error?.message) }
                }
              }
            } else if (action == "deleteContact") {
              if (requestId != null) NativeProfileRequests.withActiveOwner(sourceSurface.context, requestId, profile.optString("selfId")) { owner ->
                NativeChatMutations.deleteContactAndQueueFriendDelete(
                  sourceSurface.context,
                  profile.optString("id"),
                  owner,
                ) { owner, error ->
                  sourceSurface.post {
                    if (owner != null && error == null) {
                      NativeProfileRequests.resolve(requestId, "", null)
                      sourceSurface.eventSink("onNativeProfileAction", payload + ("action" to action) + ("nativeCommitted" to true))
                    } else NativeProfileRequests.resolve(requestId, null, error?.message ?: "Contact is no longer available")
                  }
                }
              }
            } else if (action == "leave") {
              if (requestId != null) NativeProfileRequests.withActiveOwner(sourceSurface.context, requestId, profile.optString("selfId")) { owner ->
                val request = JSONObject()
                  .put("ownerIdentityId", owner)
                  .put("groupId", profile.optString("id"))
                  .put("now", System.currentTimeMillis())
                  .toString()
                NativeChatMutations.leaveGroupLocally(sourceSurface.context, request, compactResult = true) { _, error ->
                  sourceSurface.post {
                    if (error == null) {
                      NativeProfileRequests.resolve(requestId, "", null)
                      sourceSurface.eventSink("onNativeProfileAction", payload + ("action" to action) + ("nativeCommitted" to true))
                    } else NativeProfileRequests.resolve(requestId, null, error.message ?: "Could not leave group")
                  }
                }
              }
            } else if (requestId != null) {
              NativeProfileRequests.resolve(requestId, null, "Unsupported profile action")
            }
          },
          buildShareText = { targetProfile -> NativeProfileSharePayload.build(profileContext, targetProfile) },
          onShare = { content -> sourceSurface.eventSink("onNativeShare", mapOf(
            "title" to profile.optString("name"),
            "content" to content,
          )) },
          onPresented = {
            trace?.end()
            if (profileOnly && !opened && pages?.depth == 2) { opened = true; onOpened() }
          })
        trace?.end(); trace?.begin("entry")
        pushPage(page, fromKey)
      }
    }
  }

  private fun showMembers(groupId: String, selfId: String, sourceSurface: NativeChatThreadView = surface) {
    if (disposed || closing) return
    val page = NativeGroupMembersPage(activityProvider() ?: surface.context, groupId, selfId, surface.colors,
      back = { if (membersOnly && pages?.depth == 2) close(forceExit = true) else pages?.pop() },
      openPeer = { id, _ -> showProfile(id, sourceSurface = sourceSurface) },
      approvedAll = {
        if (sourceSurface !== surface && sourceSurface.sessionConfiguration()?.optString("conversationId") == "group:$groupId") pages?.pop()
        else if (!profileOnly && !membersOnly && sourceSurface.sessionConfiguration()?.optString("conversationId") == "group:$groupId") pages?.popToRoot()
        else sourceSurface.eventSink("onNativeOpenChat", mapOf("conversationId" to "group:$groupId", "title" to "Group"))
      })
    val hosted = object : NativeChatPageLayout.Page by page {
      override fun onShown() {
        page.onShown()
        if (membersOnly && !opened && pages?.depth == 2) { opened = true; onOpened() }
      }
    }
    pushPage(hosted, pages?.topKey)
  }

  /** Navigation to a retained RN detail temporarily covers this native window. */
  fun cover() {
    if (!disposed && !closing) {
      freezeDialogs(false)
      val activity = hostedActivity
      val content = pages
      if (activity != null && content != null) NativeActivityPageHost.cover(activity, content)
    }
  }

  fun coverForNavigation() { surface.releaseInputForNavigation(); surface.dismissMediaForNavigation(); cover() }

  fun close(forceExit: Boolean = false, edgeGesture: Boolean = false) {
    if (disposed || closing) return
    children.entries.lastOrNull { !it.value.presented }?.let {
      pages?.slide?.reset()
      removeSurface(it.key)
      return
    }
    if (pages?.depth?.let { NativeEdgeBackPolicy.hasPreviousPage(it, profileOnly, membersOnly) } == true) {
      pages?.let { stack ->
        val top = stack.topView
        val exitDistance = if (edgeGesture) maxOf(top?.translationX ?: 0f, ChatMotion.travel(stack))
          else ChatMotion.travel(stack)
        stack.pop(exitDistance)
      }
      return
    }
    if (!forceExit && !profileOnly && !membersOnly && surface.consumeNativeBack()) {
      pages?.slide?.cancel()
      return
    }
    pages?.slide?.commit()
    closing = true
    pages?.retiring = true
    freezeDialogs(true)
    hostedActivity?.let { activity -> pages?.let { NativeActivityPageHost.revealUnderlay(activity, it) } }
    trace?.end(); trace?.begin("exit")
    generation++
    (pages ?: surface).findFocus()?.clearFocus()
    val exitView = if (profileOnly || membersOnly) pages?.topView ?: surface else surface
    rootMotion?.cancel()
    rootMotion = null
    pages?.stopMotionForWindowClose()
    exitView.animate().withEndAction(null).cancel()
    val exitDistance = if (edgeGesture) maxOf(exitView.translationX, ChatMotion.travel(exitView)) else ChatMotion.travel(exitView)
    if (!ChatMotion.animationsEnabled()) {
      exitView.translationX = exitDistance
      finishClose()
      return
    }
    rootMotion = TelegramPageMotion(exitView, exitDistance, 0f,
      ChatMotion.exitDuration(exitView, exitView.translationX, exitDistance),
      if (edgeGesture) ChatMotion.easing else ChatMotion.pageEasing) {
      rootMotion = null
      finishClose()
    }.also { it.start() }
  }

  private fun finishClose() {
    if (disposed) return
    dispose()
    // Inform JS after the native window has actually been removed. This
    // notification is bookkeeping; JS cannot hold the window or intercept back.
    android.util.Log.i("LLCHAT_NAV", "window-closed nativeOwner=true jsAcknowledgementRequired=false")
    onClosed()
  }

  fun dispose() {
    if (disposed) return
    disposed = true
    freezeDialogs(false)
    surface.setVisualTransitionInProgress(false)
    trace?.dispose(); trace = null
    generation++
    rootMotion?.cancel()
    rootMotion = null
    surface.animate().withEndAction(null).cancel()
    children.keys.toList().forEach { id ->
      val child = children[id] ?: return@forEach
      if (!child.presented) removeSurface(id)
    }
    pages?.let { content ->
      hostedActivity?.let { NativeActivityPageHost.detach(it, content) }
      content.clearPages()
    }
    pages = null
    (surface.parent as? android.view.ViewGroup)?.removeView(surface)
    hostedActivity = null
    surface.hostWindow = null
    surface.hostActivity = null
  }

  private fun activity(context: Context): Activity? {
    var current = context
    while (current is ContextWrapper) {
      if (current is Activity) return current
      current = current.baseContext
    }
    return null
  }
}
