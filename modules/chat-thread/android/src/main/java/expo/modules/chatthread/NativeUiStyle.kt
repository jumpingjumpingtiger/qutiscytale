package expo.modules.chatthread

import kotlin.math.pow

/** Shared sizing and contrast roles for native screens. Colors are opaque ARGB. */
internal object NativeUiStyle {
  const val SPACE_XS = 4
  const val SPACE_S = 8
  const val SPACE_M = 12
  const val SPACE_L = 16
  const val SPACE_XL = 24
  const val TOUCH = 48
  const val RADIUS = 12
  const val TITLE = 20f
  const val BODY = 16f
  const val SUPPORT = 13f
  const val META = 12f

  private fun luminance(color: Int): Double {
    fun channel(shift: Int): Double {
      val c = ((color shr shift) and 255) / 255.0
      return if (c <= .04045) c / 12.92 else ((c + .055) / 1.055).pow(2.4)
    }
    return .2126 * channel(16) + .7152 * channel(8) + .0722 * channel(0)
  }
  fun contrast(a: Int, b: Int): Double {
    val x = luminance(a); val y = luminance(b)
    return (maxOf(x, y) + .05) / (minOf(x, y) + .05)
  }
  fun onFill(fill: Int): Int =
    if (contrast(WHITE, fill) >= contrast(BLACK, fill)) WHITE else BLACK

  /** Raised surfaces share the page hue while remaining visible in light and dark themes. */
  fun raisedSurface(surface: Int, strength: Float): Int {
    val amount = strength.coerceIn(0f, 1f)
    return if (onFill(surface) == WHITE)
      androidx.core.graphics.ColorUtils.blendARGB(surface, 0xff7895ad.toInt(), amount * .85f)
    else androidx.core.graphics.ColorUtils.blendARGB(surface, WHITE, amount)
  }

  /** A distinct, borderless control surface for profile actions in either theme. */
  fun controlFill(surface: Int, ink: Int): Int {
    fun blend(fraction: Float): Int =
      androidx.core.graphics.ColorUtils.blendARGB(surface or BLACK, ink or BLACK, fraction)
    for (step in 3..10) {
      val candidate = blend(step / 20f)
      if (contrast(candidate, surface) >= 1.3) return candidate
    }
    return blend(.5f)
  }

  /** Preserve the brand hue where possible while making small text readable. */
  fun textOn(ink: Int, surface: Int, minimum: Double = 4.5): Int {
    if (contrast(ink, surface) >= minimum) return ink
    val end = onFill(surface)
    fun mix(a: Int, b: Int, fraction: Float): Int {
      fun channel(shift: Int) = (((a shr shift) and 255) * (1 - fraction) +
        ((b shr shift) and 255) * fraction).toInt().coerceIn(0, 255)
      return BLACK or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }
    for (step in 1..20) {
      val candidate = mix(ink, end, step / 20f)
      if (contrast(candidate, surface) >= minimum) return candidate
    }
    return end
  }
  private const val WHITE = -1
  private const val BLACK = -16777216
}
