package expo.modules.chatthread

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ImageView
import android.widget.TextView

internal fun profileHeroAvatar(context: Context, surface: Int, icon: String, avatarId: Int? = null): View {
  val size = (96 * context.resources.displayMetrics.density).toInt()
  return ImageView(context).apply {
    setBackgroundColor(surface)
    if (avatarId != null) {
      scaleType = ImageView.ScaleType.CENTER_CROP
      setImageBitmap(AvatarBitmapCache.get(resources, avatarId))
    } else {
      scaleType = ImageView.ScaleType.CENTER
      setImageDrawable(ProfileActionIconDrawable(icon, NativeUiStyle.onFill(surface), size))
    }
    contentDescription = "Profile avatar"
  }
}

/** A pull-down avatar layer above the same scrolling profile content. */
internal class ProfileHeroLayout(
  context: Context,
  private val scrollable: View,
  private var surface: Int,
  private var ink: Int,
  private val avatar: () -> View,
  private val actionContainer: View,
  private val actionAnchor: View,
  private val scrollProbe: View = scrollable,
  name: String = "",
  subtitle: String = "",
  private var baseSurface: Int = surface,
) : FrameLayout(context) {

  private val hero = FrameLayout(context).apply { visibility = View.INVISIBLE; clipChildren = true; isClickable = true }
  private val heroAvatar = configureAvatar(avatar())
  private fun configureAvatar(image: View) = image.apply {
    clipToOutline = true
    outlineProvider = object : android.view.ViewOutlineProvider() {
      override fun getOutline(view: View, outline: android.graphics.Outline) {
        outline.setRoundRect(0, 0, view.width, view.height, view.width * .5f * (1f - progress))
      }
    }
  }
  private val identity = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
  private val heroName = TextView(context).apply {
    text = name; textSize = 22f; setTextColor(Color.WHITE)
    setTypeface(typeface, android.graphics.Typeface.BOLD)
    maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
  }
  private val heroSubtitle = TextView(context).apply {
    text = subtitle; textSize = 14f; setTextColor(0xCCFFFFFF.toInt())
    visibility = if (subtitle.isBlank()) View.GONE else View.VISIBLE
  }
  private val slop = ViewConfiguration.get(context).scaledTouchSlop
  private var progress = 0f
  private var downY = 0f
  private var startProgress = 0f
  private var eligible = false
  private var dragging = false
  private var animation: ValueAnimator? = null
  private val positionListener = android.view.ViewTreeObserver.OnPreDrawListener {
    positionActions()
    true
  }
  private val originalSurfaces = java.util.WeakHashMap<View, Pair<android.graphics.drawable.Drawable?, android.content.res.ColorStateList?>>()
  private val glassLevels = java.util.WeakHashMap<View, Int>()
  private val heroHeight: Int get() = minOf((height * .5f).toInt(), dp(420)).coerceAtLeast(dp(120))

  init {
    addView(scrollable, LayoutParams(-1, -1))
    hero.addView(heroAvatar, LayoutParams(-1, -1))
    hero.addView(View(context).apply {
      background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT, 0x99000000.toInt()))
      importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }, LayoutParams(-1, -1))
    identity.addView(heroName)
    identity.addView(heroSubtitle)
    hero.addView(identity, LayoutParams(-1, -2, Gravity.BOTTOM).apply {
      setMargins(dp(16), 0, dp(16), dp(76))
    })
    addView(hero, LayoutParams(-1, dp(200), Gravity.TOP))
    addView(actionContainer, LayoutParams(-1, dp(58), Gravity.TOP).apply {
      marginStart = dp(16); marginEnd = dp(16)
    })

  }

  override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
    super.onSizeChanged(w, h, oldw, oldh)
    hero.layoutParams = (hero.layoutParams as LayoutParams).apply { height = heroHeight }
    setProgress(progress)
  }

  fun setTheme(surface: Int, ink: Int, baseSurface: Int = this.baseSurface) {
    if (this.surface == surface && this.ink == ink && this.baseSurface == baseSurface) return
    this.surface = surface; this.ink = ink; this.baseSurface = baseSurface
    hero.removeViewAt(0)
    val replacement = configureAvatar(avatar())
    hero.addView(replacement, 0, LayoutParams(-1, -1))
    setProgress(progress)
  }

  fun setIdentity(name: String, subtitle: String = "") {
    heroName.text = name
    heroSubtitle.text = subtitle
    heroSubtitle.visibility = if (subtitle.isBlank()) View.GONE else View.VISIBLE
  }

  private fun positionActions() {
    if (width == 0 || height == 0) return
    val anchorLocation = IntArray(2)
    val ownLocation = IntArray(2)
    getLocationOnScreen(ownLocation)
    if (actionAnchor.isAttachedToWindow) {
      actionAnchor.getLocationOnScreen(anchorLocation)
      val normalY = anchorLocation[1] - ownLocation[1]
      // The anchor already moves with the list. Its bottom is the exact
      // boundary between the header and the next profile section.
      val compactBottom = normalY - scrollable.translationY + actionAnchor.height
      val offset = ((heroHeight - compactBottom).coerceAtLeast(0f)) * progress
      if (scrollable.translationY != offset) scrollable.translationY = offset
      val actionY = compactBottom - actionAnchor.height + offset
      actionContainer.translationY = actionY
      actionContainer.visibility = if (progress > 0f || (normalY + dp(58) > 0 && normalY < height))
        View.VISIBLE else View.INVISIBLE
    } else {
      actionContainer.visibility = if (progress > 0f) View.VISIBLE else View.INVISIBLE
      actionContainer.translationY = (heroHeight - dp(58)).toFloat()
    }
    updateGlass(actionContainer, progress)
    // The header reserves space for the moving controls. Fade the compact
    // identity in place as the expanded identity takes over.
    val header = actionAnchor.parent as? android.view.ViewGroup
    if (header != null) {
      for (i in 0 until minOf(2, header.childCount)) {
        val child = header.getChildAt(i)
        if (child !== actionAnchor) child.alpha = 1f - progress
      }
    }
  }

  private fun updateGlass(view: View, amount: Float) {
    if (view is android.view.ViewGroup) {
      for (i in 0 until view.childCount) updateGlass(view.getChildAt(i), amount)
    } else if (view is TextView && view.isClickable) {
      val original = originalSurfaces.getOrPut(view) { view.background to view.textColors }
      val level = (amount * 255).toInt()
      if (glassLevels[view] == level) return
      glassLevels[view] = level
      if (level == 0) {
        view.background = original.first
        original.second?.let { view.setTextColor(it) }
      } else {
        view.background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
          intArrayOf(((amount * 85).toInt() shl 24) or 0x00FFFFFF,
            ((amount * 45).toInt() shl 24) or 0x00FFFFFF)).apply {
          cornerRadius = dp(26).toFloat()
        }
        view.setTextColor(Color.WHITE)
      }
    }
  }

  override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
    when (event.actionMasked) {
      MotionEvent.ACTION_DOWN -> {
        downY = event.y; startProgress = progress; dragging = false
        eligible = progress > 0f || !scrollProbe.canScrollVertically(-1)
      }
      MotionEvent.ACTION_MOVE -> {
        val dy = event.y - downY
        if (eligible && ((progress < 1f && dy > slop) || (progress > 0f && dy < -slop))) {
          animation?.cancel()
          startProgress = progress
          dragging = true
          return true
        }
      }
    }
    return false
  }

  override fun onTouchEvent(event: MotionEvent): Boolean {
    if (!dragging) return super.onTouchEvent(event)
    when (event.actionMasked) {
      MotionEvent.ACTION_MOVE -> setProgress((startProgress + (event.y - downY) / heroHeight).coerceIn(0f, 1f))
      MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
        dragging = false
        animateTo(if (event.actionMasked != MotionEvent.ACTION_CANCEL && progress >= .55f) 1f else 0f)
      }
    }
    return true
  }

  private fun setProgress(value: Float) {
    progress = value
    hero.visibility = if (value <= 0f) View.INVISIBLE else View.VISIBLE
    val visibleHeight = (value * heroHeight).toInt()
    // Move the actual profile content with the expanding header. Otherwise
    // the header paints over the action panel while its proxies move alone.
    // positionActions aligns the list offset with the action anchor.
    hero.clipBounds = android.graphics.Rect(0, 0, width, visibleHeight)
    positionActions()
    identity.translationY = (visibleHeight - heroHeight).toFloat()
    identity.alpha = ((value - .35f) / .5f).coerceIn(0f, 1f)
    // Transform the avatar from its compact circle into the same full-width image.
    val image = hero.getChildAt(0)
    if (width > 0) {
      val size = width
      val params = image.layoutParams as LayoutParams
      if (params.width != size || params.height != size) {
        params.width = size; params.height = size; image.layoutParams = params
      }
      val compactScale = dp(112).toFloat() / size
      val scale = compactScale + (1f - compactScale) * value
      image.pivotX = 0f; image.pivotY = 0f
      image.scaleX = scale; image.scaleY = scale
      image.translationX = (width - dp(112)) * .5f * (1f - value)
      image.translationY = dp(12) * (1f - value) + (heroHeight - size) * .5f * value
      image.invalidateOutline()
    }
  }

  private fun animateTo(target: Float) {
    animation?.cancel()
    animation = ValueAnimator.ofFloat(progress, target).apply {
      duration = 200L
      interpolator = DecelerateInterpolator()
      addUpdateListener { setProgress(it.animatedValue as Float) }
      start()
    }
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    viewTreeObserver.addOnPreDrawListener(positionListener)
  }

  override fun onDetachedFromWindow() {
    animation?.cancel()
    if (viewTreeObserver.isAlive) viewTreeObserver.removeOnPreDrawListener(positionListener)
    super.onDetachedFromWindow()
  }

  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
