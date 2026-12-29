package expo.modules.chatthread

/** Blend only a replacement for pixels actually drawn for the same identity. */
internal class PaintedFrameBlend<T : Any> {
  private var key: Any? = null
  private var painted: T? = null
  private var started = 0L
  var underlay: T? = null
    private set

  fun alpha(identity: Any?, next: T, now: Long, enabled: Boolean): Int {
    if (identity == null || identity != key || !enabled) clear()
    if (painted !== next) {
      key = identity
      underlay = painted
      painted = next
      started = now
    }
    if (underlay == null) return 255
    val elapsed = (now - started).coerceIn(0L, 150L)
    if (elapsed == 150L) underlay = null
    return (elapsed * 255 / 150).toInt()
  }

  fun clear() {
    key = null
    painted = null
    underlay = null
  }
}
