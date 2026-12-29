/**
 * Google Mobile Ads (Android only) — agent.admod / agent.18 / agent.24.
 *
 * - SDK + first banner request start at app boot (preload host).
 * - Remount / refresh is throttled to ≥60s (AdMob-safe).
 * - Background → foreground only refreshes when the throttle window elapsed.
 * - Rewarded ads (banner hide) preload in background; show uses cache first.
 */

import Constants from 'expo-constants';
import { Platform } from 'react-native';
import ChatThreadModule from 'chat-thread';
import { publishBannerHide } from '@/services/banner-hide';

let lifecycleStarted = false;

let initPromise: Promise<boolean> | null = null;
let rewardedPreload: Promise<void> | null = null;

type AdsExtra = {
  admobBannerUnitAndroid?: string;
  admobRewardedUnitAndroid?: string;
};

export function getAdmobBannerUnitAndroid(): string {
  const extra = Constants.expoConfig?.extra as AdsExtra | undefined;
  return (extra?.admobBannerUnitAndroid ?? '').trim();
}

export function getAdmobRewardedUnitAndroid(): string {
  const extra = Constants.expoConfig?.extra as AdsExtra | undefined;
  return (extra?.admobRewardedUnitAndroid ?? '').trim();
}

export function adsConfiguredForAndroid(): boolean {
  return (
    Platform.OS === 'android' &&
    (getAdmobBannerUnitAndroid().length > 0 || getAdmobRewardedUnitAndroid().length > 0)
  );
}

export function rewardedAdsConfiguredForAndroid(): boolean {
  return Platform.OS === 'android' && getAdmobRewardedUnitAndroid().length > 0;
}

/** Initialize Mobile Ads SDK once. Safe to call repeatedly. */
export async function initializeAds(): Promise<boolean> {
  if (!adsConfiguredForAndroid()) return false;
  if (initPromise) return initPromise;

  initPromise = ChatThreadModule.initializeMobileAds().catch((e) => {
    console.warn('[ads] native initialize failed', e);
    return false;
  });

  return initPromise;
}

/** Background preload when unit is configured and cache is empty/expired. */
export async function preloadRewardedIfNeeded(): Promise<void> {
  if (!rewardedAdsConfiguredForAndroid()) return;
  const ok = await initializeAds();
  if (!ok) return;
  if (rewardedPreload) return rewardedPreload;
  rewardedPreload = ChatThreadModule.preloadRewardedAd(getAdmobRewardedUnitAndroid())
    .then(() => { if (__DEV__) console.log('[ads] native rewarded preload complete'); })
    .catch((e) => { if (__DEV__) console.warn('[ads] native rewarded preload failed', e); })
    .finally(() => { rewardedPreload = null; });
  return rewardedPreload;
}

/**
 * Show a rewarded ad (preloaded if ready). Returns true when the user earned the reward
 * (or completed an opened view — same policy as clozetest).
 */
export async function showRewardedAd(): Promise<boolean> {
  if (!rewardedAdsConfiguredForAndroid()) return false;
  const ok = await initializeAds();
  if (!ok) return false;
  const result = await ChatThreadModule.showRewardedAd(getAdmobRewardedUnitAndroid());
  void preloadRewardedIfNeeded();
  return result;
}

/** Android combines the rewarded-view result and the local EOD setting write natively. */
export async function showRewardedAdAndGrantBannerHide(): Promise<number | null> {
  if (!rewardedAdsConfiguredForAndroid()) return null;
  const ok = await initializeAds();
  if (!ok) return null;
  const until = await ChatThreadModule.showRewardedAdAndGrantBannerHide(getAdmobRewardedUnitAndroid());
  if (until != null) publishBannerHide(until);
  return until;
}

/**
 * Boot: initialize the SDK and preload rewarded ads. Android banner visibility,
 * refresh throttling and foreground scheduling are owned by NativeSponsoredBannerView.
 * Call once from root layout.
 */
export function startAdsLifecycle(): void {
  if (lifecycleStarted || !adsConfiguredForAndroid()) return;
  lifecycleStarted = true;
  if (__DEV__) console.log('[ads] lifecycle start (boot preload schedule)');

  void initializeAds().then((ok) => {
    if (!ok) {
      if (__DEV__) console.warn('[ads] SDK init failed; no banner generation');
      return;
    }
    void preloadRewardedIfNeeded();
    if (__DEV__) {
      console.log(`[ads] SDK ready; banner=${getAdmobBannerUnitAndroid()} rewarded=${getAdmobRewardedUnitAndroid()}`);
    }
  });
}
