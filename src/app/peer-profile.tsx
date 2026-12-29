import { AppAlert as Alert } from '@/components/app-alert';
import {router, Stack, useLocalSearchParams } from 'expo-router';
import { useEffect, useMemo, useState } from 'react';
import { StyleSheet, Text, View} from 'react-native';
import { InteractionPressable as Pressable } from '@/components/interaction-pressable';
import * as Clipboard from 'expo-clipboard';
import { useSQLiteContext } from 'expo-sqlite';

import { ProfileTransitionFrame, ProfileTransitionPhase } from '@/components/profile-transition-frame';
import { ProfileShareSheet } from '@/components/profile-share-sheet';
import { ProfileSearchSheet } from '@/components/profile-search-sheet';
import { useProfileSheet } from '@/hooks/use-profile-sheet';
import { AppButton } from '@/components/ui';
import { GroupNameAvatar } from '@/components/group-name-avatar';
import { ProfileActionRow, ProfileGlyph, ProfileInfoCard, ProfileInfoRow, ProfileSectionTitle, ProfileTabPanel, ProfileTabs } from '@/components/profile-layout';
import { ProfileAttachments, type ProfileAttachment } from '@/components/profile-attachments';
import { DEFAULT_AVATAR_ID, normalizeAvatarId } from '@/constants/avatars';
import { Fonts, Spacing } from '@/constants/theme';
import { useBottomSafePadding } from '@/hooks/use-bottom-safe-padding';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { repo } from '@/db/repository';
import { dismissActivityNoticesByKindKey } from '@/services/activity-notices';
import { isPeerOnline } from '@/services/channel-online';
import { deleteContact, acceptFriend, addDiscoveredPeer, rejectFriend, sendFriendRequest } from '@/services/messaging';
import { FRIEND_REQUEST_TTL_MS } from '@/services/friend-request-ttl';
import { shortShaId } from '@/utils/crypto';
import { createConversationId } from '@/utils/ids';
import { openP2pChat, preloadGroupChat, preloadP2pChat, touchWarmP2pSession } from '@/utils/chat-open';
import { CheckIcon, CloseIcon, CopyIcon, PersonIcon, QrCodeIcon } from '@/components/qr-icons';
import { openGroupChat } from '@/utils/chat-open';
import { profileRoutePath } from '@/utils/profile-transition';
import { parseChatFileDescriptor, getChatFileProgress } from '@/services/chat-files';
import { blockChatTarget, isChatTargetBlocked, unblockChatTarget } from '@/services/chat-blocks';
import { SYS, encodeSystemPayload } from '@/services/system-protocol';
import type { Message } from '@/types/models';

export default function PeerProfileScreen() {
  return <PeerProfileScreenRn />;
}

