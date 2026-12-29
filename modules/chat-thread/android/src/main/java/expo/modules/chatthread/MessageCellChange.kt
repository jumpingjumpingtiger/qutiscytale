package expo.modules.chatthread

import android.graphics.RectF
import android.text.StaticLayout

/** Previous painted geometry, retained only while a stable message is changing. */
internal class MessageCellChange {
  val body = RectF()
  val media = RectF()
  var top = 0f
  var bottom = 0f
  var fraction = 1f
  var text: StaticLayout? = null
  var meta = ""
  var queued = false
  var inside = false
  var sender = false

  fun capture(message: ChatThreadMessage, bounds: RectF, image: RectF?, layout: StaticLayout?,
              footer: String, inline: Boolean, hasSender: Boolean) {
    body.set(bounds)
    if (image != null) media.set(image)
    top = if (message.continuesPreviousSenderRun) 1f else 0f
    bottom = if (message.continuesNextSenderRun) 1f else 0f
    text = layout
    meta = footer
    queued = message.status?.contains("queued", true) == true
    inside = inline
    sender = hasSender
    fraction = 0f
  }

  fun advance(value: Float) {
    fraction = value
    if (value >= 1f) { text = null; meta = "" }
  }

  fun interpolate(from: RectF, to: RectF, out: RectF) {
    out.set(mix(from.left, to.left), mix(from.top, to.top), mix(from.right, to.right), mix(from.bottom, to.bottom))
  }

  fun mix(start: Float, end: Float) = start + (end - start) * fraction
  fun join(start: Float, end: Boolean) = mix(start, if (end) 1f else 0f)
}
