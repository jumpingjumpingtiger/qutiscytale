import { AppAlert as Alert } from '@/components/app-alert';
import {router, Stack, type Href } from 'expo-router';
import { useEffect, useMemo, useRef, useState } from 'react';
import { FlatList, StyleSheet, View, Platform} from 'react-native';
import { InteractionPressable as Pressable } from '@/components/interaction-pressable';
import { useSQLiteContext } from 'expo-sqlite';
import { GestureHandlerRootView } from 'react-native-gesture-handler';

import { NativeDirectoryList } from 'chat-thread';
import { ActivityNoticeBanner } from '@/components/activity-notice-banner';
import { PlazaEntries } from '@/components/plaza-entries';
import { usePlazas } from '@/providers/plaza-provider';
import { AppButton, EmptyState } from '@/components/ui';
import { PersonGroupRecordRow } from '@/components/person-group-record-row';
import { openProfile } from '@/utils/profile-transition';
import { PlusIcon, ScanIcon } from '@/components/qr-icons';
import { SearchBar } from '@/components/search-bar';
import { Spacing } from '@/constants/theme';
import { useTheme } from '@/hooks/use-theme';
import { useActivityNotices, useApp } from '@/providers/app-provider';
import type { ActivityNotice } from '@/services/activity-notices';
import { dismissActivityNoticesByKindKey, dismissActivityNoticesForGroup } from '@/services/activity-notices';
import { isGroupChannelOnline } from '@/services/channel-online';
import { formatLanBoundLabel } from '@/services/lan-fingerprint';
import { openGroupChat } from '@/utils/chat-open';

