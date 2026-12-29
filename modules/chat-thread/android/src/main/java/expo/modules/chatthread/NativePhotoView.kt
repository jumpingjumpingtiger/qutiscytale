package expo.modules.chatthread

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.ImageView
import kotlin.math.max
import org.telegram.ui.PhotoViewer

/** Zoom/pan lives inside the drawable matrix; hero transitions own the View transform. */
internal class NativePhotoView(context: Context) : ImageView(context) {
  var onSingleTap: (() -> Unit)? = null
  var onLongPressImage: (() -> Unit)? = null
  private var closing = false
  fun freezeForClose() {
    closing = true
    zoomAnimator?.cancel()
    (drawable as? android.graphics.drawable.Animatable)?.stop()
    onSingleTap = null
    onLongPressImage = null
  }
  private var zoom = 1f
  private var panX = 0f
  private var panY = 0f
  private val matrixValue = Matrix()
  private var zoomAnimator: ValueAnimator? = null
  private var lastFocusX = 0f
  private var lastFocusY = 0f
  private val scaling = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
    override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
      zoomAnimator?.cancel()
      lastFocusX = detector.focusX
      lastFocusY = detector.focusY
      return true
    }
    override fun onScale(detector: ScaleGestureDetector): Boolean {
      // PhotoViewer anchors the image to the moving pinch center.
      zoomTo((zoom * detector.scaleFactor).coerceIn(.8f, 3.5f), lastFocusX, lastFocusY)
      panX += detector.focusX - lastFocusX
      panY += detector.focusY - lastFocusY
      lastFocusX = detector.focusX
      lastFocusY = detector.focusY
      applyMatrix()
      return true
    }
    override fun onScaleEnd(detector: ScaleGestureDetector) {
      val target = zoom.coerceIn(1f, 3f)
      if (target != zoom) animateZoom(target, lastFocusX, lastFocusY)
    }
  })
  private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
    override fun onDown(event: MotionEvent): Boolean { zoomAnimator?.cancel(); return true }
    override fun onSingleTapConfirmed(event: MotionEvent): Boolean { onSingleTap?.invoke(); return true }
    override fun onLongPress(event: MotionEvent) { if (!scaling.isInProgress) onLongPressImage?.invoke() }
    override fun onDoubleTap(event: MotionEvent): Boolean {
      val end = if (zoom > 1.1f) 1f else 3f
      animateZoom(end, event.x, event.y)
      return true
    }
    override fun onScroll(first: MotionEvent?, event: MotionEvent, dx: Float, dy: Float): Boolean {
      if (!scaling.isInProgress && zoom > 1f) {
        panX -= dx; panY -= dy; applyMatrix()
      }
      return true
    }
  })

  init { scaleType = ScaleType.MATRIX; adjustViewBounds = false }

  override fun setImageBitmap(bitmap: Bitmap?) {
    super.setImageBitmap(bitmap)
    applyMatrix()
  }
  fun setAnimatedDrawable(value: android.graphics.drawable.Drawable) {
    setImageDrawable(value)
    applyMatrix()
  }

  override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
    super.onSizeChanged(w, h, oldw, oldh)
    applyMatrix()
  }

  override fun onTouchEvent(event: MotionEvent): Boolean {
    if (closing) return true
    parent?.requestDisallowInterceptTouchEvent(true)
    scaling.onTouchEvent(event)
    gestures.onTouchEvent(event)
    return true
  }

  fun drawnContentRect(): RectF {
    val pixels = drawable ?: return RectF(0f, 0f, width.toFloat(), height.toFloat())
    return RectF(0f, 0f, pixels.intrinsicWidth.toFloat(), pixels.intrinsicHeight.toFloat()).also {
      imageMatrix.mapRect(it)
    }
  }

  // PhotoViewer.animateTo uses a 250 ms decelerating clock and clamps
  // translation against the scaled image bounds on every frame.
  private fun animateZoom(target: Float, focusX: Float, focusY: Float) {
    zoomAnimator?.cancel()
    val pixels = drawable ?: return
    val w = pixels.intrinsicWidth.coerceAtLeast(1)
    val h = pixels.intrinsicHeight.coerceAtLeast(1)
    val fit = minOf(width.toFloat() / w, height.toFloat() / h)
    val start = zoom
    val startX = panX
    val startY = panY
    val endX = PhotoViewer.zoomOffset(startX, focusX - width / 2f, target / start, w * fit * target, width.toFloat())
    val endY = PhotoViewer.zoomOffset(startY, focusY - height / 2f, target / start, h * fit * target, height.toFloat())
    fun frame(t: Float) {
      zoom = start + (target - start) * t
      panX = startX + (endX - startX) * t
      panY = startY + (endY - startY) * t
      applyMatrix()
    }
    if (!ChatMotion.animationsEnabled()) { frame(1f); return }
    zoomAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
      duration = 250L
      interpolator = ChatMotion.pageEasing
      addUpdateListener { frame(it.animatedValue as Float) }
      start()
    }
  }

  private fun zoomTo(value: Float, focusX: Float, focusY: Float) {
    val ratio = value / zoom
    val dx = focusX - width / 2f
    val dy = focusY - height / 2f
    panX = dx - (dx - panX) * ratio
    panY = dy - (dy - panY) * ratio
    zoom = value
    applyMatrix()
  }

  private fun applyMatrix() {
    val pixels = drawable ?: return
    if (width <= 0 || height <= 0 || pixels.intrinsicWidth <= 0 || pixels.intrinsicHeight <= 0) return
    val source = RectF(0f, 0f, pixels.intrinsicWidth.toFloat(), pixels.intrinsicHeight.toFloat())
    val viewport = RectF(0f, 0f, width.toFloat(), height.toFloat())
    matrixValue.setRectToRect(source, viewport, Matrix.ScaleToFit.CENTER)
    val base = RectF(source).also { matrixValue.mapRect(it) }
    val maxX = max(0f, (base.width() * zoom - width) / 2f)
    val maxY = max(0f, (base.height() * zoom - height) / 2f)
    panX = panX.coerceIn(-maxX, maxX); panY = panY.coerceIn(-maxY, maxY)
    matrixValue.postScale(zoom, zoom, width / 2f, height / 2f)
    matrixValue.postTranslate(panX, panY)
    imageMatrix = matrixValue
    invalidate()
  }

  override fun onDetachedFromWindow() {
    zoomAnimator?.cancel(); zoomAnimator = null
    (drawable as? android.graphics.drawable.Animatable)?.stop()
    super.onDetachedFromWindow()
  }
  override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
    super.onWindowFocusChanged(hasWindowFocus)
    (drawable as? android.graphics.drawable.Animatable)?.let { if (hasWindowFocus && !closing) it.start() else it.stop() }
  }
}
