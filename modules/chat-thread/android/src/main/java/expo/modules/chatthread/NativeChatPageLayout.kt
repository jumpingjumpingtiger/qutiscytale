package expo.modules.chatthread

import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.inputmethod.InputMethodManager
import android.animation.ValueAnimator

import org.telegram.ui.ActionBar.ActionBarLayout

internal object ChatMotion {
  const val ENTER = 150L
  // Ordinary ActionBarLayout page movement uses 48 dp over 150 ms.
  const val CHAT_ENTER = ENTER
  const val EXIT = 150L
  val easing = android.view.animation.PathInterpolator(.16f, 0f, .12f, 1f)
  // ActionBarLayout uses DecelerateInterpolator(1.5f) for ordinary page
  // transitions. Interactive back tracking retains its separate settling curve.
  val pageEasing = android.view.animation.DecelerateInterpolator(1.5f)
  val enterEasing = pageEasing
  fun travel(view: View): Float {
    val density = view.resources.displayMetrics.density
    return if (view is NativeChatThreadView || view is NativeChatPageLayout)
      minOf(view.width.toFloat(), 48f * density)
    else minOf(view.width * .065f, 22f * density)
  }
  fun exitDuration(view: View, fromX: Float, toX: Float): Long {
    val fullTravel = travel(view).coerceAtLeast(1f)
    val fraction = (kotlin.math.abs(toX - fromX) / fullTravel).coerceIn(0f, 1f)
    return (EXIT * fraction).toLong().coerceIn(48L, EXIT)
  }
  fun animationsEnabled(): Boolean = android.os.Build.VERSION.SDK_INT < 26 || ValueAnimator.areAnimatorsEnabled()
}

/**
 * Native page ownership for Chats / Chat / details. The source page remains
 * attached until pop finishes. No JS completion is needed to release a page.
 * All operations and lifecycle notifications run on Android's UI thread.
 */
open class NativeChatPageLayout(context: Context) : ActionBarLayout(context) {
  internal override val transitionRunning get() = moving || closing
  internal override val backTarget: Any get() = topView ?: this
  internal val canDrag get() = !moving && !closing && slide?.busy != true
  internal fun canPreviewBack() = canDrag && pages.lastOrNull()?.canPreviewBack() == true
  internal fun revealUnderlay(show: Boolean) {
    pages.getOrNull(pages.size - 2)?.view?.let {
      it.visibility = if (show) View.VISIBLE else View.INVISIBLE
      it.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }
  }
  interface Page {
    val key: String
    val view: View
    fun onShown() {}
    fun onEntering() {}
    fun onCovered() {}
    fun onRemoved() {}
    /** Return true when an in-page overlay/IME consumes back. */
    fun canPreviewBack(): Boolean = true
    fun consumeBack(): Boolean = false
  }

  private val pages = ArrayList<Page>()
  private val lifecycle = PageVisibility<Page>({ it.onShown() }, { it.onCovered() })
  private var pageMotion: TelegramPageMotion? = null
  private var motionGeneration = 0
  private var moving = false
  private var closing = false
  private var pendingDraw: ViewTreeObserver.OnPreDrawListener? = null
  val topKey: String? get() = pages.lastOrNull()?.key
  val depth: Int get() = pages.size
  val topView: View? get() = pages.lastOrNull()?.view

  init { clipChildren = true; clipToPadding = true }

  fun notifyCovered() = lifecycle.host(false)
  fun notifyShown() = lifecycle.host(true)

  fun setRoot(page: Page) {
    checkMainThread()
    require(page.view.parent == null) { "Native page already has a parent" }
    finishMotion()
    releaseInput(pages.lastOrNull()?.view)
    lifecycle.settle(null)
    val retired = pages.toList().asReversed()
    pages.clear()
    removeAllViews()
    retired.forEach { it.onRemoved() }
    pages.add(page)
    addPageView(page.view)
    lifecycle.settle(page)
  }

  fun push(page: Page, staged: Boolean = false): Boolean {
    checkMainThread()
    if (!canDrag || pages.any { it.key == page.key }) return false
    require(if (staged) page.view.parent === this else page.view.parent == null) { "Invalid native page parent" }
    moving = true
    val generation = ++motionGeneration
    val previous = pages.lastOrNull()
    previous?.view?.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    lifecycle.settle(null)
    releaseInput(previous?.view)
    if (generation != motionGeneration) return false
    pages.add(page)
    if (staged) bringChildToFront(page.view) else addPageView(page.view)
    // Prepare layout while invisible; animate only the complete page surface.
    page.view.alpha = 0f
    afterPageLayout(page.view, generation) {
      if (generation != motionGeneration || pages.lastOrNull() !== page) return@afterPageLayout
      val distance = ChatMotion.travel(this)
      page.view.translationX = distance
      page.view.alpha = if (ChatMotion.animationsEnabled()) 0f else 1f
      page.onEntering()
      if (generation != motionGeneration || pages.lastOrNull() !== page) return@afterPageLayout
      if (!ChatMotion.animationsEnabled()) {
        page.view.translationX = 0f
        page.view.alpha = 1f
        moving = false
        previous?.view?.visibility = View.INVISIBLE
        lifecycle.settle(page)
        return@afterPageLayout
      }
      val motion = TelegramPageMotion(page.view, 0f, 1f, ChatMotion.ENTER) {
        if (generation == motionGeneration) {
          pageMotion = null
          moving = false
          previous?.view?.visibility = View.INVISIBLE
          lifecycle.settle(page)
        }
      }
      pageMotion = motion
      motion.start()
    }
    return true
  }