export default function GroupsScreen() {
  const theme = useTheme();
  const { plazas, online: plazaOnline } = usePlazas();
  const hasPlazas = plazas.some((p) => p.joined);
  const db = useSQLiteContext();
  const {
    groups,
    activeIdentity,
    discoveredPeers,
    contacts,
    refresh,
    dismissNotice,
    nativeNoticeDismissed,
    lanPresenceActive,
    networkRevision,
  } = useApp();
  const activityNotices = useActivityNotices();
  const [query, setQuery] = useState('');
  const [searchActive, setSearchActive] = useState(false);
  const [onlineByGroup, setOnlineByGroup] = useState<Record<string, boolean>>({});

  // Warm the profile route while this tab is visible, so its first record tap
  // doesn't pay for mounting the Expo JS-stack destination.
  useEffect(() => {
    if (Platform.OS !== 'android') router.prefetch('/(tabs)/groups/group-profile' as Href);
    router.prefetch('/(tabs)/groups/plaza-info' as Href);
  }, []);

  const groupNotices = useMemo(
    () => activityNotices.filter((n) => n.tab === 'groups'),
    [activityNotices]
  );

  // FEAT-04: collapse multiple join requests for the same group into one banner.
  const displayGroupNotices = useMemo(() => {
    const joinByGroup = new Map<string, ActivityNotice[]>();
    const other: ActivityNotice[] = [];
    for (const n of groupNotices) {
      if (n.kind === 'group_join_incoming' && n.groupId) {
        const list = joinByGroup.get(n.groupId) ?? [];
        list.push(n);
        joinByGroup.set(n.groupId, list);
      } else {
        other.push(n);
      }
    }
    const collapsed: ActivityNotice[] = [];
    for (const [groupId, list] of joinByGroup) {
      if (list.length === 1) {
        collapsed.push(list[0]!);
        continue;
      }
      const names = list.map((n) => n.title.replace(/\s+wants to join.*$/i, '').trim());
      const head = names.slice(0, 2).join(', ');
      const more = names.length > 2 ? ` +${names.length - 2}` : '';
      const groupName =
        groups.find((g) => g.groupId === groupId)?.groupName ?? 'group';
      collapsed.push({
        ...list[0]!,
        id: `agg-join:${groupId}`,
        title: `${head}${more} want to join “${groupName}”`,
        body: `${list.length} requests · tap to approve`,
      });
    }
    return [...collapsed, ...other];
  }, [groupNotices, groups]);

  useEffect(() => {
    if (Platform.OS === 'android') return;
    let cancelled = false;
    void (async () => {
      if (!lanPresenceActive) {
        if (!cancelled) {
          const next: Record<string, boolean> = {};
          for (const g of groups) next[g.groupId] = false;
          setOnlineByGroup(next);
        }
        return;
      }
      const next: Record<string, boolean> = {};
      await Promise.all(
        groups.map(async (g) => {
          next[g.groupId] = await isGroupChannelOnline(g, {
            discoveryOn: lanPresenceActive,
          });
        })
      );
      if (!cancelled) setOnlineByGroup(next);
    })();
    return () => {
      cancelled = true;
    };
  }, [groups, lanPresenceActive, discoveredPeers, networkRevision]);

  const filtered = useMemo(() => {
    const q = query.trim().toLowerCase();
    const visible = groups;
    if (!q) return visible;
    return visible.filter((g) => {
      const hay = `${g.groupName} ${g.groupType} ${g.groupId}`.toLowerCase();
      return hay.includes(q);
    });
  }, [groups, query]);

  async function onNoticePress(notice: ActivityNotice) {
    if (notice.kind === 'group_joined' && notice.groupId) {
      const stillMember = Platform.OS === 'android' || (activeIdentity
        ? await (await import('@/db/repository')).repo.hasGroupMember(db, notice.groupId, activeIdentity.identityId)
        : false);
      if (!stillMember) {
        // Left (or never joined) — don't push a dead /group/:id route.
        await dismissNotice(notice.id);
        Alert.alert('Group unavailable', 'You are no longer a member of this group.');
        return;
      }
      // UI-06: navigate first so a slow/failed dismiss can never swallow the tap.
      openGroupChat(
        db,
        notice.groupId,
        {
          group: groups.find((g) => g.groupId === notice.groupId),
          selfId: activeIdentity?.identityId,
          lanPresenceActive,
          discoveredPeers,
          contacts,
        },
        'groups'
      );
      void dismissNotice(notice.id);
      return;
    }
    if (notice.kind === 'group_join_incoming' && notice.groupId) {
      const stillMember = Platform.OS === 'android' || (activeIdentity
        ? await (await import('@/db/repository')).repo.hasGroupMember(db, notice.groupId, activeIdentity.identityId)
        : false);
      if (!stillMember) {
        await dismissNotice(notice.id);
        Alert.alert('Group unavailable', 'You are no longer a member of this group.');
        return;
      }
      router.push({
        pathname: '/group-members',
        params: { groupId: notice.groupId },
      });
    }
  }

  async function onNoticeDismiss(notice: ActivityNotice) {
    // Aggregated FEAT-04 banner: dismiss every underlying join notice for that group.
    if (notice.id.startsWith('agg-join:') && notice.groupId) {
      if (Platform.OS === 'android') {
        // Match NativeNoticeBanner's aggregated-dismiss operation in the
        // failure fallback, using one native group-scoped write.
        await dismissActivityNoticesForGroup(db, notice.groupId);
      } else {
        for (const n of groupNotices) {
          if (n.kind === 'group_join_incoming' && n.groupId === notice.groupId && n.peerIdentityId) {
            await dismissActivityNoticesByKindKey(db, 'group_join_incoming', `${notice.groupId}:${n.peerIdentityId}`);
          }
        }
      }
      await refresh();
      return;
    }
    await dismissNotice(notice.id);
  }

  return (
    <GestureHandlerRootView style={styles.root}>
      <Stack.Screen
        options={{
          title: 'Groups',
          headerShadowVisible: false,
          headerRight: Platform.OS === 'android' ? undefined : () => (
            <View style={styles.headerRight}>
              <AppButton
                title="Scan"
                variant="ghost"
                style={{ minHeight: 36, paddingHorizontal: 8 }}
                onPress={() => router.push('/scan')}
                icon={<ScanIcon size={18} color={theme.text} />}
              />
              <Pressable
                accessibilityRole="button"
                accessibilityLabel="New group"
                hitSlop={10}
                onPress={() => router.push('/(tabs)/groups/create-group' as Href)}
                style={({ pressed }) => [styles.plusBtn, { opacity: pressed ? 0.55 : 1 }]}>
                <PlusIcon size={22} color={theme.tint} />
              </Pressable>
            </View>
          ),
        }}
      />
      {Platform.OS === 'android' ? (
        <Stack.Toolbar placement="right" tintColor={theme.tint}>
          <Stack.Toolbar.Button accessibilityLabel="Scan QR code" onPress={() => router.push('/scan')}>
            Scan
          </Stack.Toolbar.Button>
          <Stack.Toolbar.Button
            accessibilityLabel="Create group"
            onPress={() => router.push('/(tabs)/groups/create-group' as Href)}>
            ＋
          </Stack.Toolbar.Button>
        </Stack.Toolbar>
      ) : null}
      <ActivityNoticeBanner
        notices={displayGroupNotices}
        nativeTab="groups"
        collapseNativeGroupJoinRequests
        onPress={(n) => {
          void onNoticePress(n);
        }}
        onDismiss={(n) => {
          void onNoticeDismiss(n);
        }}
        onDismissed={(snapshot) => { void nativeNoticeDismissed(snapshot); }}
      />
      {Platform.OS === 'android' ? <NativeDirectoryList mode="groups" style={{ flex: 1 }}
        palette={JSON.stringify(theme)} sessionContext={JSON.stringify({ selfIdentityId: activeIdentity?.identityId ?? '',
          discoveryOn: lanPresenceActive, networkRevision, plazaOnline,
        })} onRowAction={(event) => {
          const row = event.nativeEvent;
          if (row.nativeOpened) return;
          if (row.kind === 'plaza') router.push({ pathname: '/(tabs)/groups/plaza-info', params: { plazaId: row.id, name: row.title, source: 'groups' } } as unknown as Href);
          else openProfile('group', row.id, undefined, 'groups');
        }} /> : <>
      <SearchBar
        value={query}
        onChangeText={setQuery}
        placeholder="Search groups"
        onActiveChange={setSearchActive}
      />
      <FlatList
        ListHeaderComponent={<PlazaEntries query={query} compactBrief />}
        data={searchActive && query.trim() ? filtered : groups}
        keyExtractor={(item) => item.groupId}
        style={{ backgroundColor: theme.background, flex: 1 }}
        contentInsetAdjustmentBehavior="automatic"
        // Native-stack translates the whole Groups screen during Chat push.
        // Clipping can detach/rebind a row mid-slide, which looks like a flash.
        removeClippedSubviews={false}
        contentContainerStyle={filtered.length === 0 && !hasPlazas ? styles.empty : undefined}
        ListEmptyComponent={
          hasPlazas ? null : <EmptyState
            title={query.trim() ? 'No matches' : 'No groups yet'}
            subtitle={
              query.trim()
                ? 'Try another group name or id.'
                : 'Create a LAN-bound or unbound group, then open a group to view members, invite people, or leave.'
            }
          />
        }
        renderItem={({ item }) => {
          const bound = item.groupType === 'lan_bound';
          const online = !!onlineByGroup[item.groupId];
          return (
            <PersonGroupRecordRow
              kind="group"
              title={item.groupName}
              typeLabel={bound ? formatLanBoundLabel(item.boundLanHint) : 'Open LAN group'}
              presence={online ? 'Online' : 'Offline'}
              onPress={() => openProfile('group', item.groupId, undefined, 'groups')}
            />
          );
        }}
      />
      </>}
    </GestureHandlerRootView>
  );
}

const styles = StyleSheet.create({
  root: { flex: 1 },
  empty: { flexGrow: 1, justifyContent: 'center' },
  headerRight: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 4,
    paddingRight: Spacing.two,
  },
  plusBtn: {
    minWidth: 36,
    minHeight: 36,
    alignItems: 'center',
    justifyContent: 'center',
    paddingHorizontal: 6,
  },
});