function PeerProfileScreenRn() {
  const theme = useTheme();
  const bottomInset = useBottomSafePadding(Spacing.four);
  const { identityId: rawId, transitionId, source: rawSource, tabSource: rawTabSource } = useLocalSearchParams<{ identityId?: string; transitionId?: string; source?: string; tabSource?: string }>();
  const identityId = typeof rawId === 'string' ? rawId : '';
  const source = typeof rawSource === 'string' ? rawSource : 'chat';
  const profileSource = source === 'group-member' &&
    (rawTabSource === 'groups' || rawTabSource === 'contacts' || rawTabSource === 'discover')
    ? rawTabSource
    : source;
  const { contacts, groups, groupMembers, discoveredPeers, discoveredGroups, activeIdentity, instance, lanPresenceActive, refresh } = useApp();
  const db = useSQLiteContext();
  const [busy, setBusy] = useState(false);
  const [showEndpoint, setShowEndpoint] = useState(false);
  const [now, setNow] = useState(() => Date.now());
  const [requestAt, setRequestAt] = useState<number | null>(null);
  const [activeTab, setActiveTab] = useState('groups');
  const [recentMessages, setRecentMessages] = useState<Message[]>([]);
  const [transferUris, setTransferUris] = useState<Record<string, string | null>>({});
  const [blocked, setBlocked] = useState(false);
  const { shareVisible, searchVisible, openShare, openSearch, close: closeProfileSheet } = useProfileSheet();
  const [shareContent, setShareContent] = useState('');
  useEffect(() => {
    const timer = setInterval(() => setNow(Date.now()), 15_000);
    return () => clearInterval(timer);
  }, []);

  const contact = useMemo(() => contacts.find((c) => c.identityId === identityId), [contacts, identityId]);
  const peer = discoveredPeers.find((p) => p.identityId === identityId) ?? null;
  useEffect(() => {
    let cancelled = false;
    void isChatTargetBlocked(db, activeIdentity?.identityId ?? '', 'peer', identityId)
      .then((value) => { if (!cancelled) setBlocked(value); })
      .catch(() => { if (!cancelled) setBlocked(false); });
    return () => { cancelled = true; };
  }, [activeIdentity?.identityId, db, identityId]);
  useEffect(() => {
    let cancelled = false;
    void repo.getPendingLanActionCreatedAt(db, 'friend_request', identityId, false)
      .then((createdAt) => { if (!cancelled) setRequestAt(contact?.status === 'requested' ? createdAt : null); });
    return () => { cancelled = true; };
  }, [contact?.status, db, identityId]);
  const isSelf = identityId === activeIdentity?.identityId;
  const nickname = contact?.remark || contact?.nickname || peer?.nickname || (isSelf ? activeIdentity?.nickname : '') || identityId.slice(0, 8) || 'Unknown';
  const shortId = identityId ? shortShaId(identityId) : '—';
  const online = lanPresenceActive && isPeerOnline(identityId, discoveredPeers, contact?.publicKey);
  const peerPublicKey = contact?.publicKey || peer?.publicKey || '';
  const canChat = contact?.status === 'accepted' && !!activeIdentity && !isSelf;
  const requestedAt = requestAt ?? contact?.updatedAt ?? 0;
  const requestExpired = contact?.status === 'requested' && now - requestedAt > FRIEND_REQUEST_TTL_MS;
  const profileAvatarId = isSelf ? normalizeAvatarId(activeIdentity?.avatarId) : DEFAULT_AVATAR_ID;
  const sharedGroupIds = useMemo(() => {
    if (!identityId || !activeIdentity?.identityId || identityId === activeIdentity.identityId) return [];
    const self = groupMembers.filter((member) => member.identityId === activeIdentity.identityId ||
      (!!activeIdentity.publicKey && member.publicKey.toLowerCase() === activeIdentity.publicKey.toLowerCase()));
    const selfGroupIds = new Set(self.map((member) => member.groupId));
    const shared = groupMembers.filter((member) => (member.identityId === identityId ||
      (!!peerPublicKey && member.publicKey.toLowerCase() === peerPublicKey.toLowerCase())) && selfGroupIds.has(member.groupId));
    return [...new Set(shared.map((member) => member.groupId))];
  }, [activeIdentity, groupMembers, identityId, peerPublicKey]);
  const sharedGroups = useMemo(() => groups.filter((entry) => sharedGroupIds.includes(entry.groupId)), [groups, sharedGroupIds]);
  const reportedGroups = useMemo(() => {
    if (contact?.status !== 'accepted') return [];
    const seen = new Set(sharedGroupIds);
    return discoveredGroups
      .filter((entry) => entry.hostIdentityId === identityId && !seen.has(entry.groupId))
      .map((entry) => ({ ...entry, joinedAt: entry.discoveredAt, createdAt: entry.discoveredAt, groupRootPublicKey: '', boundLanHint: null }));
  }, [contact?.status, discoveredGroups, identityId, sharedGroupIds]);

  useEffect(() => {
    let cancelled = false;
    if (!canChat || !activeIdentity) { setRecentMessages([]); setTransferUris({}); return () => { cancelled = true; }; }
    void (async () => {
      try {
        const conversationId = await createConversationId(activeIdentity.identityId, identityId);
        const rows = await repo.listRecentMessagesForConversation(db, conversationId, 200);
        if (cancelled) return;
        const inbound = rows.filter((message) => !message.isOutgoing && message.senderIdentityId === identityId);
        setRecentMessages(inbound);
        const transfers = await repo.listFileTransfersByMessages(db, inbound.filter((message) => message.messageType === 'file').map((message) => message.messageId));
        if (!cancelled) setTransferUris(Object.fromEntries(transfers.map((transfer) => [transfer.messageId, transfer.localUri])));
      } catch { if (!cancelled) setRecentMessages([]); }
    })();
    return () => { cancelled = true; };
  }, [activeIdentity, canChat, db, identityId]);

  const attachments = useMemo<ProfileAttachment[]>(() => recentMessages.flatMap((message) => {
    if (message.messageType !== 'file') return [];
    const descriptor = parseChatFileDescriptor(message.plaintext);
    if (!descriptor) return [];
    return [{ messageId: message.messageId, fileId: descriptor.fileId, name: descriptor.fileName, mime: descriptor.mime,
      uri: getChatFileProgress(descriptor.fileId)?.localUri ?? transferUris[message.messageId] ?? null, createdAt: message.createdAt,
      size: descriptor.fileSize, width: descriptor.w, height: descriptor.h }];
  }).sort((a, b) => b.createdAt - a.createdAt), [recentMessages, transferUris]);
  const photos = useMemo(() => attachments.filter((item) => item.mime.startsWith('image/')), [attachments]);
  const media = useMemo(() => attachments.filter((item) => item.mime.startsWith('image/') || item.mime.startsWith('video/')), [attachments]);
  const files = useMemo(() => attachments.filter((item) => !item.mime.startsWith('image/') && !item.mime.startsWith('video/')), [attachments]);

  async function run(action: () => Promise<void>) {
    setBusy(true);
    try { await action(); } catch (error) { Alert.alert('Action failed', error instanceof Error ? error.message : String(error)); }
    finally { setBusy(false); }
  }

  async function addOrResend() {
    if (!activeIdentity || !instance) return;
    if (peer) {
      await addDiscoveredPeer({ db, selfIdentityId: activeIdentity.identityId, selfPublicKey: activeIdentity.publicKey,
        selfEncPublicKey: activeIdentity.encPublicKey, selfNickname: activeIdentity.nickname,
        selfInstallationId: instance.installationId, peer, discoveredPeers });
    } else {
      await sendFriendRequest(db, { identityId, selfIdentityId: activeIdentity.identityId,
        selfPublicKey: activeIdentity.publicKey, selfEncPublicKey: activeIdentity.encPublicKey,
        selfNickname: activeIdentity.nickname, selfInstallationId: instance.installationId, discoveredPeers });
    }
    await refresh();
  }

  async function accept() {
    if (!activeIdentity || !instance) return;
    await acceptFriend(db, { identityId, selfIdentityId: activeIdentity.identityId,
      selfPublicKey: activeIdentity.publicKey, selfEncPublicKey: activeIdentity.encPublicKey,
      selfNickname: activeIdentity.nickname, selfInstallationId: instance.installationId, discoveredPeers });
    await dismissActivityNoticesByKindKey(db, 'friend_incoming', identityId);
    await refresh();
  }

  function confirmDelete() {
    Alert.alert('Delete contact', `Remove “${nickname}” from contacts?`, [
      { text: 'Cancel', style: 'cancel' },
      { text: 'Delete', style: 'destructive', onPress: () => void run(async () => {
        await deleteContact(db, identityId, instance ? { selfInstallationId: instance.installationId, discoveredPeers,
          selfIdentityId: activeIdentity?.identityId } : undefined);
        await refresh();
        router.back();
      }) },
    ]);
  }

  function toggleBlock() {
    if (!activeIdentity || !identityId) return;
    const nextBlocked = !blocked;
    const perform = () => void run(async () => {
      if (nextBlocked) await blockChatTarget({ db, ownerId: activeIdentity.identityId, type: 'peer', targetId: identityId });
      else await unblockChatTarget({ db, ownerId: activeIdentity.identityId, type: 'peer', targetId: identityId });
      setBlocked(nextBlocked);
      await refresh();
    });
    Alert.alert(nextBlocked ? 'Block contact?' : 'Unblock contact?', nextBlocked
      ? `Messages from ${nickname} will be hidden and private messaging will be disabled on this device.`
      : `Allow messages from ${nickname} again?`, [
      { text: 'Cancel', style: 'cancel' },
      { text: nextBlocked ? 'Block' : 'Unblock', style: nextBlocked ? 'destructive' : 'default', onPress: perform },
    ]);
  }

  return <>
    <ProfileShareSheet visible={shareVisible} title={nickname} content={shareContent} onClose={closeProfileSheet} />
    <ProfileSearchSheet visible={searchVisible} scope="peer" targetId={identityId} title={nickname} onClose={closeProfileSheet} />
    <Stack.Screen options={{ title: isSelf ? 'My profile' : 'Profile', headerShadowVisible: false,
      headerStyle: { backgroundColor: theme.background } }} />
    <ProfileTransitionFrame transitionId={transitionId} avatarId={profileAvatarId} title="Profile"
      contentStyle={[styles.content, { paddingBottom: bottomInset }]}>
      <Text selectable numberOfLines={2} style={[styles.name, { color: theme.text, fontFamily: Fonts.rounded }]}>{nickname}</Text>
      <View style={[styles.presencePill, { backgroundColor: (isSelf || online) ? theme.tintMuted : theme.backgroundSelected }]}>
        <View style={[styles.presenceDot, { backgroundColor: (isSelf || online) ? theme.tint : theme.textSecondary }]} />
        <Text style={{ color: (isSelf || online) ? theme.tint : theme.textSecondary, fontSize: 12, fontWeight: '700' }}>
          {isSelf ? 'THIS DEVICE' : online ? 'ONLINE' : 'OFFLINE'}
        </Text>
      </View>

      <ProfileTransitionPhase start={0.16} end={0.58}>{!isSelf ? <ProfileActionRow items={[
        { key: 'message', label: 'Message', icon: 'message', disabled: !canChat || blocked, onPress: () => void (async () => {
          const conversationId = await createConversationId(activeIdentity!.identityId, identityId);
          await openP2pChat(db, conversationId, { from: source === 'contacts' ? 'contacts' : 'chats' });
        })(), onPressIn: () => {
          if (!canChat || blocked || !activeIdentity) return;
          void createConversationId(activeIdentity.identityId, identityId).then((conversationId) => {
            preloadP2pChat(conversationId, { from: source === 'contacts' ? 'contacts' : 'chats' });
            touchWarmP2pSession(db, conversationId);
          });
        } },
        { key: 'block', label: blocked ? 'Unblock' : 'Block', icon: 'block', destructive: !blocked, disabled: busy || !activeIdentity, onPress: toggleBlock },
        { key: 'search', label: 'Search', icon: 'search', disabled: !canChat && sharedGroupIds.length === 0, onPress: openSearch },
        { key: 'share', label: 'Share', icon: 'share', disabled: !peer && !contact, onPress: () => {
          const publicKey = contact?.publicKey || peer?.publicKey;
          if (!publicKey) return;
          const content = encodeSystemPayload(SYS.profileShareLink, { kind: 'identity', identityId, publicKey,
            encPublicKey: contact?.encPublicKey, nickname });
          setShareContent(content);
          openShare();
        } },
        { key: 'delete', label: 'Delete', icon: 'delete', destructive: true, disabled: !contact || busy, onPress: confirmDelete },
      ]} /> : null}</ProfileTransitionPhase>

      <ProfileTransitionPhase start={0.32} end={0.88}><ProfileInfoCard>
        <ProfileInfoRow label="Identity ID">
          <View style={styles.idTools}>
            <Text selectable numberOfLines={1} style={[styles.idValue, { color: theme.text, fontFamily: Fonts.mono }]}>{shortId}</Text>
            <Pressable accessibilityRole="button" accessibilityLabel="Copy identity ID" onPress={() => void Clipboard.setStringAsync(identityId)} hitSlop={8} style={styles.iconButton}>
              <CopyIcon size={18} color={theme.tint} />
            </Pressable>
            <Pressable accessibilityRole="button" accessibilityLabel="Show identity QR" onPress={() => router.push({ pathname: '/identity-qr', params: { identityId } })} hitSlop={8}>
              <QrCodeIcon size={21} color={theme.tint} />
            </Pressable>
          </View>
        </ProfileInfoRow>
        <ProfileInfoRow label="Nickname"><Text numberOfLines={1} style={[styles.fact, { color: theme.text }]}>{contact?.nickname || peer?.nickname || nickname}</Text></ProfileInfoRow>
        <ProfileInfoRow label="Relationship"><Text style={[styles.fact, { color: theme.textSecondary }]}>{isSelf ? 'You' : contact?.status ?? 'Not added'}</Text></ProfileInfoRow>
        {source === 'discover' && peer ? <View style={styles.endpointBlock}>
          <Pressable accessibilityRole="button" accessibilityState={{ expanded: showEndpoint }} onPress={() => setShowEndpoint((value) => !value)} style={styles.endpointToggle}>
            <Text style={[styles.label, { color: theme.textSecondary }]}>UDP endpoint</Text>
            <Text style={{ color: theme.tint }}>{showEndpoint ? 'Hide' : 'Show'}</Text>
          </Pressable>
          {showEndpoint ? <>
            <EndpointField label="IP" value={peer.host} />
            <EndpointField label="Port" value={String(peer.port || '—')} />
            <EndpointField label="QUIC port" value={String(peer.quicPort || '—')} />
          </> : null}
        </View> : null}
      </ProfileInfoCard></ProfileTransitionPhase>

      {!isSelf && contact?.status === 'incoming' ? <View style={[styles.actionCard, { backgroundColor: theme.backgroundElement, borderColor: theme.border }]}>
        <Text style={[styles.label, { color: theme.textSecondary }]}>FRIEND REQUEST</Text>
        <Text style={[styles.hint, { color: theme.textSecondary }]}>Accept to add this person to your contacts and start a private chat.</Text>
        <AppButton title="Accept request" icon={<CheckIcon size={18} color={theme.textOnAccent} />} disabled={busy || !activeIdentity || !instance} onPress={() => void run(accept)} />
        <AppButton title="Reject request" variant="secondary" icon={<CloseIcon size={18} color={theme.text} />} disabled={busy || !activeIdentity || !instance} onPress={() => void run(async () => {
          await rejectFriend(db, { identityId, selfIdentityId: activeIdentity!.identityId, selfInstallationId: instance!.installationId, discoveredPeers });
          await dismissActivityNoticesByKindKey(db, 'friend_incoming', identityId);
          await refresh();
        })} />
      </View> : null}
      {!isSelf && (contact?.status === 'discovered' || contact?.status === 'rejected' || !contact || requestExpired) ?
        <AppButton title={contact?.status === 'requested' ? 'Resend request' : 'Add contact'} icon={<PersonIcon size={18} color={theme.textOnAccent} />} disabled={busy || !activeIdentity || !instance} onPress={() => void run(addOrResend)} /> : null}
      {!isSelf && contact?.status === 'requested' && !requestExpired ? <View style={[styles.note, { backgroundColor: theme.backgroundElement }]}>
        <Text style={[styles.noteTitle, { color: theme.text }]}>Request pending</Text>
        <Text style={[styles.hint, { color: theme.textSecondary }]}>A message will be available once the request is accepted.</Text>
      </View> : null}

      <ProfileSectionTitle>Content</ProfileSectionTitle>
      <ProfileTabs tabs={[{ key: 'groups', label: 'Groups' }, { key: 'photos', label: 'Photos' }, { key: 'media', label: 'Media' }, { key: 'files', label: 'Files' }]} value={activeTab} onChange={setActiveTab} />
      <ProfileTabPanel active={activeTab === 'groups'}>
        {(sharedGroups.length + reportedGroups.length) ? [...sharedGroups, ...reportedGroups].map((sharedGroup) => {
          const joinedGroup = groups.find((entry) => entry.groupId === sharedGroup.groupId);
          return <Pressable key={sharedGroup.groupId}
            accessibilityRole="button" onPressIn={() => {
              if (!joinedGroup) return;
              preloadGroupChat(sharedGroup.groupId, {
                group: joinedGroup,
                selfId: activeIdentity?.identityId,
                lanPresenceActive,
                discoveredPeers,
                contacts,
              }, 'contacts');
            }} onPress={() => joinedGroup
              ? openGroupChat(db, sharedGroup.groupId, {
                  group: joinedGroup, selfId: activeIdentity?.identityId, lanPresenceActive, discoveredPeers, contacts,
                }, 'contacts')
              : router.push({ pathname: profileRoutePath('group', profileSource), params: { groupId: sharedGroup.groupId, source: profileSource } } as never)}
            style={({ pressed }) => [styles.sharedGroupRow, { backgroundColor: pressed ? theme.backgroundSelected : theme.backgroundElement }]}>
            <GroupNameAvatar name={sharedGroup.groupName} size={40} />
            <View style={{ flex: 1, minWidth: 0 }}>
              <Text numberOfLines={1} style={[styles.groupTitle, { color: theme.text }]}>{sharedGroup.groupName}</Text>
              <Text style={[styles.hint, { color: theme.textSecondary }]}>{joinedGroup ? 'Shared group' : 'Reported by this friend'}</Text>
            </View>
            <ProfileGlyph name="group" color={theme.textSecondary} size={19} />
          </Pressable>;
        }) : <Text style={[styles.emptyHint, { color: theme.textSecondary }]}>{contact?.status === 'accepted' ? 'No groups reported recently.' : 'No shared groups found on this device.'}</Text>}
      </ProfileTabPanel>
      <ProfileTabPanel active={activeTab === 'photos'}>
        <ProfileAttachments items={photos} empty="No photos from this contact yet." layout="grid" />
      </ProfileTabPanel>
      <ProfileTabPanel active={activeTab === 'media'}>
        <ProfileAttachments items={media} empty="No media from this contact yet." layout="grid" />
      </ProfileTabPanel>
      <ProfileTabPanel active={activeTab === 'files'}>
        <ProfileAttachments items={files} empty="No files from this contact yet." />
      </ProfileTabPanel>
    </ProfileTransitionFrame>
  </>;
}

