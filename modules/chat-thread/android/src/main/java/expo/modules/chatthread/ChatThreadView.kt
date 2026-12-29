package expo.modules.chatthread

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.content.Context
import android.view.ViewGroup
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.views.ExpoView
import expo.modules.kotlin.viewevent.EventDispatcher

/** Expo compatibility adapter; rendering and lifecycle belong to the native surface. */
class ChatThreadView(context: Context, appContext: AppContext) : ExpoView(context, appContext) {
  override val shouldUseAndroidLayout = true
  private var nativeWindow: NativeChatWindow? = null
  private var observingLifecycle = false
  private val hostLifecycle = object : Application.ActivityLifecycleCallbacks {
    override fun onActivityResumed(activity: Activity) {
      if (activity === appContext.currentActivity && standalone) nativeWindow?.show()
    }
    override fun onActivityPaused(activity: Activity) {
      if (activity === surface.hostActivity) nativeWindow?.cover()
    }
    override fun onActivityDestroyed(activity: Activity) {
      if (activity === surface.hostActivity) { nativeWindow?.dispose(); nativeWindow = null }
    }
    override fun onActivityCreated(activity: Activity, state: Bundle?) {}
    override fun onActivityStarted(activity: Activity) {}
    override fun onActivityStopped(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
  }
  private var standalone = false
  private val onNativeWindowOpened by EventDispatcher()
  private val onNativeWindowClosed by EventDispatcher()
  val surface = NativeChatThreadView(context)
  val colors get() = surface.colors
  private val onSend by EventDispatcher()
  private val onNativeProfileAction by EventDispatcher()
  private val onNativeOpenChat by EventDispatcher()
  private val onHeaderBack by EventDispatcher()
  private val onHeaderProfile by EventDispatcher()
  private val onHeaderMenu by EventDispatcher()
  private val onAttach by EventDispatcher()
  private val onLongPress by EventDispatcher()
  private val onImagePress by EventDispatcher()
  private val onQuotePress by EventDispatcher()
  private val onAvatarPress by EventDispatcher()
  private val onClearReply by EventDispatcher()
  private val onStartReached by EventDispatcher()
  private val onInitialLayoutReady by EventDispatcher()
  private val onUnreadJump by EventDispatcher()
  private val onAtBottomChange by EventDispatcher()
  private val onNativeSessionError by EventDispatcher()
  private val onNativeSendCommitted by EventDispatcher()
  private val onNativeSendError by EventDispatcher()

  init {
    addView(surface, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    surface.eventSink = dispatchEvent@{ name, values ->
      val payload = values.mapNotNull { (key, value) -> value?.let { key to it } }.toMap()
      if (standalone && name == "onHeaderBack") {
        nativeWindow?.close(forceExit = true)
        return@dispatchEvent
      }
      if (standalone && name == "onHeaderProfile") {
        nativeWindow?.showProfile(source = values)
        return@dispatchEvent
      }
      if (standalone && name == "onAvatarPress") {
        nativeWindow?.showProfile(values["identityId"] as? String, values)
        return@dispatchEvent
      }
      if (standalone && name == "onInitialLayoutReady") nativeWindow?.markReady()
      when (name) {
        "onNativeProfileAction" -> onNativeProfileAction(payload)
        "onNativeOpenChat" -> onNativeOpenChat(payload)
        "onSend" -> onSend(payload)
        "onNativeSendCommitted" -> onNativeSendCommitted(payload)
        "onNativeSendError" -> onNativeSendError(payload)
        "onHeaderBack" -> onHeaderBack(payload)
        "onHeaderProfile" -> onHeaderProfile(payload)
        "onHeaderMenu" -> onHeaderMenu(payload)
        "onAttach" -> onAttach(payload)
        "onLongPress" -> onLongPress(payload)
        "onImagePress" -> onImagePress(payload)
        "onQuotePress" -> onQuotePress(payload)
        "onAvatarPress" -> onAvatarPress(payload)
        "onClearReply" -> onClearReply(payload)
        "onStartReached" -> onStartReached(payload)
        "onInitialLayoutReady" -> onInitialLayoutReady(payload)
        "onUnreadJump" -> onUnreadJump(payload)
        "onAtBottomChange" -> onAtBottomChange(payload)
        "onNativeSessionError" -> onNativeSessionError(payload)
      }
    }
    appContext.permissions?.let { manager ->
      surface.permissionRequester = { permissions, complete ->
        manager.askForPermissions({ complete() }, *permissions)
      }
    }
  }

  fun setNativeWindow(enabled: Boolean) {
    if (standalone == enabled && (!enabled || nativeWindow != null)) return
    standalone = enabled
    if (enabled) {
      nativeWindow = NativeChatWindow({ appContext.currentActivity }, surface,
        onOpened = { onNativeWindowOpened(emptyMap<String, Any>()) },
        onClosed = { onNativeWindowClosed(emptyMap<String, Any>()) })
      if (isAttachedToWindow) nativeWindow?.show()
    } else {
      nativeWindow?.dispose()
      nativeWindow = null
      if (surface.parent == null) addView(surface, ViewGroup.LayoutParams(-1, -1))
    }
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    if (!observingLifecycle) {
      (context.applicationContext as? Application)?.registerActivityLifecycleCallbacks(hostLifecycle)
      observingLifecycle = true
    }
    if (standalone) setNativeWindow(true)
    if (standalone) nativeWindow?.show()
  }

  override fun onDetachedFromWindow() {
    if (observingLifecycle) (context.applicationContext as? Application)?.unregisterActivityLifecycleCallbacks(hostLifecycle)
    observingLifecycle = false
    nativeWindow?.dispose()
    nativeWindow = null
    super.onDetachedFromWindow()
  }

  fun resolveAvatarSource(messageId: String): Map<String, Float>?  = surface.resolveAvatarSource(messageId)
  fun setKeyboardHeightDp(heightDp: Double) {
    if (!standalone) surface.setKeyboardHeightDp(heightDp)
  }
  fun setGroupMode(enabled: Boolean) = surface.setGroupMode(enabled)
  fun setMessages(messages: List<ChatThreadMessage>) = surface.setMessages(messages)
  fun setNativeSessionConfig(value: String?) = surface.setNativeSessionConfig(value)
  fun setReplyToJson(value: String?) = surface.setReplyToJson(value)
  fun setTransitionReady(ready: Boolean) = surface.setTransitionReady(ready)
  fun setUnreadCount(value: Int) = surface.setUnreadCount(value)
  fun setScrollAlign(value: String?) = surface.setScrollAlign(value)
  fun setScrollToMessageId(value: String?) = surface.setScrollToMessageId(value)
  fun setAlignTop(value: Boolean) = surface.setAlignTop(value)
  fun setPinToEndNonce(nonce: Int) = surface.setPinToEndNonce(nonce)
  fun setPinToEndMessageId(id: String?) = surface.setPinToEndMessageId(id)
  fun setPlaceholder(value: String) = surface.setPlaceholder(value)
  fun setStatusText(value: String?) = surface.setStatusText(value)
  fun setSendLabel(value: String) = surface.setSendLabel(value)
  fun setRestoreDraftText(value: String) = surface.setRestoreDraftText(value)
  fun setRestoreDraftNonce(nonce: Int) = surface.setRestoreDraftNonce(nonce)
  fun setReplyPreview(value: String?, force: Boolean = false) = surface.setReplyPreview(value, force)
  fun setFocusNonce(nonce: Int) = surface.setFocusNonce(nonce)
  fun setThreadBackground(hex: String?) = surface.setThreadBackground(hex)
  fun setHeader(title: String?, subtitle: String?, avatarId: Int?, warning: Boolean?) = surface.setHeader(title, subtitle, avatarId, warning)
  fun setHeaderBackground(hex: String?) = surface.setHeaderBackground(hex)
  fun applyHeaderColors() = surface.applyHeaderColors()
  fun setSendDisabled(disabled: Boolean) = surface.setSendDisabled(disabled)
  fun setAttachEnabled(enabled: Boolean) = surface.setAttachEnabled(enabled)
  fun refreshBubbleColors() = surface.refreshBubbleColors()
  fun applyComposerColors() = surface.applyComposerColors()
  fun scrollToEnd(animated: Boolean) = surface.scrollToEnd(animated)
  fun prepareMediaSend(onReady: () -> Unit) = surface.prepareMediaSend(onReady)
  fun requestComposerFocus(showIme: Boolean) = surface.requestComposerFocus(showIme)
}
