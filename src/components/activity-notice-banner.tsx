import { Platform, StyleSheet, Text, View } from 'react-native';
import { useState } from 'react';
import { NativeNoticeBanner } from 'chat-thread';
import { InteractionPressable as Pressable } from '@/components/interaction-pressable';
import { AppAlert as Alert } from '@/components/app-alert';

import { Fonts, Spacing } from '@/constants/theme';
import { useTheme } from '@/hooks/use-theme';
import type { ActivityNotice, ActivityNoticeKind, ActivityNoticeTab } from '@/services/activity-notices';

type Props = {
  notices: ActivityNotice[];
  nativeTab?: ActivityNoticeTab;
  collapseNativeGroupJoinRequests?: boolean;
  onPress: (notice: ActivityNotice) => void;
  onDismiss: (notice: ActivityNotice) => void;
  onDismissed?: (snapshot?: string) => void;
};

/** Top-of-tab prompts for friend/group join activity. */
export function ActivityNoticeBanner({ notices, nativeTab, collapseNativeGroupJoinRequests, onPress, onDismiss, onDismissed }: Props) {
  const theme = useTheme();
  const [nativeHeight, setNativeHeight] = useState(() => 8 + Math.min(3, notices.length) * 80);
  if (Platform.OS === 'android' && nativeTab) return <NativeNoticeBanner style={{ height: nativeHeight }} model={JSON.stringify({
    palette: theme,
    tab: nativeTab,
    collapseGroupJoinRequests: collapseNativeGroupJoinRequests ?? false,
  })}
    onContentSize={({ nativeEvent }) => setNativeHeight(Math.ceil(nativeEvent.height))}
    onAction={({ nativeEvent }) => {
      const notice = nativeNotice(nativeEvent) ?? resolveNotice(nativeEvent.id, notices);
      if (nativeEvent.action === 'open' && notice) onPress(notice);
      else if (nativeEvent.action === 'unavailable' && notice) {
        Alert.alert('Group unavailable', 'You are no longer a member of this group.');
      } else if (nativeEvent.action === 'error') {
        Alert.alert('Could not open notice', nativeEvent.message ?? 'Please try again.');
      }
    }}
    onDismissed={({ nativeEvent }) => {
      if (onDismissed) onDismissed(nativeEvent.snapshot);
      else {
        const notice = resolveNotice(nativeEvent.id, notices);
        if (notice) onDismiss(notice);
      }
    }} />;
  if (notices.length === 0) return null;

  return (
    <View style={styles.wrap}>
      {notices.slice(0, 3).map((notice) => (
        <Pressable
          key={notice.id}
          accessibilityRole="button"
          onPress={() => onPress(notice)}
          style={({ pressed }) => [
            styles.card,
            {
              backgroundColor: theme.backgroundElement,
              borderColor: theme.tint,
              opacity: pressed ? 0.85 : 1,
            },
          ]}>
          <View style={styles.textCol}>
            <Text style={[styles.title, { color: theme.text, fontFamily: Fonts.rounded }]}>
              {notice.title}
            </Text>
            <Text style={[styles.body, { color: theme.textSecondary }]}>{notice.body}</Text>
          </View>
          <Pressable
            accessibilityRole="button"
            accessibilityLabel="Dismiss"
            hitSlop={10}
            onPress={() => onDismiss(notice)}
            style={styles.dismiss}>
            <Text style={{ color: theme.textSecondary, fontSize: 16 }}>×</Text>
          </Pressable>
        </Pressable>
      ))}
    </View>
  );
}

export function nativeNotice(event: { id: string; kind?: string; tab?: string; title?: string; body?: string; peerIdentityId?: string; groupId?: string }): ActivityNotice | null {
  const kinds: ActivityNoticeKind[] = ['friend_incoming', 'friend_accepted', 'group_join_incoming', 'group_joined'];
  if (!event.kind || !kinds.includes(event.kind as ActivityNoticeKind) || (event.tab !== 'contacts' && event.tab !== 'groups')) return null;
  return { id: event.id, kind: event.kind as ActivityNoticeKind, tab: event.tab, title: event.title ?? '', body: event.body ?? '',
    peerIdentityId: event.peerIdentityId || null, groupId: event.groupId || null, createdAt: 0, dismissedAt: null };
}

function resolveNotice(id: string, notices: ActivityNotice[]): ActivityNotice | undefined {
  const exact = notices.find((item) => item.id === id);
  if (exact) return exact;
  if (!id.startsWith('agg-join:')) return undefined;
  const groupId = id.slice('agg-join:'.length);
  const first = notices.find((item) => item.kind === 'group_join_incoming' && item.groupId === groupId);
  return first ? { ...first, id } : undefined;
}

const styles = StyleSheet.create({
  wrap: {
    paddingHorizontal: Spacing.three,
    paddingTop: Spacing.two,
    gap: Spacing.two,
  },
  card: {
    flexDirection: 'row',
    alignItems: 'center',
    borderWidth: StyleSheet.hairlineWidth,
    borderRadius: 12,
    paddingVertical: Spacing.two,
    paddingLeft: Spacing.three,
    paddingRight: Spacing.two,
    gap: Spacing.two,
  },
  textCol: { flex: 1, gap: 2 },
  title: { fontSize: 14, fontWeight: '700' },
  body: { fontSize: 12, lineHeight: 16 },
  dismiss: {
    minWidth: 32,
    minHeight: 32,
    alignItems: 'center',
    justifyContent: 'center',
  },
});