const styles = StyleSheet.create({
  content: { paddingHorizontal: Spacing.four, paddingTop: Spacing.two, paddingBottom: Spacing.four, alignItems: 'center', gap: Spacing.two },
  name: { fontSize: 20, fontWeight: '700' },
  presencePill: { flexDirection: 'row', alignItems: 'center', gap: 6, paddingHorizontal: 10, paddingVertical: 5, borderRadius: 8 },
  presenceDot: { width: 7, height: 7, borderRadius: 4 },
  actionCard: { alignSelf: 'stretch', borderRadius: 16, borderWidth: StyleSheet.hairlineWidth, padding: Spacing.three, gap: Spacing.two },
  note: { alignSelf: 'stretch', borderRadius: 14, padding: Spacing.three, gap: Spacing.two },
  noteTitle: { fontSize: 14, fontWeight: '700' },
  label: { fontSize: 12, fontWeight: '600', textTransform: 'uppercase', letterSpacing: 0.4 },
  idTools: { flexDirection: 'row', alignItems: 'center', justifyContent: 'flex-end', gap: Spacing.two, maxWidth: '100%' },
  iconButton: { width: 32, height: 32, alignItems: 'center', justifyContent: 'center' },
  idValue: { fontSize: 14, fontWeight: '600', flexShrink: 1 },
  fact: { fontSize: 13 },
  hint: { fontSize: 12, lineHeight: 16 },
  sharedGroupRow: { alignSelf: 'stretch', minHeight: 64, flexDirection: 'row', alignItems: 'center', gap: Spacing.two, paddingHorizontal: Spacing.two, paddingVertical: Spacing.two, borderRadius: 14 },
  groupTitle: { fontSize: 15, fontWeight: '600' },
  emptyHint: { alignSelf: 'stretch', textAlign: 'center', paddingVertical: Spacing.four, fontSize: 13 },
  endpointToggle: { flexDirection: 'row', justifyContent: 'space-between', alignItems: 'center' },
  endpointBlock: { borderTopWidth: StyleSheet.hairlineWidth, borderTopColor: '#00000012', paddingTop: Spacing.two, gap: Spacing.one },
  endpointRow: { flexDirection: 'row', justifyContent: 'space-between', alignItems: 'center', minHeight: 28 },
});

function EndpointField({ label, value }: { label: string; value: string }) {
  const theme = useTheme();
  return <View style={styles.endpointRow}>
    <Text style={{ color: theme.textSecondary, fontSize: 13 }}>{label}</Text>
    <Text selectable style={{ color: theme.text, fontSize: 13, fontFamily: Fonts.mono }}>{value}</Text>
  </View>;
}