  fun pop(exitDistance: Float = ChatMotion.travel(this)): Boolean {
    checkMainThread()
    val page = pages.lastOrNull() ?: return false
    if (closing) return true
    if (page.consumeBack()) {
      slide?.cancel()
      return true
    }
    if (pages.size <= 1) return false
    slide?.commit()
    returnTo(pages.lastIndex - 1, exitDistance, animated = true)
    return true
  }

  fun popToRoot(after: () -> Unit = {}) {
    checkMainThread()
    if (pages.size <= 1) { after(); return }
    returnTo(0, ChatMotion.travel(this), animated = true, after = after)
  }

  fun removeFrom(key: String): Boolean {
    checkMainThread()
    val index = pages.indexOfFirst { it.key == key }
    if (index <= 0) return false
    returnTo(index - 1, 0f, animated = false)
    return true
  }

  /** Mirrors ActionBarLayout.onSlideAnimationEnd. Retire outgoing pages before
   * resuming the destination, even when an entry was interrupted or motion is off. */
  private fun returnTo(index: Int, distance: Float, animated: Boolean, after: () -> Unit = {}) {
    finishMotion()
    moving = true
    closing = true
    val token = ++motionGeneration
    val top = pages.last()
    val destination = pages[index]
    lifecycle.settle(null)
    releaseInput(top.view)
    if (token != motionGeneration) return
    destination.view.visibility = View.VISIBLE
    destination.view.alpha = 1f
    destination.view.translationX = 0f
    for (i in index + 1 until pages.lastIndex) pages[i].view.visibility = View.INVISIBLE
    fun complete() {
      if (token != motionGeneration) return
      pageMotion = null
      // Detach the retired suffix before callbacks can synchronously close another session.
      val retired = pages.subList(index + 1, pages.size).toList().asReversed()
      pages.subList(index + 1, pages.size).clear()
      retired.forEach { removeView(it.view) }
      retired.forEach { it.onRemoved() }
      if (token != motionGeneration || pages.lastOrNull() !== destination) return
      moving = false
      closing = false
      destination.view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
      lifecycle.settle(destination)
      if (token == motionGeneration) after()
    }
    if (!animated || !ChatMotion.animationsEnabled() || top.view.alpha == 0f) {
      complete()
      return
    }
    val motion = TelegramPageMotion(top.view, distance, 0f,
      ChatMotion.exitDuration(top.view, top.view.translationX, distance), complete = ::complete)
    pageMotion = motion
    motion.start()
  }

  fun clearPages() {
    checkMainThread()
    lifecycle.settle(null)
    finishMotion()
    releaseInput(pages.lastOrNull()?.view)
    val retired = pages.toList().asReversed()
    pages.clear()
    removeAllViews()
    retired.forEach { it.onRemoved() }
  }

  internal fun stopMotionForWindowClose() = finishMotion()

  private fun finishMotion() {
    slide?.reset()
    motionGeneration++
    pageMotion?.cancel()
    pageMotion = null
    removePendingDraw()
    pages.forEach { it.view.animate().withEndAction(null).cancel() }
    moving = false
    closing = false
  }

  private fun releaseInput(view: View?) {
    val focus = view?.findFocus() ?: return
    (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
      ?.hideSoftInputFromWindow(focus.windowToken, 0)
    focus.clearFocus()
  }

  private fun addPageView(view: View) {
    addView(view, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
  }

  private fun removePendingDraw() {
    pendingDraw?.let { if (viewTreeObserver.isAlive) viewTreeObserver.removeOnPreDrawListener(it) }
    pendingDraw = null
  }

  // Bounds can stay unchanged after a staged page is remeasured. An
  // OnLayoutChangeListener then never fires and leaves the page transparent.
  // Pre-draw runs after measurement even when the bounds did not change.
  private fun afterPageLayout(page: View, generation: Int, block: () -> Unit) {
    removePendingDraw()
    val listener = object : ViewTreeObserver.OnPreDrawListener {
      override fun onPreDraw(): Boolean {
        if (generation != motionGeneration || page.parent !== this@NativeChatPageLayout) {
          removePendingDraw()
          return true
        }
        if (page.width <= 0 || page.height <= 0 || page.isLayoutRequested) return true
        removePendingDraw()
        block()
        return true
      }
    }
    pendingDraw = listener
    viewTreeObserver.addOnPreDrawListener(listener)
    invalidate()
  }

  private fun checkMainThread() {
    check(Looper.myLooper() == Looper.getMainLooper()) { "Native page navigation requires UI thread" }
  }
}
