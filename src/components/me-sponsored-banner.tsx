import { AppAlert as Alert } from '@/components/app-alert';
import { NativeSponsoredBanner } from 'chat-thread';
import { router, useFocusEffect, type Href } from 'expo-router';
import { useCallback, useEffect, useState } from 'react';
import { Platform, StyleSheet, Text, View } from 'react-native';
import { InteractionPressable as Pressable } from '@/components/interaction-pressable';

import { Fonts, Spacing } from '@/constants/theme';
import { useTheme } from '@/hooks/use-theme';
import {
  getAdmobBannerUnitAndroid,
  rewardedAdsConfiguredForAndroid,
} from '@/services/ads';
import { isMeBannerHidden, subscribeBannerHide } from '@/services/banner-hide';

/**
 * Me-tab slot between Identity and Install instance.
 * Ad loads → Sponsored banner; otherwise a short product tip.
 * agent.24: X closes via rewarded ad → hide until local EOD.
 *
 * Android refresh timing and foreground/visibility gating belong to the native view.
 */
export function MeSponsoredBanner() {
  const theme = useTheme();
  const [hidden, setHidden] = useState(false);
  const unitId = Platform.OS === 'android' ? getAdmobBannerUnitAndroid() : '';
  const canRewardHide = rewardedAdsConfiguredForAndroid();

  const refreshHidden = useCallback(() => {
    void isMeBannerHidden().then(setHidden);
  }, []);

  useEffect(() => {
    refreshHidden();
    return subscribeBannerHide(refreshHidden);
  }, [refreshHidden]);

  useFocusEffect(
    useCallback(() => {
      refreshHidden();
    }, [refreshHidden])
  );

  if (hidden) {
    return null;
  }

  function onPressClose() {
    if (!canRewardHide) {
      Alert.alert(
        'Sponsored banner',
        'Rewarded ads are not available in this build, so the banner cannot be hidden yet.'
      );
      return;
    }
    Alert.alert(
      'Hide sponsored banner?',
      'Watch a short rewarded ad to hide this banner until tonight (23:59:59).',
      [
        { text: 'Cancel', style: 'cancel' },
        {
          text: 'Continue',
          onPress: () => router.push('/banner-reward-wait' as Href),
        },
      ]
    );
  }

  if (Platform.OS === 'android') {
    return (
      <NativeSponsoredBanner
        style={{ width: '100%' }}
        model={JSON.stringify({ palette: theme, unitId })}
        onAction={({ nativeEvent }) => {
          if (nativeEvent.action === 'close') onPressClose();
        }}
      />
    );
  }

  return (
    <View
      style={[
        styles.slot,
        {
          backgroundColor: theme.backgroundElement,
          borderColor: theme.border,
        },
      ]}>
      <View style={styles.headerRow}>
        <Text style={[styles.label, { color: theme.textSecondary }]}>Tip</Text>
        <Pressable
          accessibilityRole="button"
          accessibilityLabel="Hide sponsored banner"
          hitSlop={10}
          onPress={onPressClose}
          style={({ pressed }) => [styles.closeBtn, { opacity: pressed ? 0.5 : 1 }]}>
          <Text style={[styles.closeX, { color: theme.textSecondary }]}>×</Text>
        </Pressable>
      </View>

      <Text style={[styles.tipTitle, { color: theme.text, fontFamily: Fonts.rounded }]}>
        Stay on the same Wi‑Fi
      </Text>
      <Text style={[styles.tipBody, { color: theme.textSecondary }]}>
        Chats and files stay on your LAN — no cloud relay. Scan a friend’s identity QR, or open
        Discover to find peers on this network.
      </Text>
    </View>
  );
}

const styles = StyleSheet.create({
  slot: {
    borderRadius: 18,
    borderWidth: StyleSheet.hairlineWidth,
    padding: Spacing.three,
    gap: Spacing.one,
    overflow: 'hidden',
    alignItems: 'stretch',
  },
  headerRow: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
  },
  label: {
    fontSize: 11,
    fontWeight: '600',
    letterSpacing: 0.3,
  },
  closeBtn: {
    minWidth: 28,
    minHeight: 28,
    alignItems: 'center',
    justifyContent: 'center',
  },
  closeX: {
    fontSize: 22,
    fontWeight: '500',
    lineHeight: 24,
  },
  tipTitle: {
    fontSize: 16,
    fontWeight: '700',
  },
  tipBody: {
    fontSize: 13,
    lineHeight: 18,
  },
});
