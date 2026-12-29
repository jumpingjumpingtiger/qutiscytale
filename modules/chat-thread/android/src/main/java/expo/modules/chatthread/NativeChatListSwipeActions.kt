package expo.modules.chatthread

import android.animation.ValueAnimator
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.PathInterpolator
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.abs

/** Swipe the row's content independently of RecyclerView's item animator. */
internal class NativeChatListSwipeActions(
  private val enabled: () -> Boolean,
  private val keyAt: (RecyclerView.ViewHolder) -> String?,
  private val onDelete: (RecyclerView.ViewHolder) -> Unit,
) : RecyclerView.SimpleOnItemTouchListener() {
  private var opened: SwipeDialogRow? = null
  private var candidate: SwipeDialogRow? = null
  private var candidateKey: String? = null
  private var startX = 0f
  private var startY = 0f
  private var initial = 0f
  private var dragging = false
  private var consumedDown = false
  private var actionTap = false
  private var width = 0f
  private var slop = 0
  private val animations = mutableMapOf<SwipeDialogRow, ValueAnimator>()
  private val settleCurve = PathInterpolator(.2f, .75f, .25f, 1f)

  fun attach(list: RecyclerView) {
    val density = list.resources.displayMetrics.density
    width = 88f * density
    slop = ViewConfiguration.get(list.context).scaledTouchSlop
    list.addOnItemTouchListener(this)
    list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
      override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
        if (newState == RecyclerView.SCROLL_STATE_DRAGGING && !dragging) close()
      }
    })
    list.addOnChildAttachStateChangeListener(object : RecyclerView.OnChildAttachStateChangeListener {
      override fun onChildViewAttachedToWindow(view: View) = Unit
      override fun onChildViewDetachedFromWindow(view: View) {
        val row = view as? SwipeDialogRow ?: return
        reset(row)
        if (candidate === row) { candidate = null; candidateKey = null; dragging = false }
      }
    })
  }

  fun onBind(view: View, key: String) {
    val row = view as? SwipeDialogRow ?: return
    if (row.boundKey != key) {
      reset(row)
      row.boundKey = key
    }
  }

  private fun reset(row: SwipeDialogRow) {
    animations.remove(row)?.cancel()
    row.setSwipeOffset(0f)
    if (opened === row) opened = null
  }

  private fun settle(row: SwipeDialogRow, target: Float) {
    animations.remove(row)?.cancel()
    val from = row.content.translationX
    if (from == target) return
    if (!ChatMotion.animationsEnabled()) { row.setSwipeOffset(target); return }
    val animator = ValueAnimator.ofFloat(from, target)
    animator.duration = (160L * (abs(target - from) / width).coerceIn(.4f, 1f)).toLong()
    animator.interpolator = settleCurve
    animator.addUpdateListener { row.setSwipeOffset(it.animatedValue as Float) }
    animator.addListener(object : android.animation.AnimatorListenerAdapter() {
      override fun onAnimationEnd(animation: android.animation.Animator) {
        if (animations[row] === animation) animations.remove(row)
      }
    })
    animations[row] = animator
    animator.start()
  }

  private fun close() {
    opened?.let { settle(it, 0f) }
    opened = null
  }

  override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
    when (e.actionMasked) {
      MotionEvent.ACTION_DOWN -> {
        dragging = false; actionTap = false; consumedDown = false
        startX = e.x; startY = e.y
        val open = opened
        val sameOpen = open != null && e.y >= open.top + open.translationY && e.y <= open.bottom + open.translationY
        if (open != null && !sameOpen) close()
        val child = (if (sameOpen) open else rv.findChildViewUnder(e.x, e.y)) as? SwipeDialogRow
        val key = child?.let { keyAt(rv.getChildViewHolder(it)) }
        candidate = if (enabled() && key != null) child else null
        candidateKey = key
        initial = child?.content?.translationX ?: 0f
        if (sameOpen && candidate != null) {
          animations.remove(child)?.cancel()
          consumedDown = true
          actionTap = e.x >= child!!.right - width
          return true
        }
      }
      MotionEvent.ACTION_MOVE -> {
        if (candidate != null && horizontal(e)) {
          begin(rv, e)
          return true
        }
      }
      MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { candidate = null; candidateKey = null }
    }
    return false
  }

  private fun horizontal(e: MotionEvent): Boolean {
    val dx = e.x - startX
    val dy = e.y - startY
    return abs(dx) > slop && abs(dx) > abs(dy) * 1.3f && (dx < 0 || initial < 0)
  }

  private fun begin(rv: RecyclerView, e: MotionEvent) {
    dragging = true; actionTap = false
    val row = candidate ?: return
    if (opened !== row) close()
    animations.remove(row)?.cancel()
    initial = row.content.translationX
    val dx = e.x - startX
    startX += if (dx < 0) -slop.toFloat() else slop.toFloat()
    rv.parent?.requestDisallowInterceptTouchEvent(true)
    row.setSwipeOffset((initial + e.x - startX).coerceIn(-width, 0f))
  }

  override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) {
    val row = candidate ?: return
    when (e.actionMasked) {
      MotionEvent.ACTION_MOVE -> {
        if (!dragging && horizontal(e)) begin(rv, e)
        if (dragging) row.setSwipeOffset((initial + e.x - startX).coerceIn(-width, 0f))
        else if (abs(e.y - startY) > slop || abs(e.x - startX) > slop) actionTap = false
      }
      MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
        val holder = rv.getChildViewHolder(row)
        val valid = candidateKey != null && keyAt(holder) == candidateKey && enabled()
        val delete = valid && e.actionMasked == MotionEvent.ACTION_UP && consumedDown && actionTap
        val reveal = valid && e.actionMasked == MotionEvent.ACTION_UP &&
          ((dragging && row.content.translationX < -width * .45f) || (!dragging && consumedDown && !delete))
        if (reveal) {
          opened = row
          settle(row, -width)
        } else {
          if (opened === row) opened = null
          settle(row, 0f)
        }
        candidate = null; candidateKey = null; dragging = false; consumedDown = false; actionTap = false
        rv.parent?.requestDisallowInterceptTouchEvent(false)
        if (delete) onDelete(holder)
      }
    }
  }
}
