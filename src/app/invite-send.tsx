import { AppAlert as Alert } from '@/components/app-alert';
import {Stack, router, useLocalSearchParams } from 'expo-router';
import { useMemo, useState } from 'react';
import { FlatList, Platform, StyleSheet, Text, View} from 'react-native';
import { InteractionPressable as Pressable } from '@/components/interaction-pressable';
import { useSQLiteContext } from 'expo-sqlite';

import { EmptyState } from '@/components/ui';
import { Spacing } from '@/constants/theme';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { createGroupDiscoverPayload, sendGroupText } from '@/services/groups';
import { sendTextMessage } from '@/services/messaging';
import { encodeSystemPayload, SYS } from '@/services/system-protocol';
import { NativeProfileSheet } from 'chat-thread';

/**
 * Pick a contact or another group chat, then send a visible invite-link message
 * for the source group (plan B discover payload — recipient still requests Approve).
 */
export default function InviteSendScreen() {
  const theme = useTheme();
  const db = useSQLiteContext();
  const { groupId, mode } = useLocalSearchParams<{ groupId?: string; mode?: string }>();
  const {
    groups,
    contacts,
    activeIdentity,
    instance,
    discoveredPeers,
    refresh,
  } = useApp();
  const [busyId, setBusyId] = useState<string | null>(null);

  const sourceGroup = useMemo(
    () => groups.find((g) => g.groupId === groupId) ?? null,
    [groups, groupId]
  );
  const pickMode = mode === 'group' ? 'group' : 'contact';

  const contactRows = useMemo(
    () => contacts.filter((c) => c.status === 'accepted'),
    [contacts]
  );
  const groupRows = useMemo(
    () => groups.filter((g) => g.groupId !== groupId),
    [groups, groupId]
  );

  if (Platform.OS === 'android') {
    const rows = pickMode === 'group'
      ? groupRows.map((group) => ({ key: `group:${group.groupId}`, kind: 'group', id: group.groupId, title: group.groupName, subtitle: 'Post invite in group' }))
      : contactRows.map((contact) => ({ key: `peer:${contact.identityId}`, kind: 'peer', id: contact.identityId, title: contact.remark || contact.nickname, subtitle: 'Send invite link' }));
    return <View style={{ flex: 1, backgroundColor: theme.background }}>
      <Stack.Screen options={{ headerShown: false }} />
      <NativeProfileSheet style={{ width: 0, height: 0 }} model={JSON.stringify({ visible: true, fullScreen: true, tabs: false,
        scope: `group-invite:${groupId ?? ''}:${pickMode}`, mode: 'group-invite', sourceGroupId: groupId ?? '',
        title: pickMode === 'group' ? 'Invite via group' : 'Invite contact',
        palette: theme, rows, enabled: !!sourceGroup && !!activeIdentity && !!instance })}
        onAction={({ nativeEvent }) => {
          if (nativeEvent.action === 'close') router.back();
          else if (nativeEvent.action === 'sent') void refresh().catch(() => undefined).finally(() => router.back());
        }} />
    </View>;
  }

  async function buildInviteBody(): Promise<string> {
    if (!sourceGroup || !activeIdentity) {
      throw new Error('Group or identity missing');
    }
    const discover = await createGroupDiscoverPayload({
      group: sourceGroup,
      hostIdentityId: activeIdentity.identityId,
    });
    return encodeSystemPayload(SYS.groupInviteLink, discover);
  }

  async function sendDiscoverInvite(targetType: 'peer' | 'group', targetId: string): Promise<void> {
    if (!activeIdentity || !instance) throw new Error('Identity or installation unavailable');
    const body = await buildInviteBody();
    if (targetType === 'peer') {
      await sendTextMessage({
        db,
        selfIdentityId: activeIdentity.identityId,
        selfInstallationId: instance.installationId,
        peerIdentityId: targetId,
        text: body,
        discoveredPeers,
      });
      return;
    }
    const target = groups.find((g) => g.groupId === targetId);
    if (!target) throw new Error('Target group is unavailable');
    await sendGroupText({
      db,
      group: target,
      selfIdentityId: activeIdentity.identityId,
      selfInstallationId: instance.installationId,
      currentIp: instance.currentIp,
      text: body,
      discoveredPeers,
      contacts,
    });
  }

  async function sendToContact(peerIdentityId: string, label: string) {
    if (!sourceGroup || (Platform.OS !== 'android' && (!activeIdentity || !instance))) return;
    setBusyId(peerIdentityId);
    try {
      await sendDiscoverInvite('peer', peerIdentityId);
      await refresh();
      Alert.alert('Invite sent', `Invite link for “${sourceGroup.groupName}” sent to ${label}.`);
      router.back();
    } catch (e) {
      Alert.alert('Invite failed', e instanceof Error ? e.message : 'Unknown error');
    } finally {
      setBusyId(null);
    }
  }

  async function sendToGroup(targetGroupId: string, label: string) {
    if (!sourceGroup || (Platform.OS !== 'android' && (!activeIdentity || !instance))) return;
    const target = groups.find((g) => g.groupId === targetGroupId);
    if (!target) return;
    setBusyId(targetGroupId);
    try {
      await sendDiscoverInvite('group', targetGroupId);
      await refresh();
      Alert.alert('Invite sent', `Invite link for “${sourceGroup.groupName}” posted in “${label}”.`);
      router.back();
    } catch (e) {
      Alert.alert('Invite failed', e instanceof Error ? e.message : 'Unknown error');
    } finally {
      setBusyId(null);
    }
  }

  if (!sourceGroup) {
    return (
      <View style={[styles.wrap, { backgroundColor: theme.background }]}>
        <Stack.Screen options={{ title: 'Send invite' }} />
        <EmptyState title="Group not found" subtitle="Go back and open the group again." />
      </View>
    );
  }

  return (
    <View style={[styles.wrap, { backgroundColor: theme.background }]}>
      <Stack.Screen
        options={{
          title: pickMode === 'group' ? 'Invite via group' : 'Invite contact',
        }}
      />
      <Text style={[styles.hint, { color: theme.textSecondary }]}>
        Send a join link for “{sourceGroup.groupName}”. Recipients still need Approve.
      </Text>
      {pickMode === 'contact' ? (
        <FlatList
          data={contactRows}
          keyExtractor={(item) => item.identityId}
          contentContainerStyle={contactRows.length === 0 ? styles.emptyPad : styles.listPad}
          ListEmptyComponent={
            <EmptyState title="No contacts" subtitle="Accept a friend on Discover first." />
          }
          renderItem={({ item }) => {
            const label = item.remark || item.nickname;
            const busy = busyId === item.identityId;
            return (
              <Pressable
                disabled={!!busyId}
                onPress={() => void sendToContact(item.identityId, label)}
                style={({ pressed }) => [
                  styles.row,
                  {
                    borderColor: theme.border,
                    backgroundColor: theme.backgroundElement,
                    opacity: pressed || busy ? 0.7 : 1,
                  },
                ]}>
                <Text style={[styles.rowTitle, { color: theme.text }]}>{label}</Text>
                <Text style={{ color: theme.textSecondary, fontSize: 12 }}>
                  {busy ? 'Sending…' : 'Send invite'}
                </Text>
              </Pressable>
            );
          }}
        />
      ) : (
        <FlatList
          data={groupRows}
          keyExtractor={(item) => item.groupId}
          contentContainerStyle={groupRows.length === 0 ? styles.emptyPad : styles.listPad}
          ListEmptyComponent={
            <EmptyState title="No other groups" subtitle="Create or join another group first." />
          }
          renderItem={({ item }) => {
            const busy = busyId === item.groupId;
            return (
              <Pressable
                disabled={!!busyId}
                onPress={() => void sendToGroup(item.groupId, item.groupName)}
                style={({ pressed }) => [
                  styles.row,
                  {
                    borderColor: theme.border,
                    backgroundColor: theme.backgroundElement,
                    opacity: pressed || busy ? 0.7 : 1,
                  },
                ]}>
                <Text style={[styles.rowTitle, { color: theme.text }]}>{item.groupName}</Text>
                <Text style={{ color: theme.textSecondary, fontSize: 12 }}>
                  {busy ? 'Sending…' : 'Post in chat'}
                </Text>
              </Pressable>
            );
          }}
        />
      )}
    </View>
  );
}

const styles = StyleSheet.create({
  wrap: { flex: 1 },
  hint: {
    paddingHorizontal: Spacing.three,
    paddingTop: Spacing.two,
    paddingBottom: Spacing.two,
    fontSize: 13,
    lineHeight: 18,
  },
  listPad: { padding: Spacing.three, gap: 10 },
  emptyPad: { flexGrow: 1, padding: Spacing.three },
  row: {
    borderWidth: StyleSheet.hairlineWidth,
    borderRadius: 12,
    paddingHorizontal: 14,
    paddingVertical: 14,
    marginBottom: 10,
    gap: 4,
  },
  rowTitle: { fontSize: 16, fontWeight: '600' },
});
