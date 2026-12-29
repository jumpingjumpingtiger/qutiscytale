package expo.modules.chatthread

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.gms.ads.AdListener
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.AdSize
import com.google.android.gms.ads.LoadAdError
import com.google.ads.mediation.admob.AdMobAdapter
import com.google.android.gms.ads.AdView
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import org.json.JSONObject
import java.util.WeakHashMap

internal object NativeBannerLifecycle {
  private val views = WeakHashMap<NativeSponsoredBannerView, Unit>()
  @Volatile private var foreground = true
  @Synchronized fun register(view: NativeSponsoredBannerView) { views[view] = Unit; view.onAppForegroundChanged(foreground) }
  @Synchronized fun unregister(view: NativeSponsoredBannerView) { views.remove(view); view.onAppForegroundChanged(false) }
  @Synchronized fun setForeground(value: Boolean) { foreground = value; views.keys.toList().forEach { it.onAppForegroundChanged(value) } }
}

/** Android-owned Me banner card and AdView; RN only supplies theme and refresh generation. */
class NativeSponsoredBannerView(context: Context, appContext: AppContext) : ExpoView(context, appContext) {
  override val shouldUseAndroidLayout = true
  private val onAction by EventDispatcher()
  internal var onActionSink: ((Map<String, Any>) -> Unit)? = null
  private fun dispatchOnAction(event: Map<String, Any>) {
    onActionSink?.invoke(event) ?: onAction(event)
  }
  private val card = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
  private val header = LinearLayout(context).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
  }
  private val label = TextView(context).apply { textSize = 11f; setTypeface(typeface, android.graphics.Typeface.BOLD) }
  private val close = TextView(context).apply {
    text = "×"; textSize = 22f; gravity = Gravity.CENTER; isClickable = true; isFocusable = true
    contentDescription = "Hide sponsored banner"
    setOnClickListener { dispatchOnAction(mapOf("action" to "close")) }
  }
  private val tip = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
  private val tipTitle = TextView(context).apply { text = "Stay on the same Wi‑Fi"; textSize = 16f; setTypeface(typeface, android.graphics.Typeface.BOLD) }
  private val tipBody = TextView(context).apply {
    text = "Chats and files stay on your LAN — no cloud relay. Scan a friend’s identity QR, or open Discover to find peers on this network."
    textSize = 13f
  }
  private val adHolder = FrameLayout(context)
  private var adView: AdView? = null
  private var palette = JSONObject()
  private var adUnitId = ""
  private var generation = -1
  private var requestedGeneration = Int.MIN_VALUE
  private var requestedUnitId = ""
  private var loaded = false
  private var loading = false
  private var adRequestGeneration = 0L
  private val handler = Handler(Looper.getMainLooper())
  private var appForeground = true
  private val refreshTask = Runnable {
    if (canRequest()) {
      if (!loading) requestAd()
      scheduleRefresh()
    }
  }

  init {
    addView(card, LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))
    card.setPadding(dp(16), dp(10), dp(16), dp(14))
    card.addView(header, LinearLayout.LayoutParams(-1, dp(28)))
    header.addView(label, LinearLayout.LayoutParams(0, -1, 1f))
    header.addView(close, LinearLayout.LayoutParams(dp(32), -1))
    tip.addView(tipTitle)
    tip.addView(tipBody, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
    card.addView(tip, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3) })
    card.addView(adHolder, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
    adHolder.visibility = View.GONE
    renderPalette()
    renderLoadedState()
  }

  fun setModel(raw: String?) {
    val next = runCatching { JSONObject(raw ?: "{}") }.getOrDefault(JSONObject())
    palette = next.optJSONObject("palette") ?: JSONObject()
    val nextUnit = next.optString("unitId").trim()
    val nextGeneration = next.optInt("generation", 1)
    renderPalette()
    if (nextUnit != adUnitId || nextGeneration != generation) {
      adUnitId = nextUnit
      generation = nextGeneration
      if (adUnitId.isBlank() || generation <= 0) {
        adRequestGeneration += 1
        adView?.destroy()
        adView = null
        requestedGeneration = Int.MIN_VALUE
        requestedUnitId = ""
        loaded = false
        loading = false
        adHolder.removeAllViews()
        adHolder.layoutParams = (adHolder.layoutParams as LinearLayout.LayoutParams).apply { height = 0 }
        renderLoadedState()
        updateRefreshSchedule()
        return
      }
      loadIfReady()
    }
  }

  private fun loadIfReady() {
    if (width <= 0 || adUnitId.isBlank() || generation <= 0 || !canRequest()) return
    if (adView != null && requestedGeneration == generation && requestedUnitId == adUnitId) return
    adView?.destroy()
    val requestGeneration = ++adRequestGeneration
    requestedGeneration = generation
    requestedUnitId = adUnitId
    loaded = false
    loading = false
    adHolder.layoutParams = (adHolder.layoutParams as LinearLayout.LayoutParams).apply { height = 0 }
    renderLoadedState()
    val available = width - paddingLeft - paddingRight - card.paddingLeft - card.paddingRight
    val widthDp = (available / resources.displayMetrics.density).toInt().coerceAtLeast(1)
    val adSize = AdSize.getCurrentOrientationAnchoredAdaptiveBannerAdSize(context, widthDp)
    val created = AdView(context).apply {
      adUnitId = this@NativeSponsoredBannerView.adUnitId
      setAdSize(adSize)
    }
    created.adListener = object : AdListener() {
      private fun isCurrentRequest() = requestGeneration == adRequestGeneration && adView === created

      override fun onAdLoaded() {
        if (!isCurrentRequest()) return
        loaded = true
        loading = false
        adHolder.layoutParams = (adHolder.layoutParams as LinearLayout.LayoutParams).apply {
          height = adSize.getHeightInPixels(context)
        }
        renderLoadedState()
        dispatchOnAction(mapOf("action" to "loaded"))
        updateRefreshSchedule()
      }
      override fun onAdFailedToLoad(error: LoadAdError) {
        if (!isCurrentRequest()) return
        loaded = false
        loading = false
        renderLoadedState()
        android.util.Log.w("NativeSponsoredBanner", "Ad load failed: ${error.domain} code=${error.code} ${error.message}")
        dispatchOnAction(mapOf("action" to "failed"))
        // Keep retrying while this card is attached, visible, and the app is foregrounded.
        updateRefreshSchedule()
      }
    }
    adView = created
    adHolder.removeAllViews()
    adHolder.addView(created, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
    adHolder.visibility = View.INVISIBLE
    requestAd()
  }

  private fun renderPalette() {
    fun color(key: String, fallback: String): Int = runCatching {
      Color.parseColor(palette.optString(key, fallback))
    }.getOrDefault(Color.parseColor(fallback))
    val background = color("backgroundElement", "#F0F4F8")
    val border = color("border", "#D7DFE8")
    card.background = GradientDrawable().apply {
      setColor(background)
      cornerRadius = dp(18).toFloat()
      setStroke(dp(1), border)
    }
    val primary = color("text", "#182334")
    val secondary = color("textSecondary", "#687789")
    label.setTextColor(secondary)
    close.setTextColor(secondary)
    tipTitle.setTextColor(primary)
    tipBody.setTextColor(secondary)
  }

  private fun renderLoadedState() {
    label.text = if (loaded) "Sponsored" else "Tip"
    tip.visibility = if (loaded) View.GONE else View.VISIBLE
    adHolder.visibility = if (loaded) View.VISIBLE else if (adView != null) View.INVISIBLE else View.GONE
  }

  override fun onDetachedFromWindow() {
    NativeBannerLifecycle.unregister(this)
    handler.removeCallbacks(refreshTask)
    super.onDetachedFromWindow()
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    NativeBannerLifecycle.register(this)
  }

  // The native tab is measured while its Activity container is still invisible.
  // Becoming visible may be the first opportunity to request an ad.
  override fun onVisibilityAggregated(isVisible: Boolean) {
    super.onVisibilityAggregated(isVisible)
    syncVisibility(isVisible)
  }

  fun onAppForegroundChanged(foreground: Boolean) {
    appForeground = foreground
    syncVisibility(isShown)
  }

  private fun syncVisibility(visible: Boolean) {
    if (visible && canRequest()) {
      adView?.resume()
      loadIfReady()
      updateRefreshSchedule()
    } else {
      handler.removeCallbacks(refreshTask)
      adView?.pause()
    }
  }

  private fun canRequest() = isAttachedToWindow && appForeground && isShown && windowVisibility == View.VISIBLE
  private fun requestAd() {
    val current = adView ?: return
    if (!canRequest() || loading) return
    loading = true
    val request = AdRequest.Builder()
      .addNetworkExtrasBundle(AdMobAdapter::class.java, Bundle().apply { putString("npa", "1") })
      .build()
    runCatching { current.loadAd(request) }.onFailure { error ->
      loading = false
      android.util.Log.w("NativeSponsoredBanner", "Ad refresh failed", error)
      updateRefreshSchedule()
    }
  }
  private fun updateRefreshSchedule() {
    handler.removeCallbacks(refreshTask)
    if (canRequest() && adView != null) handler.postDelayed(refreshTask, 60_000L)
  }
  private fun scheduleRefresh() { handler.removeCallbacks(refreshTask); if (canRequest()) handler.postDelayed(refreshTask, 60_000L) }

  override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
    super.onSizeChanged(width, height, oldWidth, oldHeight)
    loadIfReady()
  }

  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
