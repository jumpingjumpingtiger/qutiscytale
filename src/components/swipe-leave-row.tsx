import type { ReactNode } from 'react';
import { StyleSheet, Text, View } from 'react-native';
import { InteractionPressable as Pressable } from '@/components/interaction-pressable';
import ReanimatedSwipeable from 'react-native-gesture-handler/ReanimatedSwipeable';

import { ListRow } from '@/components/list-row';
import { Spacing } from '@/constants/theme';
import { useTheme } from '@/hooks/use-theme';

type Props = {
  title: string;
  subtitle?: string;
  subtitleContent?: ReactNode;
  meta?: string;
  badge?: string;
  badgeContent?: ReactNode;
  online?: boolean;
  unreadCount?: number;
  onPress?: () => void;
  onPressIn?: () => void;
  onLeave: () => void;
  leaveLabel?: string;
  right?: ReactNode;
  leading?: ReactNode;
  /** When false, row stays visually unchanged on press (chat list). */
  pressHighlight?: boolean;
};

/**
 * Row swipe → Leave. Uses ReanimatedSwipeable so the pan runs on the UI
 * thread (legacy RNGH Swipeable was JS-driven and stuttered on Contacts/Groups).
 */
export function SwipeLeaveRow({
  title,
  subtitle,
  subtitleContent,
  meta,
  badge,
  badgeContent,
  online,
  unreadCount,
  onPress,
  onPressIn,
  onLeave,
  leaveLabel = 'Leave Group',
  right,
  leading,
  pressHighlight = false,
}: Props) {
  const theme = useTheme();

  function renderRightActions(): ReactNode {
    return (
      <View style={[styles.actions, { backgroundColor: theme.danger }]}>
        <Pressable
          accessibilityRole="button"
          accessibilityLabel={leaveLabel}
          onPress={onLeave}
          style={({ pressed }) => [
            styles.leave,
            { backgroundColor: theme.danger, opacity: pressed ? 0.85 : 1 },
          ]}>
          <Text style={[styles.leaveLabel, { color: theme.textOnDanger }]}>{leaveLabel}</Text>
        </Pressable>
      </View>
    );
  }

  return (
    <ReanimatedSwipeable
      containerStyle={{ backgroundColor: theme.danger, marginBottom: Spacing.one }}
      overshootRight={false}
      friction={2}
      rightThreshold={40}
      dragOffsetFromRightEdge={12}
      renderRightActions={renderRightActions}>
      <ListRow
        separator="none"
        title={title}
        subtitle={subtitle}
        subtitleContent={subtitleContent}
        meta={meta}
        badge={badge}
        badgeContent={badgeContent}
        online={online}
        unreadCount={unreadCount}
        onPress={onPress}
        onPressIn={onPressIn}
        pressHighlight={pressHighlight}
        right={right}
        leading={leading}
      />
    </ReanimatedSwipeable>
  );
}

const styles = StyleSheet.create({
  actions: {
    width: 112,
    marginVertical: 0,
  },
  leave: {
    flex: 1,
    alignItems: 'center',
    justifyContent: 'center',
    paddingHorizontal: Spacing.two,
  },
  leaveLabel: {
    fontWeight: '700',
    fontSize: 13,
    textAlign: 'center',
  },
});
