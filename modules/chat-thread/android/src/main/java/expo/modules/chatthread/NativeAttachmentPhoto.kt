package expo.modules.chatthread

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.doOnPreDraw
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

/** A native image-only window. It owns gestures, decode lifetime and close completion. */
internal class NativeAttachmentPhoto(
  private val activity: Activity,
  private val uri: String,
  private val title: String,
  private val origin: RectF?,
  private val command: (String) -> Unit,
  private val removed: () -> Unit,
) {
  private var dialog: Dialog? = null
  private var closing = false
  private var generation = 0
  private var ready = false
  private var animation: android.graphics.drawable.Animatable? = null
  private var animatedReady = false
  private val root = FrameLayout(activity)
  private val backdrop = View(activity).apply { setBackgroundColor(Color.BLACK); alpha = 0f }
  private val photo = NativePhotoView(activity)
  private val controls = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(0x88000000.toInt()); alpha = 0f }
  fun show() {
    if (dialog != null || activity.isFinishing || activity.isDestroyed) return
    val window = object : Dialog(activity, android.R.style.Theme_DeviceDefault_NoActionBar) {
      @Deprecated("Dialog back compatibility") override fun onBackPressed() { close() }
    }
    dialog = window
    root.addView(backdrop, FrameLayout.LayoutParams(-1, -1)); root.addView(photo, FrameLayout.LayoutParams(-1, -1))
    fun button(label: String, action: () -> Unit) = android.widget.ImageButton(activity).apply {
      contentDescription = label
      layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
      setImageDrawable(ProfileActionIconDrawable(label.lowercase(), Color.WHITE, dp(22)))
      background = actionSurface(Color.TRANSPARENT, Color.WHITE, dp(24))
      setOnClickListener { action() }
    }
    controls.addView(button("Close") { close() })
    controls.addView(TextView(activity).apply { text = title; textSize = 13f; setTextColor(Color.WHITE); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(0, -2, 1f))
    controls.addView(button("Share") { close("share") }); controls.addView(button("Forward") { close("forward-one") })
    root.addView(controls, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
    ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets -> val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars()); controls.setPadding(bars.left, bars.top, bars.right, 0); insets }
    var controlsShown = true
    fun showControls(show: Boolean) {
      if (closing || show == controlsShown) return
      controlsShown = show
      controls.animate().cancel()
      controls.visibility = View.VISIBLE
      for (i in 0 until controls.childCount) controls.getChildAt(i).isEnabled = show
      controls.animate().alpha(if (show) 1f else 0f).setDuration(120).withEndAction {
        if (!controlsShown) controls.visibility = View.INVISIBLE
      }.start()
    }
    photo.onSingleTap = { showControls(!controlsShown) }
    photo.onLongPressImage = { showControls(true) }
    window.setContentView(root); window.setOnCancelListener { close() }; window.setCanceledOnTouchOutside(false)
    window.setOnDismissListener { generation++; animation?.stop(); animation = null; photo.animate().cancel(); backdrop.animate().cancel(); controls.animate().cancel(); photo.setImageBitmap(null); dialog = null; removed() }
    window.window?.apply { setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT)); attributes = attributes.apply { windowAnimations = 0 }; clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND); WindowCompat.setDecorFitsSystemWindows(this, false) }
    window.show(); window.window?.setLayout(-1, -1)
    val token = ++generation
    // A cached preview remains visible while the full-resolution decode completes.
    MediaBitmapLoader.request(activity, uri, false) { bitmap, _ ->
      if (token != generation || closing || dialog == null || bitmap == null || animatedReady) return@request
      photo.setImageBitmap(bitmap)
      if (!ready) { ready = true; photo.doOnPreDraw { if (token == generation && !closing) enter() } }
    }
    val extension = title.substringAfterLast('.', "").lowercase()
    if (extension in setOf("gif", "webp")) {
      NativeChatExecutors.media.execute {
        val drawable = NativeAnimatedDrawable.decode(activity, uri, title)
        photo.post {
          if (token == generation && !closing && dialog != null && drawable is android.graphics.drawable.Animatable) {
            animatedReady = true; animation = drawable
            photo.setAnimatedDrawable(drawable); drawable.start()
            if (!ready) { ready = true; photo.doOnPreDraw { if (token == generation && !closing) enter() } }
          } else (drawable as? android.graphics.drawable.Animatable)?.stop()
        }
      }
    }
    backdrop.animate().alpha(1f).setDuration(160).start(); controls.animate().alpha(1f).setDuration(160).start()
  }
  private fun originTransform(): FloatArray? {
    val source = origin ?: return null
    val target = photo.drawnContentRect(); if (source.width() <= 0 || source.height() <= 0 || target.width() <= 0 || target.height() <= 0) return null
    val location = IntArray(2); root.getLocationOnScreen(location)
    val sx = source.width() / target.width(); val sy = source.height() / target.height()
    return floatArrayOf(sx, sy, source.left - location[0] - target.left * sx, source.top - location[1] - target.top * sy)
  }
  private fun enter() {
    val transform = originTransform() ?: return
    photo.pivotX = 0f; photo.pivotY = 0f; photo.scaleX = transform[0]; photo.scaleY = transform[1]; photo.translationX = transform[2]; photo.translationY = transform[3]
    photo.animate().scaleX(1f).scaleY(1f).translationX(0f).translationY(0f).setDuration(180).setInterpolator(DecelerateInterpolator(1.5f)).start()
  }
  fun close(after: String? = null, immediately: Boolean = false) {
    if (immediately) { closing = true; generation++; photo.animate().cancel(); dialog?.dismiss(); return }
    if (closing) return
    closing = true; generation++; photo.animate().cancel()
    val current = dialog ?: return
    val transform = if (ready) originTransform() else null
    controls.animate().alpha(0f).setDuration(100).start(); backdrop.animate().alpha(0f).setDuration(150).start()
    val animation = photo.animate().setDuration(150).setInterpolator(DecelerateInterpolator(1.5f))
    if (transform == null) animation.alpha(0f) else animation.scaleX(transform[0]).scaleY(transform[1]).translationX(transform[2]).translationY(transform[3])
    animation.withEndAction { current.dismiss(); if (after != null) command(after) }.start()
  }
  private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()
}
