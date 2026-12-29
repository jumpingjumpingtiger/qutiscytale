import { AppAlert as Alert } from '@/components/app-alert';
import {router, Stack, useLocalSearchParams } from 'expo-router';
import { useEffect, useMemo, useRef, useState } from 'react';
import { FlatList, StyleSheet, Text, View} from 'react-native';
import { useSQLiteContext } from 'expo-sqlite';

import { InteractionPressable as Pressable } from '@/components/interaction-pressable';
import { EmptyState } from '@/components/ui';
import { GroupNameAvatar } from '@/components/group-name-avatar';
import { IdentityAvatar } from '@/components/identity-avatar';
import { Spacing } from '@/constants/theme';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { isGroupChannelOnline, isPeerOnline } from '@/services/channel-online';
import { sendGroupText } from '@/services/groups';
import { sendTextMessage } from '@/services/messaging';
import { sendChatFileMessage, sendGroupChatFileMessage } from '@/services/chat-files';
import { createConversationId } from '@/utils/ids';
import { clearProfileForwardBatch, getProfileForwardBatch, type ProfileForwardAsset } from '@/services/profile-forward-batch';

type Recipient = { key: string; kind: 'peer' | 'group'; id: string; title: string; subtitle: string; avatar?: number | null };

export default function ShareTargetsScreen() {
  const db = useSQLiteContext();
  const theme = useTheme();
  const params = useLocalSearchParams<{ content?: string; title?: string; attachmentBatch?: string }>();
  const content = typeof params.content === 'string' ? params.content : '';
  const attachmentBatch = typeof params.attachmentBatch === 'string' ? params.attachmentBatch : '';
  const shareTitle = typeof params.title === 'string' ? params.title : 'Shared item';
  const { contacts, groups, activeIdentity, instance, discoveredPeers, lanPresenceActive, refresh } = useApp();
  const [tab, setTab] = useState<'people' | 'groups'>('people');
  const [onlineGroups, setOnlineGroups] = useState<Set<string>>(() => new Set());
  const [busyKey, setBusyKey] = useState<string | null>(null);
  const sending = useRef(false);
  // Resolve the in-memory handoff before the first target row can be tapped.
  // Deferring this to the effect made the initial press silently hit sendTo's
  // empty-payload guard on fast devices.
  const [forwardAssets] = useState<ProfileForwardAsset[]>(() =>
    attachmentBatch ? getProfileForwardBatch(attachmentBatch) ?? [] : []
  );

  useEffect(() => {
    return () => { if (attachmentBatch) clearProfileForwardBatch(attachmentBatch); };
  }, [attachmentBatch]);

  useEffect(() => {
    let cancelled = false;
    void Promise.all(groups.map(async (group) => ({
      id: group.groupId,
      online: await isGroupChannelOnline(group, { discoveryOn: lanPresenceActive }),
    }))).then((rows) => {
      if (!cancelled) setOnlineGroups(new Set(rows.filter((row) => row.online).map((row) => row.id)));
    });
    return () => { cancelled = true; };
  }, [groups, lanPresenceActive]);

  const people = useMemo<Recipient[]>(() => contacts
    .filter((contact) => contact.status === 'accepted' &&
      isPeerOnline(contact.identityId, discoveredPeers, contact.publicKey))
    .map((contact): Recipient => ({ key: `peer:${contact.identityId}`, kind: 'peer', id: contact.identityId,
      title: contact.remark || contact.nickname, subtitle: 'Online', avatar: null }))
    .sort((a, b) => a.title.localeCompare(b.title)), [contacts, discoveredPeers]);
  const groupRows = useMemo<Recipient[]>(() => groups
    .filter((group) => onlineGroups.has(group.groupId))
    .map((group): Recipient => ({ key: `group:${group.groupId}`, kind: 'group', id: group.groupId,
      title: group.groupName, subtitle: 'Online group' }))
    .sort((a, b) => a.title.localeCompare(b.title)), [groups, onlineGroups]);
  const rows = tab === 'people' ? people : groupRows;

  async function sendTo(recipient: Recipient) {
    if (sending.current) return;
    if (!activeIdentity || !instance) {
      Alert.alert('Could not share', 'Set up an active identity before forwarding.');
      return;
    }
    if (!content && !forwardAssets.length) {
      Alert.alert('Nothing to forward', 'The message or attachment is no longer available on this device.');
      return;
    }
    sending.current = true; setBusyKey(recipient.key);
    try {
      if (forwardAssets.length) {
        let sent = 0;
        const failures: string[] = [];
        for (const asset of forwardAssets) {
          try {
            const pickedAsset = { uri: asset.uri, name: asset.name, mimeType: asset.mime, size: asset.size,
              width: asset.width, height: asset.height };
            if (recipient.kind === 'peer') {
              const conversationId = await createConversationId(activeIdentity.identityId, recipient.id);
              await sendChatFileMessage({ db, selfIdentityId: activeIdentity.identityId,
                selfInstallationId: instance.installationId, peerIdentityId: recipient.id, conversationId,
                discoveredPeers, asset: pickedAsset });
            } else {
              const group = groups.find((candidate) => candidate.groupId === recipient.id);
              if (!group) throw new Error('Group is no longer available.');
              await sendGroupChatFileMessage({ db, group, selfIdentityId: activeIdentity.identityId,
                selfInstallationId: instance.installationId, currentIp: instance.currentIp, discoveredPeers,
                contacts, discoveryOn: lanPresenceActive, asset: pickedAsset });
            }
            sent += 1;
          } catch (error) {
            failures.push(`${asset.name}: ${error instanceof Error ? error.message : String(error)}`);
          }
        }
        if (!sent) throw new Error(failures[0] ?? 'No attachment was forwarded.');
        await refresh();
        Alert.alert(failures.length ? 'Partially forwarded' : 'Forwarded',
          failures.length ? `${sent} sent, ${failures.length} failed.\n${failures[0]}` : `${sent} ${sent === 1 ? 'file' : 'files'} sent to ${recipient.title}.`);
        router.back();
      } else if (recipient.kind === 'peer') {
        await sendTextMessage({ db, selfIdentityId: activeIdentity.identityId,
          selfInstallationId: instance.installationId, peerIdentityId: recipient.id, text: content, discoveredPeers });
      } else {
        const group = groups.find((candidate) => candidate.groupId === recipient.id);
        if (!group) throw new Error('Group is no longer available.');
        await sendGroupText({ db, group, selfIdentityId: activeIdentity.identityId,
          selfInstallationId: instance.installationId, currentIp: instance.currentIp, text: content,
          discoveredPeers, contacts, discoveryOn: lanPresenceActive });
      }
      if (!forwardAssets.length) {
        await refresh();
        Alert.alert('Shared', `Sent “${shareTitle}” to ${recipient.title}.`);
        router.back();
      }
    } catch (error) {
      Alert.alert('Could not share', error instanceof Error ? error.message : String(error));
    } finally { sending.current = false; setBusyKey(null); }
  }

  return <View style={[styles.screen, { backgroundColor: theme.background }]}>
    <Stack.Screen options={{ title: 'Share', presentation: 'modal' }} />
    <Text style={[styles.heading, { color: theme.text }]} numberOfLines={2}>{shareTitle}</Text>
    <View style={[styles.tabs, { backgroundColor: theme.backgroundElement }]}>
      {(['people', 'groups'] as const).map((key) => {
        const selected = tab === key;
        return <Pressable key={key} accessibilityRole="tab" accessibilityState={{ selected }}
          onPress={() => setTab(key)} style={[styles.tab, selected && { backgroundColor: theme.backgroundSelected }]}>
          <Text style={{ color: selected ? theme.text : theme.textSecondary, fontWeight: selected ? '700' : '500' }}>
            {key === 'people' ? `People · ${people.length}` : `Groups · ${groupRows.length}`}
          </Text>
        </Pressable>;
      })}
    </View>
    <FlatList data={rows} keyExtractor={(item) => item.key}
      contentContainerStyle={rows.length ? styles.list : styles.emptyList}
      ListEmptyComponent={<EmptyState title={tab === 'people' ? 'No online contacts' : 'No online groups'}
        subtitle={tab === 'people' ? 'Only online contacts can receive a private share.' : 'Only online groups you belong to can receive a share.'} />}
      renderItem={({ item }) => {
        const busy = busyKey === item.key;
        return <Pressable accessibilityRole="button" disabled={!!busyKey} onPress={() => void sendTo(item)}
          style={({ pressed }) => [styles.row, { backgroundColor: theme.backgroundRecord, opacity: pressed || busy ? 0.65 : 1 }]}>
          {item.kind === 'peer' ? <IdentityAvatar size={44} avatarId={item.avatar} /> : <GroupNameAvatar size={44} name={item.title} />}
          <View style={styles.rowText}>
            <Text numberOfLines={1} style={[styles.rowTitle, { color: theme.text }]}>{item.title}</Text>
            <Text numberOfLines={1} style={{ color: theme.online, fontSize: 13 }}>{busy ? 'Sending…' : item.subtitle}</Text>
          </View>
          <Text style={{ color: theme.tint, fontWeight: '700' }}>{busy ? '…' : 'Send'}</Text>
        </Pressable>;
      }} />
  </View>;
}

const styles = StyleSheet.create({
  screen: { flex: 1, paddingTop: Spacing.two },
  heading: { fontSize: 16, fontWeight: '700', paddingHorizontal: Spacing.four, paddingBottom: Spacing.two },
  tabs: { flexDirection: 'row', marginHorizontal: Spacing.three, borderRadius: 12, padding: 3 },
  tab: { flex: 1, alignItems: 'center', justifyContent: 'center', borderRadius: 9, minHeight: 40 },
  list: { padding: Spacing.three, gap: Spacing.two },
  emptyList: { flexGrow: 1, justifyContent: 'center', padding: Spacing.four },
  row: { minHeight: 68, borderRadius: 14, flexDirection: 'row', alignItems: 'center', gap: Spacing.two, paddingHorizontal: Spacing.three },
  rowText: { flex: 1, gap: 3 },
  rowTitle: { fontSize: 16, fontWeight: '600' },
});
