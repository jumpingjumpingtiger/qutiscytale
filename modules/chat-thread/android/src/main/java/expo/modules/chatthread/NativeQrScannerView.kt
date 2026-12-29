package expo.modules.chatthread

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import android.app.Activity
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import expo.modules.interfaces.permissions.PermissionsStatus
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** CameraX QR scanner. Preview, permission UI and camera lifecycle stay native; only decoded data crosses to JS. */
class NativeQrScannerView(context: Context, appContext: AppContext) : ExpoView(context, appContext) {
  override val shouldUseAndroidLayout = true

  private val onQrScanned by EventDispatcher()
  internal var onQrScannedSink: ((Map<String, Any>) -> Unit)? = null
  private fun dispatchOnQrScanned(event: Map<String, Any>) {
    val sink = onQrScannedSink
    if (sink != null) sink(event)
    else if (context !is Activity) onQrScanned(event)
  }
  private val onStatus by EventDispatcher()
  internal var onStatusSink: ((Map<String, Any>) -> Unit)? = null
  private fun dispatchOnStatus(event: Map<String, Any>) {
    val sink = onStatusSink
    if (sink != null) sink(event)
    else if (context !is Activity) onStatus(event)
  }
  private val preview = PreviewView(context).apply {
    scaleType = PreviewView.ScaleType.FILL_CENTER
    // The hosted page animates as a view; a TextureView follows its clipping and alpha.
    implementationMode = PreviewView.ImplementationMode.COMPATIBLE
  }
  private val overlay = FrameLayout(context)
  private val permissionPanel = TextView(context).apply {
    text = "Allow camera access to scan a QR code"
    textSize = 16f
    gravity = Gravity.CENTER
    setPadding(dp(28), dp(18), dp(28), dp(18))
    setTextColor(Color.WHITE)
    setBackgroundColor(0xCC17212B.toInt())
    isClickable = true
    isFocusable = true
    setOnClickListener {
      if (grantedLast) startCamera()
      else if (permissionNeedsSettings) {
        runCatching {
          context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
      } else requestCameraPermission()
    }
  }
  private val scanFrame = View(context).apply {
    background = android.graphics.drawable.GradientDrawable().apply {
      setColor(Color.TRANSPARENT)
      setStroke(dp(2), Color.WHITE)
      cornerRadius = dp(18).toFloat()
    }
    isClickable = false
  }
  private val mainExecutor = ContextCompat.getMainExecutor(context)
  private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "native-qr-decode") }
  private val decoder = QrFrameDecoder()
  private val scanInFlight = AtomicBoolean(false)
  private var cameraProvider: ProcessCameraProvider? = null
  private var boundUseCases: Array<UseCase>? = null
  private var active = true
  private var destroyed = false
  private var cameraStarting = false
  private var cameraGeneration = 0
  private var grantedLast = false
  private var permissionRequested = false
  private var permissionNeedsSettings = false
  private var cameraError: String? = null

  init {
    addView(preview, LayoutParams(-1, -1))
    addView(overlay, LayoutParams(-1, -1))
    overlay.addView(scanFrame, FrameLayout.LayoutParams(dp(248), dp(248), Gravity.CENTER))
    overlay.addView(permissionPanel, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
    // The native host wires its event sinks before the first window attachment.
  }

  fun setActive(value: Boolean) {
    if (active == value) return
    active = value
    if (value) { scanInFlight.set(false); refreshPermissionState() } else stopCamera()
  }

  fun setPalette(background: String?, foreground: String?) {
    runCatching { if (!background.isNullOrBlank()) setBackgroundColor(Color.parseColor(background)) }
    permissionPanel.setTextColor(Color.WHITE)
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    refreshPermissionState()
  }

  override fun onDetachedFromWindow() {
    stopCamera()
    super.onDetachedFromWindow()
  }

  override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
    super.onWindowFocusChanged(hasWindowFocus)
    if (hasWindowFocus && isAttachedToWindow && active) refreshPermissionState()
  }

  fun destroy() {
    destroyed = true
    stopCamera()
    analysisExecutor.shutdownNow()
  }

  private fun requestCameraPermission() {
    permissionRequested = true
    val manager = appContext.permissions
    if (manager == null) {
      emitStatus("Camera permission manager is unavailable")
      return
    }
    manager.askForPermissions({ response ->
      val result = response[Manifest.permission.CAMERA]
      mainExecutor.execute {
        permissionNeedsSettings = result?.status != PermissionsStatus.GRANTED && result?.canAskAgain == false
        refreshPermissionState()
      }
    }, Manifest.permission.CAMERA)
  }

  private fun refreshPermissionState() {
    if (destroyed || !isAttachedToWindow) return
    val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    if (granted) permissionNeedsSettings = false
    permissionPanel.text = cameraError ?: if (permissionNeedsSettings)
      "Open app settings to allow camera access" else "Allow camera access to scan a QR code"
    permissionPanel.visibility = if (granted && cameraError == null) GONE else VISIBLE
    scanFrame.visibility = if (granted && active) VISIBLE else GONE
    if (granted != grantedLast) {
      grantedLast = granted
      dispatchOnStatus(mapOf("type" to "permission", "granted" to granted))
    }
    if (granted && active && cameraError == null) startCamera()
    else if (!granted || !active) stopCamera()
    if (!granted && active && isShown && hasWindowFocus() && !permissionRequested) {
      requestCameraPermission()
    }
  }

  private fun startCamera() {
    if (cameraStarting || destroyed || !isAttachedToWindow || !active || !grantedLast || cameraProvider != null) return
    val lifecycleOwner = context as? LifecycleOwner ?: appContext.currentActivity as? LifecycleOwner
    if (lifecycleOwner == null) {
      emitStatus("Camera lifecycle is unavailable")
      return
    }
    cameraStarting = true
    val generation = ++cameraGeneration
    val providerFuture = ProcessCameraProvider.getInstance(context)
    providerFuture.addListener({
      if (generation != cameraGeneration) return@addListener
      cameraStarting = false
      if (destroyed || !active || !grantedLast || !isAttachedToWindow) return@addListener
      runCatching {
        val provider = providerFuture.get()
        val cameraPreview = Preview.Builder().build().also { it.surfaceProvider = preview.surfaceProvider }
        val analysis = ImageAnalysis.Builder()
          .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
          .build()
        analysis.setAnalyzer(analysisExecutor) { image -> analyze(image) }
        provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, cameraPreview, analysis)
        boundUseCases = arrayOf(cameraPreview, analysis)
        cameraProvider = provider
        cameraError = null
        refreshPermissionState()
        emitStatus("ready")
      }.onFailure {
        cameraError = it.message ?: "Camera could not start — tap to retry"
        refreshPermissionState()
        emitStatus(cameraError!!)
      }
    }, mainExecutor)
  }

  private fun stopCamera() {
    cameraGeneration++
    val provider = cameraProvider
    val useCases = boundUseCases
    if (provider != null && useCases != null) provider.unbind(*useCases)
    cameraProvider = null
    boundUseCases = null
    cameraStarting = false
    scanInFlight.set(false)
  }

  private fun analyze(image: ImageProxy) {
    try {
      if (!active || destroyed || scanInFlight.get()) return
      val plane = image.planes.firstOrNull() ?: return
      val buffer = plane.buffer
      val rowStride = plane.rowStride
      val width = image.width
      val height = image.height
      if (plane.pixelStride != 1 || rowStride < width) return
      val sourceBytes = ByteArray(rowStride * height)
      buffer.rewind()
      buffer.get(sourceBytes, 0, minOf(sourceBytes.size, buffer.remaining()))
      val value = decoder.decode(sourceBytes, rowStride, width, height) ?: return
      val activeIdentityId = runCatching { NativeAppRepository.activeIdentityId(context) }.getOrNull().orEmpty()
      if (scanInFlight.compareAndSet(false, true)) {
        mainExecutor.execute {
          if (!destroyed && active) {
            val parsed = NativeQrPayloadParser.parse(value, activeIdentityId)
            val payloadJson = NativeQrPayloadParser.sanitizeForBridge(value, parsed)
            dispatchOnQrScanned(mapOf(
              // The Android scanner has already parsed the QR natively. Never bridge
              // the original camera payload; credentials and malformed payloads stay native.
              "data" to "",
              "payloadJson" to (payloadJson ?: ""),
              "errorCode" to (parsed.errorCode ?: ""),
            ))
          }
        }
        postDelayed({ if (!destroyed && active) scanInFlight.set(false) }, 1_200L)
      }
    } catch (_: Exception) {
      // A malformed camera frame should not stop subsequent frames from being analyzed.
    } finally {
      image.close()
    }
  }

  fun resumeScanning() { scanInFlight.set(false) }
  private fun emitStatus(message: String) = dispatchOnStatus(mapOf("type" to "status", "message" to message))
  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
