// @ts-nocheck — evaluated by Expo Node tooling, outside the app tsconfig.
import type { ConfigContext, ExpoConfig } from 'expo/config';

import appJson from './app.json' with { type: 'json' };

type AppJson = { expo: ExpoConfig };

/**
 * Dynamic Expo config:
 * - No EAS Update / expo-updates
 * - AdMob IDs from the build environment:
 *   ADMOB_ANDROID_APP_ID, ADMOB_BANNER_UNIT_ANDROID, ADMOB_REWARDED_UNIT_ANDROID.
 *   Only unconfigured local Preview builds use Google's demo IDs.
 */
export default ({ config }: ConfigContext): ExpoConfig => {
  const base = (appJson as AppJson).expo;
  const appId = (process.env.ADMOB_ANDROID_APP_ID ?? '').trim();
  const banner = (process.env.ADMOB_BANNER_UNIT_ANDROID ?? '').trim();
  const rewarded = (process.env.ADMOB_REWARDED_UNIT_ANDROID ?? '').trim();
  const demo = process.env.EAS_BUILD_PROFILE === 'preview' && process.env.EAS_BUILD !== 'true'
    && !appId && !banner && !rewarded;
  // https://developers.google.com/admob/android/test-ads
  const androidAppId = demo ? 'ca-app-pub-3940256099942544~3347511713' : appId;
  const bannerUnitAndroid = demo ? 'ca-app-pub-3940256099942544/9214589741' : banner;
  const rewardedUnitAndroid = demo ? 'ca-app-pub-3940256099942544/5224354917' : rewarded;
  const plugins = [...(base.plugins ?? [])].filter((p) => {
    const name = Array.isArray(p) ? p[0] : p;
    return name !== 'expo-updates';
  });
  plugins.push('./plugins/with-android-anchor-build');

  if (androidAppId) {
    plugins.push(['./plugins/with-android-admob', { androidAppId }]);
  }

  const { updates: _updates, runtimeVersion: _runtimeVersion, ...rest } = base as ExpoConfig & {
    updates?: unknown;
    runtimeVersion?: unknown;
  };

  return {
    ...config,
    ...rest,
    plugins,
    extra: {
      ...(base.extra ?? {}),
      admobBannerUnitAndroid: bannerUnitAndroid,
      admobRewardedUnitAndroid: rewardedUnitAndroid,
    },
  };
};
