import type { ReactNode } from 'react';
import { StyleSheet, Text, View, type TextStyle, type ViewStyle } from 'react-native';
import { InteractionPressable as Pressable } from '@/components/interaction-pressable';

import { Fonts, Spacing } from '@/constants/theme';
import { useTheme } from '@/hooks/use-theme';
import Animated, { interpolateColor, useAnimatedStyle, useReducedMotion, useSharedValue, withTiming } from 'react-native-reanimated';
import { Motion } from '@/constants/motion';

const AnimatedButton = Animated.createAnimatedComponent(Pressable);

type Props = {
  title: string;
  onPress: () => void;
  onPressIn?: () => void;
  variant?: 'primary' | 'secondary' | 'danger' | 'ghost' | 'success' | 'muted';
  disabled?: boolean;
  style?: ViewStyle;
  labelStyle?: TextStyle;
  /** Optional leading icon (Scan / QR glyphs). */
  icon?: ReactNode;
  /** Suppress pressed fill as well (toggle buttons that already change label). */
  quietPress?: boolean;
};

function pressedBackground(
  variant: NonNullable<Props['variant']>,
  theme: ReturnType<typeof useTheme>
): string {
  // Darken solid fills so white label stays readable (never fade with opacity).
  if (variant === 'primary' || variant === 'success') return theme.tintPressed;
  if (variant === 'danger') return theme.dangerPressed;
  if (variant === 'muted') return theme.neutralControlPressed;
  if (variant === 'secondary') return theme.border;
  return theme.backgroundSelected;
}

export function AppButton({
  title,
  onPress,
  onPressIn,
  variant = 'primary',
  disabled,
  style,
  labelStyle,
  icon,
  quietPress = false,
}: Props) {
  const theme = useTheme();
  const progress = useSharedValue(0);
  const reduced = useReducedMotion();

  const backgroundColor =
    variant === 'primary'
      ? theme.tint
      : variant === 'success'
        ? theme.success
        : variant === 'danger'
          ? theme.danger
          : variant === 'muted'
              ? theme.neutralControl
            : variant === 'secondary'
              ? theme.backgroundSelected
              : 'transparent';

  const color =
    variant === 'primary' ||
    variant === 'danger' ||
    variant === 'success' ||
    variant === 'muted'
      ? variant === 'danger' ? theme.textOnDanger : theme.textOnAccent
      : theme.text;

  const pressedFill = pressedBackground(variant, theme);
  const fillStyle = useAnimatedStyle(() => ({
    backgroundColor: disabled || quietPress ? backgroundColor : interpolateColor(progress.value, [0, 1], [backgroundColor, pressedFill]),
  }));

  return (
    <AnimatedButton
      feedback="none"
      accessibilityRole="button"
      disabled={disabled}
      onPress={onPress}
      onPressIn={() => {
        progress.set(withTiming(1, { duration: reduced ? 0 : Motion.pressIn }));
        onPressIn?.();
      }}
      onPressOut={() => { progress.set(withTiming(0, { duration: reduced ? 0 : Motion.pressOut })); }}
      style={[
        styles.base,
        {
          // Button shapes are communicated by their fill, not an outline.
          borderWidth: 0,
          // Only mute when disabled — never lower opacity on press (looks gray on OEM skins).
          opacity: disabled ? 0.55 : 1,
        },
        style,
        fillStyle,
      ]}>
      <View style={styles.row} pointerEvents="none">
        {icon}
        <Text style={[styles.label, { color, fontFamily: Fonts.rounded }, labelStyle]}>{title}</Text>
      </View>
    </AnimatedButton>
  );
}

export function EmptyState({
  title,
  subtitle,
}: {
  title: string;
  subtitle?: string;
}) {
  const theme = useTheme();
  return (
    <View style={styles.empty}>
      <Text style={[styles.emptyTitle, { color: theme.text, fontFamily: Fonts.rounded }]}>
        {title}
      </Text>
      {subtitle ? (
        <Text style={[styles.emptySubtitle, { color: theme.textSecondary }]}>{subtitle}</Text>
      ) : null}
    </View>
  );
}

export function StatusPill({
  label,
  tone = 'neutral',
}: {
  label: string;
  tone?: 'neutral' | 'good' | 'warn' | 'bad';
}) {
  const theme = useTheme();
  const bg =
    tone === 'good'
      ? theme.tintMuted
      : tone === 'bad'
        ? theme.dangerSurface
        : tone === 'warn'
          ? theme.warningSurface
          : theme.backgroundSelected;
  const color =
    tone === 'good'
      ? theme.tint
      : tone === 'bad'
        ? theme.danger
        : theme.textSecondary;

  return (
    <View style={[styles.pill, { backgroundColor: bg }]}>
      <Text style={[styles.pillText, { color }]}>{label}</Text>
    </View>
  );
}

const styles = StyleSheet.create({
  base: {
    minHeight: 48,
    borderRadius: 14,
    alignItems: 'center',
    justifyContent: 'center',
    paddingHorizontal: Spacing.four,
    borderWidth: 0,
  },
  row: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 8,
  },
  label: {
    fontSize: 16,
    fontWeight: '600',
  },
  empty: {
    padding: Spacing.five,
    alignItems: 'center',
    gap: Spacing.two,
  },
  emptyTitle: {
    fontSize: 18,
    fontWeight: '600',
    textAlign: 'center',
  },
  emptySubtitle: {
    fontSize: 14,
    textAlign: 'center',
    lineHeight: 20,
  },
  pill: {
    paddingHorizontal: 10,
    paddingVertical: 4,
    borderRadius: 999,
  },
  pillText: {
    fontSize: 12,
    fontWeight: '600',
  },
});
