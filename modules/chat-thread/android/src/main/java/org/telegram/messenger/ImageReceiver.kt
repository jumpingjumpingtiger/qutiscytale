/*
 * Adapted from Telegram Android ImageReceiver.setImageBitmapByKey and its
 * thumb crossfade. GPL v2. See third_party/telegram-ui/NOTICE.md.
 */
package org.telegram.messenger

import expo.modules.chatthread.PaintedFrameBlend

/**
 * Local-media counterpart of ImageReceiver's keyed image/thumb slots.
 * All methods run on the UI thread. Decoding remains in MediaBitmapLoader.
 * A final frame always wins over a thumbnail, including during navigation.
 */
internal class ImageReceiver<T : Any> {
  private val blend = PaintedFrameBlend<T>()
  private var pendingFromMemory = false
  private var instantFrame: T? = null
  val underlay get() = blend.underlay
  val finalReady get() = bestIsFinal

  // A synchronous memory hit should never animate from an unpainted thumbnail.
  fun drawAlpha(now: Long, animated: Boolean): Int {
    val current = frame ?: return 0
    val instant = current === instantFrame
    instantFrame = null
    return blend.alpha(guid, current, now, animated && !instant)
  }

  fun detach() {
    blend.clear()
    instantFrame = null
  }

  private val guard = LocalImageRequestGuard()
  var frame: T? = null
    private set
  private var pending: T? = null
  private var bestIsFinal = false
  private var transitioning = false

  val guid: Long get() = guard.guid
  val hasFrame: Boolean get() = frame != null || pending != null
  val availableFrame: T? get() = pending ?: frame

  fun bind(messageId: String, key: String) {
    val previous = guard.guid
    guard.bind(messageId, key)
    if (previous != guard.guid) {
      detach()
      pendingFromMemory = false
      frame = null
      pending = null
      bestIsFinal = false
    }
  }

  fun accepts(key: String?, requestGuid: Long) = guard.accepts(key, requestGuid)

  /** Install a synchronous cache hit or retain the currently painted frame. */
  fun seed(value: T?, isFinal: Boolean = false) {
    if (value == null) {
      detach()
      frame = null
      pending = null
      pendingFromMemory = false
      bestIsFinal = false
    } else if (isFinal || !hasFrame) {
      install(value, isFinal, true)
    }
  }

  fun setImageBitmapByKey(key: String?, requestGuid: Long, value: T, isFinal: Boolean,
                          memCache: Boolean = false): Boolean {
    if (!accepts(key, requestGuid)) return false
    return install(value, isFinal, memCache)
  }

  private fun install(value: T, isFinal: Boolean, memCache: Boolean): Boolean {
    if (!isFinal && (bestIsFinal || hasFrame)) return false
    if (isFinal) bestIsFinal = true
    if (transitioning && frame != null) {
      pending = value
      pendingFromMemory = memCache
      return false
    }
    if (frame === value) return false
    frame = value
    instantFrame = if (memCache) value else null
    return true
  }

  fun setTransitioning(value: Boolean): Boolean {
    transitioning = value
    if (value) return false
    val next = pending ?: return false
    pending = null
    instantFrame = if (pendingFromMemory) next else null
    pendingFromMemory = false
    if (frame === next) return false
    frame = next
    return true
  }

  fun clear() {
    detach()
    pendingFromMemory = false
    guard.clear()
    frame = null
    pending = null
    bestIsFinal = false
  }
}
