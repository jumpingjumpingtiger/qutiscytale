import { router, Stack } from 'expo-router';
import { useEffect, useRef, useState } from 'react';
import { ActivityIndicator, StyleSheet, Text, View } from 'react-native';

import { AppButton } from '@/components/ui';
import { Fonts, Spacing } from '@/constants/theme';
import { useTheme } from '@/hooks/use-theme';
import { showRewardedAdAndGrantBannerHide, preloadRewardedIfNeeded, rewardedAdsConfiguredForAndroid } from '@/services/ads';
import { formatBannerHideUntilLabel } from '@/services/banner-hide';

/** agent.24: explain EOD hide, wait ≥4s, then play rewarded ad. */
const MIN_WAIT_MS = 4_000;

export default function BannerRewardWaitScreen() {
  const theme = useTheme();
  const [canContinue, setCanContinue] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [secondsLeft, setSecondsLeft] = useState(Math.ceil(MIN_WAIT_MS / 1000));
  const startedRef = useRef(false);

  useEffect(() => {
    void preloadRewardedIfNeeded();
    const started = Date.now();
    const tick = setInterval(() => {
      const left = Math.max(0, MIN_WAIT_MS - (Date.now() - started));
      setSecondsLeft(Math.ceil(left / 1000));
      if (left <= 0) {
        setCanContinue(true);
        clearInterval(tick);
      }
    }, 200);
    const unlock = setTimeout(() => {
      setCanContinue(true);
      setSecondsLeft(0);
    }, MIN_WAIT_MS);
    return () => {
      clearInterval(tick);
      clearTimeout(unlock);
    };
  }, []);

  async function onWatchAd() {
    if (busy || startedRef.current) return;
    if (!rewardedAdsConfiguredForAndroid()) {
      setError('Rewarded ads are not configured in this build.');
      return;
    }
    startedRef.current = true;
    setBusy(true);
    setError(null);
    try {
      const until = await showRewardedAdAndGrantBannerHide();
      if (until == null) {
        startedRef.current = false;
        setError('Ad was not completed. Try again, or close to keep the banner.');
        return;
      }
      router.replace('/(tabs)/me');
      // Brief confirmation via status is enough; Me already hides the slot.
      if (__DEV__) {
        console.log(`[ads] banner hidden until ${formatBannerHideUntilLabel(until)}`);
      }
    } catch (e) {
      startedRef.current = false;
      setError(e instanceof Error ? e.message : 'Could not show ad');
    } finally {
      setBusy(false);
    }
  }

  return (
    <>
      <Stack.Screen options={{ title: 'Hide banner', presentation: 'modal' }} />
      <View style={[styles.root, { backgroundColor: theme.background }]}>
        <Text style={[styles.title, { color: theme.text, fontFamily: Fonts.rounded }]}>
          Hide sponsored banner for today
        </Text>
        <Text style={[styles.body, { color: theme.textSecondary }]}>
          Watch a short rewarded ad to hide the sponsored banner on Me until tonight
          (23:59:59 local time). After that, the banner can show again tomorrow.
        </Text>
        {secondsLeft > 0 ? (
          <Text style={[styles.countdown, { color: theme.tint, fontFamily: Fonts.rounded }]}>
            {secondsLeft}
          </Text>
        ) : (
          <Text style={[styles.body, { color: theme.textSecondary }]}>You can continue.</Text>
        )}

        {busy ? <ActivityIndicator color={theme.tint} style={{ marginTop: Spacing.three }} /> : null}
        {error ? <Text style={{ color: theme.danger, textAlign: 'center' }}>{error}</Text> : null}

        <View style={styles.actions}>
          <AppButton
            title={
              busy
                ? 'Opening ad…'
                : secondsLeft > 0
                  ? `Watch ad & hide banner (${secondsLeft})`
                  : 'Watch ad & hide banner'
            }
            onPress={() => void onWatchAd()}
            disabled={!canContinue || busy}
          />
          <AppButton title="Cancel" variant="ghost" onPress={() => router.back()} disabled={busy} />
        </View>
      </View>
    </>
  );
}

const styles = StyleSheet.create({
  root: {
    flex: 1,
    padding: Spacing.four,
    gap: Spacing.three,
    justifyContent: 'center',
  },
  title: {
    fontSize: 22,
    fontWeight: '700',
    textAlign: 'center',
  },
  body: {
    fontSize: 15,
    lineHeight: 22,
    textAlign: 'center',
  },
  countdown: {
    fontSize: 48,
    fontWeight: '800',
    textAlign: 'center',
    lineHeight: 56,
  },
  actions: {
    marginTop: Spacing.three,
    gap: Spacing.two,
  },
});
