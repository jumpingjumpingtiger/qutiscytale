import { useEffect } from 'react';
import { StyleSheet, Text, View, useWindowDimensions } from 'react-native';
import { InteractionPressable as Pressable } from '@/components/interaction-pressable';
import Animated, {
  cancelAnimation,
  Easing,
  useAnimatedStyle,
  useSharedValue,
  withDelay,
  withRepeat,
  withTiming,
} from 'react-native-reanimated';

import { Fonts, Spacing } from '@/constants/theme';
import { useTheme } from '@/hooks/use-theme';

function Ripple({ delay, size, color }: { delay: number; size: number; color: string }) {
  const progress = useSharedValue(0);

  useEffect(() => {
    progress.value = 0;
    progress.value = withDelay(
      delay,
      withRepeat(
        withTiming(1, { duration: 2800, easing: Easing.out(Easing.quad) }),
        -1,
        false
      )
    );
    return () => {
      cancelAnimation(progress);
    };
  }, [delay, progress]);

  const style = useAnimatedStyle(() => {
    const t = progress.value;
    return {
      transform: [{ scale: 0.18 + t * 1.15 }],
      opacity: 0.5 * (1 - t),
    };
  });

  return (
    <Animated.View
      pointerEvents="none"
      style={[
        {
          position: 'absolute',
          width: size,
          height: size,
          borderRadius: size / 2,
          borderWidth: 2.5,
          borderColor: color,
          backgroundColor: `${color}1A`,
        },
        style,
      ]}
    />
  );
}

const TRACK_W = 56;
const TRACK_H = 32;
const THUMB = 26;
const THUMB_PAD = 3;

/**
 * Classic iOS/Android-style switch: gray/silver track, white thumb, ON/OFF label.
 */
export function BssidSegmentControl({
  on,
  busy,
  onSet,
  label = 'BSSID',
  accessibilityLabel = label,
}: {
  on: boolean;
  busy?: boolean;
  onSet: (enabled: boolean) => void;
  label?: string;
  accessibilityLabel?: string;
}) {
  const theme = useTheme();
  const busyFlag = busy ?? false;

  // Keep thumb, label, and accessibility state in the same render. Animating
  // the thumb after `on` changed briefly showed ON while it was still left.
  const thumbOffset = on ? TRACK_W - THUMB - THUMB_PAD : THUMB_PAD;

  // Active controls follow the selected theme (blue in Day, palette tint in
  // Night) so ON remains visible against the muted Discovery surface.
  const trackOn = theme.tint;
  const trackOff = theme.backgroundSelected;

  return (
    <View style={styles.bssidRow}>
      <Pressable
        accessibilityRole="switch"
        accessibilityState={{ checked: on, busy: busyFlag }}
        accessibilityLabel={`${accessibilityLabel} ${on ? 'ON' : 'OFF'}`}
        disabled={busyFlag}
        onPress={() => onSet(!on)}
        style={styles.switchHit}>
        <Text style={[styles.bssidLabel, { color: theme.textSecondary, fontFamily: Fonts.rounded }]}>
          {label}
        </Text>
        <View style={[styles.switchTrack, { backgroundColor: on ? trackOn : trackOff }]}>
          <View
            style={[
              styles.switchThumb,
              {
                backgroundColor: theme.backgroundElement,
                shadowColor: '#000',
              },
              { transform: [{ translateX: thumbOffset }] },
            ]}
          />
        </View>
        <Text
          style={[
            styles.switchState,
            {
              color: on ? theme.tint : theme.textSecondary,
              fontFamily: Fonts.rounded,
              fontWeight: on ? '800' : '600',
            },
          ]}>
          {busyFlag ? '…' : on ? 'ON' : 'OFF'}
        </Text>
      </Pressable>
    </View>
  );
}

/**
 * Radar pad — Wi‑Fi name + BSSID prefix when matching is on.
 */
export function DiscoverRadarPad({
  active = false,
  bssidOn,
  wifiName,
  bssidShort,
  size,
}: {
  active?: boolean;
  bssidOn: boolean;
  wifiName: string | null;
  bssidShort: string | null;
  size: number;
}) {
  const theme = useTheme();
  const green = theme.tint;
  const rippleSize = size * 0.92;

  return (
    <View
      collapsable={false}
      style={[
        styles.pad,
        {
          width: size,
          height: size,
          opacity: active ? 1 : 0.88,
        },
      ]}>
      <View style={styles.radar} pointerEvents="none">
        {active ? (
          <>
            <Ripple delay={0} size={rippleSize} color={green} />
            <Ripple delay={700} size={rippleSize} color={green} />
            <Ripple delay={1400} size={rippleSize} color={green} />
            <Ripple delay={2100} size={rippleSize} color={green} />
          </>
        ) : null}
      </View>

      <View style={styles.hub}>
        {bssidOn ? (
          <>
            <Text
              style={[styles.ssid, { color: theme.text, fontFamily: Fonts.rounded }]}
              numberOfLines={2}>
              {wifiName?.trim() || 'Wi‑Fi name unavailable'}
            </Text>
            <Text style={[styles.bssidAddr, { color: theme.textSecondary }]} numberOfLines={1}>
              {bssidShort || '—'}
            </Text>
          </>
        ) : (
          <Text
            style={[styles.offHint, { color: theme.textSecondary, fontFamily: Fonts.rounded }]}
            numberOfLines={3}>
            BSSID off — Wi‑Fi hidden
          </Text>
        )}
      </View>
    </View>
  );
}

/** Shared sizing helper: radar + controls ≤ half window height. */
export function useDiscoverTopBudget() {
  const { width, height } = useWindowDimensions();
  const topMax = Math.floor(height * 0.5);
  const controlsBlock = 88;
  const padSize = Math.max(
    140,
    Math.min(width - Spacing.three * 2, topMax - controlsBlock - Spacing.two)
  );
  return { topMax, padSize, width, height };
}

const styles = StyleSheet.create({
  pad: {
    justifyContent: 'center',
    alignItems: 'center',
    alignSelf: 'center',
    overflow: 'visible',
  },
  radar: {
    position: 'absolute',
    top: 0,
    right: 0,
    bottom: 0,
    left: 0,
    alignItems: 'center',
    justifyContent: 'center',
  },
  hub: {
    alignItems: 'center',
    gap: 6,
    zIndex: 2,
    paddingHorizontal: Spacing.two,
    width: '88%',
  },
  ssid: {
    fontSize: 16,
    fontWeight: '700',
    textAlign: 'center',
    lineHeight: 20,
  },
  bssidAddr: {
    fontSize: 11,
    fontWeight: '500',
    textAlign: 'center',
    fontVariant: ['tabular-nums'],
    letterSpacing: 0.2,
  },
  offHint: {
    fontSize: 14,
    fontWeight: '600',
    textAlign: 'center',
    lineHeight: 20,
  },
  bssidRow: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'center',
  },
  bssidLabel: {
    fontSize: 13,
    fontWeight: '700',
    letterSpacing: 0.4,
  },
  switchHit: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 10,
    paddingVertical: 4,
  },
  switchTrack: {
    width: TRACK_W,
    height: TRACK_H,
    borderRadius: TRACK_H / 2,
    justifyContent: 'center',
  },
  switchThumb: {
    position: 'absolute',
    left: 0,
    width: THUMB,
    height: THUMB,
    borderRadius: THUMB / 2,
    shadowOffset: { width: 0, height: 1 },
    shadowOpacity: 0.22,
    shadowRadius: 2,
    elevation: 3,
  },
  switchState: {
    fontSize: 14,
    letterSpacing: 0.6,
    minWidth: 32,
  },
});
