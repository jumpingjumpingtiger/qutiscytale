import { AppAlert as Alert } from '@/components/app-alert';
import {useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { FlatList, Modal, Platform, StyleSheet, Text, TextInput, View, useWindowDimensions} from 'react-native';
import Animated, { Easing, runOnJS, useAnimatedStyle, useReducedMotion, useSharedValue, withTiming } from 'react-native-reanimated';
import { useSQLiteContext } from 'expo-sqlite';

import { InteractionPressable as Pressable } from '@/components/interaction-pressable';
import { GroupNameAvatar } from '@/components/group-name-avatar';
import { IdentityAvatar } from '@/components/identity-avatar';
import { CloseIcon, SearchIcon } from '@/components/qr-icons';
import { EmptyState } from '@/components/ui';
import { Spacing } from '@/constants/theme';
import { profileSheetLayout } from '@/constants/profile-sheet-layout';
import { useTheme } from '@/hooks/use-theme';
import { useBottomSafePadding } from '@/hooks/use-bottom-safe-padding';
import { useApp } from '@/providers/app-provider';
import { isGroupChannelOnline, isPeerOnline } from '@/services/channel-online';
import { sendGroupText } from '@/services/groups';
import { sendTextMessage } from '@/services/messaging';
import ChatThreadModule, { NativeProfileSheet } from 'chat-thread';

type Recipient = { key: string; kind: 'peer' | 'group'; id: string; title: string };

type ProfileShareProps = {
  visible: boolean;
  title: string;
  content: string;
  onClose: () => void;
};

export function ProfileShareSheet(props: ProfileShareProps) {
  return Platform.OS === 'android' ? <AndroidProfileShareSheet {...props} /> : <LegacyProfileShareSheet {...props} />;
}

function AndroidProfileShareSheet({ visible, title, content, onClose }: ProfileShareProps) {
  const theme = useTheme();
  const { activeIdentity, refresh } = useApp();
  return <NativeProfileSheet style={{ width: 0, height: 0 }}
    model={JSON.stringify({
      visible, scope: `${activeIdentity?.identityId ?? ''}:${content}`, title: `Share · ${title}`,
      ownerId: activeIdentity?.identityId ?? '', palette: theme, nativeRecipients: true,
      nativeTextSend: true, content, enabled: !!activeIdentity && !!content,
    })}
    onAction={({ nativeEvent }) => {
      if (nativeEvent.action === 'close') onClose();
      else if (nativeEvent.action === 'sent') {
        onClose();
        void refresh().catch(error => Alert.alert('Could not refresh chats', String(error)));
      }
    }} />;
}

function LegacyProfileShareSheet({ visible, title, content, onClose }: ProfileShareProps) {
  const db = useSQLiteContext();
  const theme = useTheme();
  const bottomPadding = useBottomSafePadding(Spacing.two);
  const { height } = useWindowDimensions();
  const reducedMotion = useReducedMotion();
  const { contacts, groups, activeIdentity, instance, discoveredPeers, lanPresenceActive, refresh } = useApp();
  const [query, setQuery] = useState('');
  const [onlineGroups, setOnlineGroups] = useState<Set<string>>(() => new Set());
  const [busyKey, setBusyKey] = useState<string | null>(null);
  const sending = useRef(false);
  const [mounted, setMounted] = useState(visible);
  const progress = useSharedValue(0);
  const finishDismiss = useCallback(() => { setMounted(false); setQuery(''); }, []);

  useEffect(() => {
    progress.value = withTiming(visible ? 1 : 0, {
      duration: reducedMotion ? 0 : visible ? 260 : 190,
      easing: Easing.out(Easing.cubic),
    }, (finished) => { if (finished && !visible) runOnJS(finishDismiss)(); });
  }, [visible, progress, reducedMotion, finishDismiss]);

  useEffect(() => {
    if (!visible) return;
    let cancelled = false;
    void Promise.all(groups.map(async (group) => ({
      id: group.groupId,
      online: await isGroupChannelOnline(group, { discoveryOn: lanPresenceActive }),
    }))).then((rows) => {
      if (!cancelled) setOnlineGroups(new Set(rows.filter((row) => row.online).map((row) => row.id)));
    });
    return () => { cancelled = true; };
  }, [visible, groups, lanPresenceActive]);

  const people = useMemo<Recipient[]>(() => contacts
    .filter((contact) => contact.status === 'accepted' && isPeerOnline(contact.identityId, discoveredPeers, contact.publicKey))
    .map((contact): Recipient => ({ key: `peer:${contact.identityId}`, kind: 'peer', id: contact.identityId, title: contact.remark || contact.nickname }))
    .sort((a, b) => a.title.localeCompare(b.title)), [contacts, discoveredPeers]);
  const groupRows = useMemo<Recipient[]>(() => groups
    .filter((group) => onlineGroups.has(group.groupId))
    .map((group): Recipient => ({ key: `group:${group.groupId}`, kind: 'group', id: group.groupId, title: group.groupName }))
    .sort((a, b) => a.title.localeCompare(b.title)), [groups, onlineGroups]);
  const allRows = useMemo(() => [...people, ...groupRows].sort((a, b) => a.title.localeCompare(b.title)), [people, groupRows]);
  const rows = useMemo(() => {
    const needle = query.trim().toLocaleLowerCase();
    return needle ? allRows.filter((item) => item.title.toLocaleLowerCase().includes(needle)) : allRows;
  }, [allRows, query]);
  const sheetStyle = useAnimatedStyle(() => ({ transform: [{ translateY: (1 - progress.value) * Math.min(height, 760) }] }));
  const backdropStyle = useAnimatedStyle(() => ({ opacity: progress.value * 0.42 }));

  async function sendTo(recipient: Recipient) {
    if (!content || sending.current || (Platform.OS !== 'android' && (!activeIdentity || !instance))) return;
    sending.current = true;
    setBusyKey(recipient.key);
    try {
      if (recipient.kind === 'peer') {
        if (Platform.OS === 'android' && ChatThreadModule.sendP2pTextFromNativeSession) {
          const selfId = activeIdentity?.identityId;
          if (!selfId) throw new Error('Active identity is not ready.');
          const pair = [selfId, recipient.id].sort();
          await ChatThreadModule.sendP2pTextFromNativeSession(`p2p:${pair[0]}:${pair[1]}`, content, null);
        } else {
          if (!activeIdentity || !instance) throw new Error('Identity or installation unavailable');
          await sendTextMessage({ db, selfIdentityId: activeIdentity.identityId, selfInstallationId: instance.installationId,
            peerIdentityId: recipient.id, text: content, discoveredPeers });
        }
      } else {
        if (Platform.OS === 'android' && ChatThreadModule.sendGroupTextFromNativeSession) {
          await ChatThreadModule.sendGroupTextFromNativeSession(`group:${recipient.id}`, content, null);
        } else {
          if (!activeIdentity || !instance) throw new Error('Identity or installation unavailable');
          const group = groups.find((candidate) => candidate.groupId === recipient.id);
          if (!group) throw new Error('Group is no longer available.');
          await sendGroupText({ db, group, selfIdentityId: activeIdentity.identityId,
            selfInstallationId: instance.installationId, currentIp: instance.currentIp, text: content,
            discoveredPeers, contacts, discoveryOn: lanPresenceActive });
        }
      }
      await refresh();
      onClose();
      Alert.alert('Shared', `Sent “${title}” to ${recipient.title}.`);
    } catch (error) {
      Alert.alert('Could not share', error instanceof Error ? error.message : String(error));
    } finally { sending.current = false; setBusyKey(null); }
  }

  if (Platform.OS === 'android') return <NativeProfileSheet style={{ width: 0, height: 0 }}
    model={JSON.stringify({ visible, scope: `${activeIdentity?.identityId ?? ''}:${content}`, title: `Share · ${title}`, palette: theme, rows: allRows, busyKey: busyKey ?? '', enabled: !!activeIdentity && !!instance && !!content })}
    onAction={({ nativeEvent }) => {
      if (nativeEvent.action === 'close') onClose();
      else if (nativeEvent.action === 'send') { const recipient = allRows.find((row) => row.key === nativeEvent.key); if (recipient) void sendTo(recipient); }
    }} />;

  if (!mounted && !visible) return null;

  // Keep the Android system-bar inset owned by the profile screen while the
  // sheet moves. A translucent Modal swaps the window inset during dismissal,
  // which can briefly repaint the underlying profile title at the top edge.
  return <Modal visible={mounted || visible} onShow={() => setMounted(true)} transparent animationType="none" statusBarTranslucent={false} onRequestClose={onClose}>
    <View style={styles.modalRoot}>
      <Animated.View pointerEvents="none" style={[styles.backdrop, backdropStyle]} />
      <Pressable accessibilityRole="button" accessibilityLabel="Close share panel" onPress={onClose} style={StyleSheet.absoluteFill} />
      <Animated.View style={[styles.sheet, { backgroundColor: theme.background, paddingBottom: bottomPadding }, sheetStyle]}>
        <View style={styles.grabber} />
        <View style={styles.header}>
          <View style={styles.headingBlock}>
            <Text style={[styles.heading, { color: theme.text }]}>Share</Text>
            <Text numberOfLines={1} style={[styles.subtitle, { color: theme.textSecondary }]}>{title}</Text>
          </View>
          <Pressable accessibilityRole="button" accessibilityLabel="Close" onPress={onClose} style={[styles.close, { backgroundColor: theme.backgroundElement }]}>
            <CloseIcon size={18} color={theme.textSecondary} />
          </Pressable>
        </View>
        <View style={[styles.search, { backgroundColor: theme.backgroundElement }]}>
          <SearchIcon size={17} color={theme.textSecondary} />
          <TextInput value={query} onChangeText={setQuery} placeholder="Search people and groups"
            placeholderTextColor={theme.textSecondary} returnKeyType="search" style={[styles.searchInput, { color: theme.text }]} />
          {!!query && <Pressable accessibilityRole="button" accessibilityLabel="Clear search" onPress={() => setQuery('')}>
            <CloseIcon size={16} color={theme.textSecondary} />
          </Pressable>}
        </View>
        <FlatList style={styles.flatList} data={rows} keyExtractor={(item) => item.key} keyboardShouldPersistTaps="handled"
          contentContainerStyle={rows.length ? styles.list : styles.emptyList}
          ListEmptyComponent={<EmptyState title={query ? 'No matches' : 'No online recipients'}
            subtitle={query ? 'Try another name.' : 'Online contacts and groups can receive a share.'} />}
          renderItem={({ item }) => {
            const busy = busyKey === item.key;
            return <Pressable accessibilityRole="button" disabled={!!busyKey} onPress={() => void sendTo(item)}
              style={({ pressed }) => [styles.row, { backgroundColor: theme.backgroundRecord, opacity: pressed || busy ? 0.65 : 1 }]}>
              {item.kind === 'peer' ? <IdentityAvatar size={44} /> : <GroupNameAvatar size={44} name={item.title} />}
              <View style={styles.rowText}>
                <Text numberOfLines={1} style={[styles.rowTitle, { color: theme.text }]}>{item.title}</Text>
                <Text style={{ color: theme.online, fontSize: 13 }}>{busy ? 'Sending…' : item.kind === 'peer' ? 'Online' : 'Online group'}</Text>
              </View>
              <View style={[styles.sendButton, { backgroundColor: busy ? theme.backgroundSelected : theme.tint }]}>
                <Text style={{ color: busy ? theme.textSecondary : theme.textOnAccent, fontWeight: '700' }}>
                  {busy ? 'Sending…' : 'Send'}
                </Text>
              </View>
            </Pressable>;
          }} />
      </Animated.View>
    </View>
  </Modal>;
}

const styles = StyleSheet.create({
  modalRoot: { flex: 1, justifyContent: 'flex-end' },
  backdrop: { position: 'absolute', top: 0, right: 0, bottom: 0, left: 0, backgroundColor: '#000' },
  sheet: { ...profileSheetLayout, borderTopLeftRadius: 24, borderTopRightRadius: 24, overflow: 'hidden', paddingTop: 10 },
  grabber: { alignSelf: 'center', width: 38, height: 4, borderRadius: 3, backgroundColor: '#8A929C', opacity: 0.48, marginBottom: 12 },
  header: { flexDirection: 'row', alignItems: 'center', paddingHorizontal: Spacing.four, paddingBottom: Spacing.three, gap: Spacing.two },
  headingBlock: { flex: 1, gap: 3 }, heading: { fontSize: 20, fontWeight: '700' }, subtitle: { fontSize: 13 },
  close: { width: 36, height: 36, borderRadius: 18, alignItems: 'center', justifyContent: 'center' },
  search: { height: 46, marginHorizontal: Spacing.three, borderRadius: 13, paddingHorizontal: Spacing.three, flexDirection: 'row', alignItems: 'center', gap: Spacing.two },
  searchInput: { flex: 1, fontSize: 15, paddingVertical: 0 },
  flatList: { flex: 1 }, list: { padding: Spacing.three, gap: Spacing.two }, emptyList: { flexGrow: 1, justifyContent: 'center', padding: Spacing.four },
  row: { minHeight: 68, borderRadius: 14, flexDirection: 'row', alignItems: 'center', gap: Spacing.two, paddingHorizontal: Spacing.three },
  sendButton: { minWidth: 66, minHeight: 34, alignItems: 'center', justifyContent: 'center', borderRadius: 17, paddingHorizontal: 12 },
  rowText: { flex: 1, gap: 3 }, rowTitle: { fontSize: 16, fontWeight: '600' },
});
