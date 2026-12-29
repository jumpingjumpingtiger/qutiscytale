import { AppAlert as Alert } from '@/components/app-alert';
import {Stack, useLocalSearchParams, router } from 'expo-router';
import { useCallback, useEffect, useMemo, useState } from 'react';
import { FlatList, StyleSheet, Text, View} from 'react-native';
import { InteractionPressable as Pressable } from '@/components/interaction-pressable';
import { useSQLiteContext } from 'expo-sqlite';

import { ListRow } from '@/components/list-row';
import { AppButton, EmptyState } from '@/components/ui';
import { Fonts, Spacing } from '@/constants/theme';
import { repo } from '@/db/repository';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { openGroupChat } from '@/utils/chat-open';
import { isGroupMemberOnlineForGroup } from '@/services/channel-online';
import {
  approveGroupJoinRequest,
  denyGroupJoinRequest,
} from '@/services/groups';
import {
  addDiscoveredPeer,
  upsertDiscoveredContact,
} from '@/services/messaging';
import type { GroupMember } from '@/types/models';

type JoinReq = {
  groupId: string;
  requesterIdentityId: string;
  publicKey: string;
  nickname: string;
  installationId: string;
  createdAt: number;
};

export default function GroupMembersScreen() {
  const { groupId } = useLocalSearchParams<{ groupId: string }>();
  const theme = useTheme();
  const db = useSQLiteContext();
  const {
    groups,
    discoveredPeers,
    activeIdentity,
    instance,
    contacts,
    inboxRevision,
    lanPresenceActive,
    refresh,
  } = useApp();
  const [members, setMembers] = useState<GroupMember[]>([]);
  const [joinRequests, setJoinRequests] = useState<JoinReq[]>([]);
  const [busyId, setBusyId] = useState<string | null>(null);
  const load = useCallback(async () => {
    if (!groupId) return;
    setMembers(await repo.listGroupMembers(db, groupId));
    setJoinRequests(await repo.listGroupJoinRequests(db, groupId));
  }, [db, groupId]);

  // BUG-18: reload roster on inbox activity AND when discovered peers change so
  // a newly-learned member appears without leaving/re-entering the screen.
  useEffect(() => {
    load();
  }, [load, inboxRevision, discoveredPeers]);

  const rows = useMemo(() => {
    return [...members].sort((a, b) => {
      const aSelf = a.identityId === activeIdentity?.identityId;
      const bSelf = b.identityId === activeIdentity?.identityId;
      const aOnline = aSelf || isGroupMemberOnlineForGroup(groupId!, a, discoveredPeers, contacts);
      const bOnline = bSelf || isGroupMemberOnlineForGroup(groupId!, b, discoveredPeers, contacts);
      if (aOnline !== bOnline) return aOnline ? -1 : 1;
      if (aSelf !== bSelf) return aSelf ? -1 : 1;
      return a.nickname.localeCompare(b.nickname);
    });
  }, [activeIdentity?.identityId, contacts, discoveredPeers, members]);

  async function onAddFriend(member: GroupMember) {
    if (!activeIdentity || !instance) return;
    setBusyId(member.identityId);
    try {
      const peer = discoveredPeers.find((p) => p.identityId === member.identityId);
      if (peer) {
        await addDiscoveredPeer({
          db,
          selfIdentityId: activeIdentity.identityId,
          selfPublicKey: activeIdentity.publicKey,
          selfEncPublicKey: activeIdentity.encPublicKey,
          selfNickname: activeIdentity.nickname,
          selfInstallationId: instance.installationId,
          peer,
          discoveredPeers,
        });
      } else {
        await upsertDiscoveredContact(db, {
          identityId: member.identityId,
          publicKey: member.publicKey,
          nickname: member.nickname,
          installationId: '',
        });
        const { sendFriendRequest } = await import('@/services/messaging');
        await sendFriendRequest(db, {
          identityId: member.identityId,
          selfIdentityId: activeIdentity.identityId,
          selfPublicKey: activeIdentity.publicKey,
          selfEncPublicKey: activeIdentity.encPublicKey,
          selfNickname: activeIdentity.nickname,
          selfInstallationId: instance.installationId,
          discoveredPeers,
        });
      }
      await refresh();
      Alert.alert('Request sent', `Waiting for ${member.nickname} to accept.`);
    } catch (e) {
      Alert.alert('Add failed', e instanceof Error ? e.message : 'Unknown error');
    } finally {
      setBusyId(null);
    }
  }

  return (
    <>
      <Stack.Screen options={{ title: 'Members' }} />
      <FlatList
        data={rows}
        keyExtractor={(item) => item.identityId}
        style={{ backgroundColor: theme.background }}
        contentInsetAdjustmentBehavior="automatic"
        contentContainerStyle={rows.length === 0 && joinRequests.length === 0 ? styles.empty : undefined}
        ListHeaderComponent={
          joinRequests.length === 0 ? null : (
            <View style={styles.pendingBlock}>
              <Text style={[styles.pendingTitle, { color: theme.text, fontFamily: Fonts.rounded }]}>
                Join requests
              </Text>
              {joinRequests.map((req) => (
                <ListRow
                  key={req.requesterIdentityId}
                  title={req.nickname}
                  subtitle="Wants to join (Discover)"
                  right={
                    <View style={styles.rowActions}>
                      <AppButton
                        title="Approve"
                        style={{ minHeight: 36, paddingHorizontal: 10 }}
                        disabled={!activeIdentity || !instance || busyId === req.requesterIdentityId}
                        onPress={async () => {
                          if (!activeIdentity || !instance || !groupId) return;
                          setBusyId(req.requesterIdentityId);
                          try {
                            await approveGroupJoinRequest({
                              db,
                              groupId,
                              requesterIdentityId: req.requesterIdentityId,
                              selfIdentityId: activeIdentity.identityId,
                              selfPublicKey: activeIdentity.publicKey,
                              selfNickname: activeIdentity.nickname,
                              selfInstallationId: instance.installationId,
                              discoveredPeers,
                            });
                            const { dismissActivityNoticesByKindKey } = await import(
                              '@/services/activity-notices'
                            );
                            await dismissActivityNoticesByKindKey(
                              db,
                              'group_join_incoming',
                              `${groupId}:${req.requesterIdentityId}`
                            );
                            await load();
                            await refresh();
                            // UI-20: with multiple pending joins, stay on Members so the
                            // next Approve is one tap away (replace→chat left a blank /
                            // empty Members when opening the next request).
                            const stillPending = await repo.listGroupJoinRequests(db, groupId);
                            if (stillPending.length === 0) {
                              const group = await repo.getGroup(db, groupId);
                              openGroupChat(db, groupId, {
                                group: group ?? undefined,
                                selfId: activeIdentity.identityId,
                                lanPresenceActive,
                                discoveredPeers,
                                contacts,
                              }, 'groups', true);
                            }
                          } catch (e) {
                            Alert.alert(
                              'Approve failed',
                              e instanceof Error ? e.message : 'Unknown error'
                            );
                          } finally {
                            setBusyId(null);
                          }
                        }}
                      />
                      <AppButton
                        title="Deny"
                        variant="secondary"
                        style={{ minHeight: 36, paddingHorizontal: 10 }}
                        disabled={!activeIdentity || !instance}
                        onPress={async () => {
                          if (!activeIdentity || !instance || !groupId) return;
                          await denyGroupJoinRequest({
                            db,
                            groupId,
                            requesterIdentityId: req.requesterIdentityId,
                            selfIdentityId: activeIdentity.identityId,
                            selfInstallationId: instance.installationId,
                            discoveredPeers,
                          });
                          const { dismissActivityNoticesByKindKey } = await import(
                            '@/services/activity-notices'
                          );
                          await dismissActivityNoticesByKindKey(
                            db,
                            'group_join_incoming',
                            `${groupId}:${req.requesterIdentityId}`
                          );
                          await load();
                          await refresh();
                        }}
                      />
                    </View>
                  }
                />
              ))}
            </View>
          )
        }
        ListEmptyComponent={
          joinRequests.length > 0 ? null : (
            <EmptyState
              title="No members"
              subtitle="Members appear after invite or LAN sync."
            />
          )
        }
        renderItem={({ item }) => {
          const isSelf = item.identityId === activeIdentity?.identityId;
          // Group roster identity can lag the canonical personal identity, but
          // the signing public key is stable. Never infer friendship from a
          // nickname: two people may use the same display name.
          const memberPublicKey = item.publicKey.trim().toLowerCase();
          const contact = contacts.find((c) => c.identityId === item.identityId) ??
            (memberPublicKey ? contacts.find((c) => c.publicKey.trim().toLowerCase() === memberPublicKey) : undefined);
          const isFriend = contact?.status === 'accepted';
          const pending = contact?.status === 'requested';
          const showAdd = !isSelf && !isFriend;
          const online =
            isSelf || isGroupMemberOnlineForGroup(groupId!, item, discoveredPeers, contacts);
          return (
            <ListRow
              title={isSelf ? `${item.nickname} (you)` : item.nickname}
              online={online}
              pressHighlight
              onPress={() => router.push({ pathname: '/peer-profile', params: {
                identityId: contact?.identityId ?? item.identityId,
                source: 'group-member',
                groupId: groupId!,
                memberGrantPublicKey: item.grantPublicKey,
              } })}
              right={
                showAdd ? (
                  pending ? (
                    <AppButton title="Pending" variant="ghost" disabled onPress={() => {}} style={{ minHeight: 36 }} />
                  ) : (
                    <Pressable
                      accessibilityRole="button"
                      accessibilityLabel={`Add ${item.nickname}`}
                      disabled={busyId === item.identityId}
                      onPress={() => {
                        void onAddFriend(item);
                      }}
                      hitSlop={8}
                      style={({ pressed }) => [
                        styles.addBtn,
                        {
                          opacity: pressed || busyId === item.identityId ? 0.5 : 1,
                        },
                      ]}>
                      <Text style={[styles.addLabel, { color: theme.tint, fontFamily: Fonts.rounded }]}>
                        +
                      </Text>
                    </Pressable>
                  )
                ) : null
              }
            />
          );
        }}
      />
    </>
  );
}

const styles = StyleSheet.create({
  empty: { flexGrow: 1, justifyContent: 'center' },
  addBtn: {
    minWidth: 36,
    minHeight: 36,
    borderRadius: 18,
    alignItems: 'center',
    justifyContent: 'center',
    paddingHorizontal: Spacing.two,
  },
  addLabel: {
    fontSize: 22,
    fontWeight: '700',
    lineHeight: 26,
  },
  pendingBlock: {
    paddingTop: Spacing.two,
    marginBottom: Spacing.two,
  },
  pendingTitle: {
    fontSize: 13,
    fontWeight: '600',
    paddingHorizontal: Spacing.three,
    marginBottom: Spacing.two,
  },
  rowActions: { flexDirection: 'row', gap: Spacing.two },
});
