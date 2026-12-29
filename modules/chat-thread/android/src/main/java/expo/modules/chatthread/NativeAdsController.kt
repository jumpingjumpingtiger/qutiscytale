package expo.modules.chatthread

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Bundle
import com.google.android.gms.ads.AdError
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.FullScreenContentCallback
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.MobileAds
import com.google.android.gms.ads.rewarded.RewardedAd
import com.google.android.gms.ads.rewarded.RewardedAdLoadCallback
import com.google.android.gms.ads.OnUserEarnedRewardListener
import com.google.ads.mediation.admob.AdMobAdapter

/** Native Google Mobile Ads initialization, rewarded preload, and presentation owner. */
internal object NativeAdsController {
  private const val REWARDED_CACHE_TTL_MS = 60 * 60 * 1000L
  private const val LOAD_TIMEOUT_MS = 15_000L
  private val main = Handler(Looper.getMainLooper())
  private val lock = Any()
  @Volatile private var initialized = false
  private var initializing = false
  private val initCallbacks = mutableListOf<(Boolean) -> Unit>()
  private var cachedAd: RewardedAd? = null
  private var cachedAt = 0L
  @Volatile private var rewardedUnitId: String = ""
  private var loading = false
  private var loadGeneration = 0L
  private val loadCallbacks = mutableListOf<(Boolean) -> Unit>()
  private var showing = false

  fun initialize(context: Context, complete: (Boolean) -> Unit) {
    if (initialized) { complete(true); return }
    synchronized(lock) {
      if (initialized) { complete(true); return }
      initCallbacks += complete
      if (initializing) return
      initializing = true
    }
    main.post {
      runCatching {
        MobileAds.initialize(context.applicationContext) {
          finishInitialize(true)
        }
      }.onFailure { finishInitialize(false) }
    }
  }

  private fun finishInitialize(ok: Boolean) {
    val callbacks: List<(Boolean) -> Unit>
    synchronized(lock) {
      if (initialized) return
      initialized = ok
      initializing = false
      callbacks = initCallbacks.toList()
      initCallbacks.clear()
    }
    callbacks.forEach { runCatching { it(ok) } }
  }

  fun preload(context: Context, unitId: String, complete: (Boolean) -> Unit) {
    if (unitId.isBlank()) { complete(false); return }
    rewardedUnitId = unitId.trim()
    initialize(context) { ready ->
      if (!ready) { complete(false); return@initialize }
      var generation = 0L
      var alreadyCached = false
      var shouldLoad = false
      synchronized(lock) {
        val current = cachedAd
        if (current != null && System.currentTimeMillis() - cachedAt < REWARDED_CACHE_TTL_MS) {
          alreadyCached = true
        } else if (loading) {
          loadCallbacks += complete
        } else {
          loading = true
          loadCallbacks += complete
          generation = ++loadGeneration
          shouldLoad = true
        }
      }
      if (alreadyCached) { complete(true); return@initialize }
      if (!shouldLoad) return@initialize
      val timeout = Runnable { finishLoad(generation, null) }
      main.postDelayed(timeout, LOAD_TIMEOUT_MS)
      val request = AdRequest.Builder()
        .addNetworkExtrasBundle(AdMobAdapter::class.java, Bundle().apply { putString("npa", "1") })
        .build()
      runCatching {
        RewardedAd.load(context.applicationContext, unitId, request, object : RewardedAdLoadCallback() {
          override fun onAdLoaded(ad: RewardedAd) {
            main.removeCallbacks(timeout)
            finishLoad(generation, ad)
          }
          override fun onAdFailedToLoad(error: LoadAdError) {
            main.removeCallbacks(timeout)
            android.util.Log.w("NativeAds", "Rewarded ad load failed: ${error.code}")
            finishLoad(generation, null)
          }
        })
      }.onFailure {
        main.removeCallbacks(timeout)
        finishLoad(generation, null)
      }
    }
  }

  /** Native lifecycle callback: refresh an expired/empty rewarded cache on foreground resume. */
  fun onForegroundChanged(context: Context, foreground: Boolean) {
    if (!foreground) return
    val unitId = rewardedUnitId
    if (unitId.isBlank()) return
    val shouldPreload = synchronized(lock) {
      cachedAd == null || System.currentTimeMillis() - cachedAt >= REWARDED_CACHE_TTL_MS
    }
    if (shouldPreload) preload(context.applicationContext, unitId) { }
  }

  private fun finishLoad(generation: Long, ad: RewardedAd?) {
    val callbacks: List<(Boolean) -> Unit>
    synchronized(lock) {
      if (!loading || generation != loadGeneration) return
      loading = false
      cachedAd = ad
      cachedAt = if (ad != null) System.currentTimeMillis() else 0L
      callbacks = loadCallbacks.toList()
      loadCallbacks.clear()
    }
    callbacks.forEach { runCatching { it(ad != null) } }
  }

  fun show(context: Context, activity: Activity?, unitId: String, complete: (Boolean) -> Unit) {
    if (unitId.isBlank() || activity == null) { complete(false); return }
    synchronized(lock) {
      if (showing) { complete(false); return }
      showing = true
    }
    val showCached: (RewardedAd?) -> Unit = { ad ->
      if (ad == null) {
        preload(context, unitId) { loaded ->
          if (!loaded) finishShow(false, complete)
          else showCachedAd(activity, consumeCached(), complete)
        }
      } else {
        showCachedAd(activity, ad, complete)
      }
    }
    showCached(consumeCached())
  }

  private fun consumeCached(): RewardedAd? = synchronized(lock) {
    val ad = cachedAd
    cachedAd = null
    if (ad != null && System.currentTimeMillis() - cachedAt >= REWARDED_CACHE_TTL_MS) null else ad
  }

  private fun showCachedAd(activity: Activity, ad: RewardedAd?, complete: (Boolean) -> Unit) {
    if (ad == null || activity.isFinishing || activity.isDestroyed) {
      finishShow(false, complete)
      return
    }
    var opened = false
    var earned = false
    var finished = false
    fun finish(result: Boolean) {
      if (finished) return
      finished = true
      finishShow(result, complete)
    }
    ad.fullScreenContentCallback = object : FullScreenContentCallback() {
      override fun onAdShowedFullScreenContent() { opened = true }
      override fun onAdDismissedFullScreenContent() { finish(earned || opened) }
      override fun onAdFailedToShowFullScreenContent(error: AdError) { finish(false) }
    }
    runCatching {
      ad.show(activity, OnUserEarnedRewardListener { earned = true })
    }.onFailure { finish(false) }
  }

  private fun finishShow(result: Boolean, complete: (Boolean) -> Unit) {
    synchronized(lock) { showing = false }
    complete(result)
  }
}
