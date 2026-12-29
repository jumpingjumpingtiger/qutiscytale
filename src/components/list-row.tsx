import type { ReactNode } from 'react';
import { StyleSheet, Text, View } from 'react-native';
import { InteractionPressable as Pressable } from '@/components/interaction-pressable';

import { StatusPill } from '@/components/ui';
import { Fonts, Spacing } from '@/constants/theme';
import { useTheme } from '@/hooks/use-theme';

type Props = {
  title: string;
  subtitle?: string;
  /** Optional compact content row (e.g. a small icon and an ownership label). */
  subtitleContent?: ReactNode;
  meta?: string;
  online?: boolean;
  unreadCount?: number;
  badge?: string;
  badgeContent?: ReactNode;
  onPress?: () => void;
  onPressIn?: () => void;
  /**
   * When false, tapping does not flash a gray selected background / ripple.
   * Use for expand-collapse rows where the layout change is enough feedback.
   */
  pressHighlight?: boolean;
  right?: ReactNode;
  /** Optional leading control (e.g. avatar). */
  leading?: ReactNode;
  /** Gap uses the page background; `none` lets a swipe container own spacing. */
  separator?: 'line' | 'gap' | 'none';
};

export function ListRow({
  title,
  subtitle,
  subtitleContent,
  meta,
  online,
  unreadCount = 0,
  badge,
  badgeContent,
  onPress,
  onPressIn,
  pressHighlight = true,
  right,
  leading,
  separator = 'line',
}: Props) {
  const theme = useTheme();

  return (
    <Pressable
      feedback="none"
      onPress={onPress}
      onPressIn={onPressIn}
      disabled={!onPress && !onPressIn}
      unstable_pressDelay={0}
      android_ripple={{ color: 'transparent' }}
      style={({ pressed }) => [
        styles.row,
        {
          // Instant selected fill — Android ripple is animated and looks like a slow fade.
          backgroundColor:
            pressed && onPress && pressHighlight ? theme.backgroundSelected : theme.backgroundRecord,
        },
        separator !== 'line' && styles.noSeparator,
        separator === 'gap' && styles.recordGap,
      ]}>
      {leading}
      <View style={styles.main}>
        <View style={styles.titleRow}>
          <Text style={[styles.title, { color: theme.text, fontFamily: Fonts.rounded }]} numberOfLines={1}>
            {title}
          </Text>
          {badge ? <StatusPill label={badge} tone="neutral" /> : null}
          {badgeContent ? <View style={styles.badgeContent}>{badgeContent}</View> : null}
          {online != null ? (
            <StatusPill label={online ? 'Online' : 'Offline'} tone={online ? 'good' : 'neutral'} />
          ) : null}
        </View>
        {subtitleContent ?? (subtitle ? (
          <Text style={[styles.subtitle, { color: theme.textSecondary }]} numberOfLines={2}>
            {subtitle}
          </Text>
        ) : null)}
        {meta ? (
          <Text style={[styles.meta, { color: theme.textSecondary }]} numberOfLines={1}>
            {meta}
          </Text>
        ) : null}
      </View>
      {unreadCount > 0 ? (
        <View style={[styles.unread, { backgroundColor: theme.danger }]}>
        <Text style={[styles.unreadText, { color: theme.textOnDanger }]}>{unreadCount > 99 ? '99+' : unreadCount}</Text>
        </View>
      ) : null}
      {right}
    </Pressable>
  );
}

const styles = StyleSheet.create({
  row: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: Spacing.three,
    paddingHorizontal: Spacing.three,
    paddingVertical: Spacing.three,
    borderBottomWidth: StyleSheet.hairlineWidth,
  },
  main: {
    flex: 1,
    gap: 4,
  },
  noSeparator: {
    borderBottomWidth: 0,
  },
  recordGap: {
    marginBottom: Spacing.one,
  },
  titleRow: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: Spacing.two,
  },
  title: {
    flexShrink: 1,
    fontSize: 16,
    fontWeight: '600',
  },
  badgeContent: {
    minWidth: 24,
    height: 24,
    alignItems: 'center',
    justifyContent: 'center',
  },
  subtitle: {
    fontSize: 14,
    lineHeight: 18,
  },
  meta: {
    fontSize: 12,
  },
  unread: {
    minWidth: 22,
    height: 22,
    borderRadius: 11,
    paddingHorizontal: 6,
    alignItems: 'center',
    justifyContent: 'center',
  },
  unreadText: {
    fontSize: 12,
    fontWeight: '700',
  },
});
