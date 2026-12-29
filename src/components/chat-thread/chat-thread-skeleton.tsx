import { useEffect, useMemo, useState } from 'react';
import { StyleSheet, View, type LayoutChangeEvent } from 'react-native';
import Animated, {
  Easing,
  interpolate,
  useAnimatedStyle,
  useSharedValue,
  withRepeat,
  withTiming,
} from 'react-native-reanimated';

import { Spacing } from '@/constants/theme';
import { useTheme } from '@/hooks/use-theme';

type RowSpec = {
  side: 'left' | 'right';
  bubbleW: number;
  bubbleH: number;
};

/** Chat-shaped placeholders: peer (left) + soft green “mine” (right). */
const LEFT_W = [148, 112, 176, 128, 98, 156, 120];
const RIGHT_W = [132, 96, 158, 118, 88, 144];
const HEIGHTS = [36, 32, 44, 32, 32, 40, 32];

function buildRows(usableH: number): RowSpec[] {
  const count =
    usableH > 40
      ? Math.max(5, Math.min(11, Math.floor(usableH / 56)))
      : 7;
  const rows: RowSpec[] = [];
  for (let i = 0; i < count; i++) {
    const side: 'left' | 'right' = i % 3 === 2 ? 'right' : 'left';
    const widths = side === 'left' ? LEFT_W : RIGHT_W;
    rows.push({
      side,
      bubbleW: widths[i % widths.length]!,
      bubbleH: HEIGHTS[i % HEIGHTS.length]!,
    });
  }
  return rows;
}

type Props = {
  /**
   * Reserved band above the floating composer (same idea as list paddingBottom).
   * Ghost bubbles must stay in the visible strip between header and input.
   */
  bottomInset?: number;
};

/**
 * Lightweight open chrome while the slide runs / messages warm.
 * Fills only the message pane (header ↔ composer), not under the input bar.
 */
export function ChatThreadSkeleton({ bottomInset = 0 }: Props) {
  const theme = useTheme();
  const phase = useSharedValue(0);
  const [paneH, setPaneH] = useState(0);
  const padBottom = Math.max(bottomInset, Spacing.three);
  const usableH = Math.max(0, paneH - padBottom - Spacing.two);
  const rows = useMemo(() => buildRows(usableH || 420), [usableH]);
  const surface = theme.background;
  const peerGhost = theme.backgroundSelected;
  const peerAvatar = theme.backgroundRecord;
  const mineGhost = theme.tintMuted;

  useEffect(() => {
    phase.value = withRepeat(
      withTiming(1, { duration: 1100, easing: Easing.inOut(Easing.sin) }),
      -1,
      true
    );
  }, [phase]);

  const motionStyle = useAnimatedStyle(() => {
    const t = phase.value;
    const opacity = interpolate(t, [0, 1], [0.55, 1]);
    return { opacity };
  }, [phase]);

  const onPaneLayout = (e: LayoutChangeEvent) => {
    const h = Math.ceil(e.nativeEvent.layout.height);
    setPaneH((prev) => (prev === h ? prev : h));
  };

  return (
    <View
      style={[styles.root, { backgroundColor: surface }]}
      onLayout={onPaneLayout}
      pointerEvents="none"
      accessibilityLabel="Loading messages">
      {/* Content band only — empty bottom matches composer overlay. */}
      <Animated.View
        style={[
          styles.stack,
          motionStyle,
          {
            paddingBottom: padBottom,
          },
        ]}>
        {rows.map((row, i) =>
          row.side === 'left' ? (
            <View key={i} style={styles.rowLeft}>
              <View style={[styles.avatar, { backgroundColor: peerAvatar }]} />
              <View
                style={[
                  styles.bubble,
                  {
                    backgroundColor: peerGhost,
                    width: row.bubbleW,
                    height: row.bubbleH,
                  },
                ]}
              />
            </View>
          ) : (
            <View key={i} style={styles.rowRight}>
              <View
                style={[
                  styles.bubble,
                  {
                    backgroundColor: mineGhost,
                    width: row.bubbleW,
                    height: row.bubbleH,
                  },
                ]}
              />
            </View>
          )
        )}
      </Animated.View>
    </View>
  );
}

const styles = StyleSheet.create({
  root: StyleSheet.absoluteFill,
  stack: {
    flex: 1,
    justifyContent: 'space-evenly',
    paddingTop: Spacing.two,
  },
  rowLeft: {
    flexDirection: 'row',
    alignItems: 'flex-end',
    paddingHorizontal: Spacing.three,
    gap: 8,
  },
  rowRight: {
    flexDirection: 'row',
    justifyContent: 'flex-end',
    alignItems: 'flex-end',
    paddingHorizontal: Spacing.three,
  },
  avatar: {
    width: 28,
    height: 28,
    borderRadius: 14,
  },
  bubble: {
    borderRadius: 16,
  },
});
