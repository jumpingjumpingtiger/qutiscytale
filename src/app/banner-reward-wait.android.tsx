import { useNativeDetail } from '@/components/native-detail';
import { useEffect, useRef, useState } from 'react';
import { router } from 'expo-router';
import { NativeHostedPage } from '@/components/native-hosted-page';
import { useTheme } from '@/hooks/use-theme';
import { showRewardedAdAndGrantBannerHide, preloadRewardedIfNeeded, rewardedAdsConfiguredForAndroid } from '@/services/ads';
import { formatBannerHideUntilLabel } from '@/services/banner-hide';

const MIN_WAIT_MS = 4_000;

export default function BannerRewardWaitAndroidScreen() {
  const detail = useNativeDetail();
  const theme = useTheme();
  const [secondsLeft, setSecondsLeft] = useState(Math.ceil(MIN_WAIT_MS / 1000));
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const startedRef = useRef(false);

  useEffect(() => {
    void preloadRewardedIfNeeded();
    const started = Date.now();
    const timer = setInterval(() => {
      const left = Math.max(0, MIN_WAIT_MS - (Date.now() - started));
      setSecondsLeft(Math.ceil(left / 1000));
      if (left <= 0) clearInterval(timer);
    }, 1_000);
    return () => clearInterval(timer);
  }, []);

  async function watchAd() {
    if (busy || startedRef.current || secondsLeft > 0) return;
    if (!rewardedAdsConfiguredForAndroid()) {
      setError('Rewarded ads are not configured in this build.');
      return;
    }
    startedRef.current = true;
    setBusy(true);
    setError('');
    try {
      const until = await showRewardedAdAndGrantBannerHide();
      if (until == null) {
        startedRef.current = false;
        setError('Ad was not completed. Try again, or close to keep the banner.');
        return;
      }
      if (detail) detail.close();
      else router.replace('/(tabs)/me');
      if (__DEV__) console.log(`[ads] banner hidden until ${formatBannerHideUntilLabel(until)}`);
    } catch (cause) {
      startedRef.current = false;
      setError(cause instanceof Error ? cause.message : 'Could not show ad');
    } finally {
      setBusy(false);
    }
  }

  return <>
    <NativeHostedPage kind="settings" title="Hide banner"
      style={{ flex: 1 }}
      model={JSON.stringify({
        palette: theme,
        sections: [{
          title: 'Hide sponsored banner for today',
          hint: error,
          items: [
            { id: 'description', label: 'Watch a short rewarded ad to hide the sponsored banner on Me until 23:59:59 local time.', icon: 'info', disabled: true },
            { id: 'wait', label: secondsLeft > 0 ? `Please wait · ${secondsLeft}s` : 'You can continue', icon: 'info', disabled: true },
            { id: 'watch', label: busy ? 'Opening ad…' : 'Watch ad & hide banner', subtitle: 'Hide the banner until tonight', icon: 'broadcast', disabled: secondsLeft > 0 || busy },
            { id: 'cancel', label: 'Cancel', icon: 'privacy', disabled: busy },
          ],
        }],
      })}
      onAction={({ nativeEvent }) => {
        if (nativeEvent.id === 'watch') void watchAd();
        else if (nativeEvent.id === 'cancel' && !busy) { if (detail) detail.close(); else router.back(); }
      }}
    />
  </>;
}
