import { useEffect, type ReactNode } from 'react';
import { Platform } from 'react-native';

import { adsConfiguredForAndroid, startAdsLifecycle } from '@/services/ads';

/**
 * Boots AdMob at app start: SDK init + first refresh token + foreground 60s gate.
 * Banner creatives stay inline on Me (off-screen ads risk AdMob policy).
 */
export function AdsProvider({ children }: { children: ReactNode }) {
  useEffect(() => {
    if (Platform.OS === 'android' && adsConfiguredForAndroid()) {
      startAdsLifecycle();
    }
  }, []);

  return children;
}
