import { AppAlert as Alert } from '@/components/app-alert';
import {router, Stack, useLocalSearchParams, type Href } from 'expo-router';
import { useEffect, useMemo, useState } from 'react';
import { Modal, StyleSheet, Text, TextInput, View} from 'react-native';
import { InteractionPressable as Pressable } from '@/components/interaction-pressable';
import * as Clipboard from 'expo-clipboard';
import { useSQLiteContext } from 'expo-sqlite';

import { ProfileTransitionFrame, ProfileTransitionPhase } from '@/components/profile-transition-frame';
import { ProfileShareSheet } from '@/components/profile-share-sheet';
import { ProfileSearchSheet } from '@/components/profile-search-sheet';
import { useProfileSheet } from '@/hooks/use-profile-sheet';
import { GroupNameAvatar } from '@/components/group-name-avatar';
import { IdentityAvatar } from '@/components/identity-avatar';
import { ProfileActionRow, ProfileGlyph, ProfileInfoCard, ProfileInfoRow, ProfileSectionTitle, ProfileTabPanel, ProfileTabs } from '@/components/profile-layout';
import { ProfileAttachments, type ProfileAttachment } from '@/components/profile-attachments';
import { AppButton } from '@/components/ui';
import { CopyIcon, QrCodeIcon } from '@/components/qr-icons';
import { Fonts, Spacing } from '@/constants/theme';
import { repo } from '@/db/repository';
import { useBottomSafePadding } from '@/hooks/use-bottom-safe-padding';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { isGroupChannelOnline, isGroupMemberOnlineForGroup } from '@/services/channel-online';
import { formatLanBoundLabel } from '@/services/lan-fingerprint';
import { createGroupDiscoverPayload, leaveGroup, pickRandomJoinMember, requestGroupJoin } from '@/services/groups';
import { GROUP_JOIN_REQUEST_TTL_MS } from '@/services/pending-lan';
import { lanTransport } from '@/services/lan-transport';
import { shortShaId } from '@/utils/crypto';
import { openGroupChat, preloadGroupChat, touchWarmGroupSession } from '@/utils/chat-open';
import { openGroupMembers, profileRoutePath } from '@/utils/profile-transition';
import { beginChatOpenPerf } from '@/utils/chat-open-perf';
import { getChatFileProgress, parseChatFileDescriptor } from '@/services/chat-files';
import { blockChatTarget, isChatTargetBlocked, unblockChatTarget } from '@/services/chat-blocks';
import type { ChatFileDescriptor, Message } from '@/types/models';
import { DEFAULT_AVATAR_ID, normalizeAvatarId } from '@/constants/avatars';
import { sendSystemToPeer } from '@/services/lan-system';
import { SYS, encodeSystemPayload } from '@/services/system-protocol';

export default function GroupProfileScreen() {
  return <GroupProfileScreenRn />;
}

function GroupProfileScreenRn() {
  const theme = useTheme();
  const db = useSQLiteContext();
  const bottomInset = useBottomSafePadding(Spacing.four);
  const { groupId: rawId, transitionId, source: rawSource } = useLocalSearchParams<{ groupId?: string; transitionId?: string; source?: string }>();
  const groupId = typeof rawId === 'string' ? rawId : '';
  const source = typeof rawSource === 'string' ? rawSource : 'chat';
  const chatSource: 'discover' | 'contacts' | 'groups' = source === 'discover' || source === 'contacts' ? source : 'groups';
  const { groups, groupMembers: cachedGroupMembers, discoveredGroups, discoveredPeers, contacts, activeIdentity, instance, lanPresenceActive, refresh, refreshConversations } = useApp();
  const group = groups.find((g) => g.groupId === groupId) ?? null;
  const discovered = discoveredGroups.find((g) => g.groupId === groupId) ?? null;
  const [memberNicknameOverride, setMemberNicknameOverride] = useState<string | null>(null);
  const [recentMessages, setRecentMessages] = useState<Message[]>([]);
  const [transferUris, setTransferUris] = useState<Record<string, string | null>>({});
  const [blocked, setBlocked] = useState(false);
  const { shareVisible, searchVisible, openShare, openSearch, close: closeProfileSheet } = useProfileSheet();
  const [shareContent, setShareContent] = useState('');
  const [activeTab, setActiveTab] = useState('members');
  const [online, setOnline] = useState(false);
  const [busy, setBusy] = useState(false);
  const [pendingBusy, setPendingBusy] = useState(false);
  const [pendingAt, setPendingAt] = useState<number | null>(null);
  const [now, setNow] = useState(() => Date.now());
  const [endpointVisible, setEndpointVisible] = useState(false);
  const [editingMemberNickname, setEditingMemberNickname] = useState(false);
  const [memberNicknameDraft, setMemberNicknameDraft] = useState(activeIdentity?.nickname ?? '');
  const shortId = groupId ? shortShaId(groupId) : '—';
  const bound = (group?.groupType ?? discovered?.groupType) === 'lan_bound';
  const name = group?.groupName ?? discovered?.groupName ?? 'Group';
  const requestPending = pendingAt !== null && now - pendingAt <= GROUP_JOIN_REQUEST_TTL_MS;
  const requestExpired = pendingAt !== null && !requestPending;
  const announcer = discovered && discoveredPeers.find((peer) =>
    peer.identityId === discovered.hostIdentityId || discovered.announcers?.some((a) => a.identityId === peer.identityId)
  );
  const members = useMemo(() => cachedGroupMembers.filter((member) => member.groupId === groupId).map((member) =>
    member.identityId === activeIdentity?.identityId && memberNicknameOverride !== null
      ? { ...member, nickname: memberNicknameOverride }
      : member), [activeIdentity?.identityId, cachedGroupMembers, groupId, memberNicknameOverride]);
  const memberCount = members.length;
  const ownGroupMember = members.find((member) => member.identityId === activeIdentity?.identityId);

  useEffect(() => {
    let cancelled = false;
    void isChatTargetBlocked(db, activeIdentity?.identityId ?? '', 'group', groupId)
      .then((value) => { if (!cancelled) setBlocked(value); })
      .catch(() => { if (!cancelled) setBlocked(false); });
    return () => { cancelled = true; };
  }, [activeIdentity?.identityId, db, groupId]);

  useEffect(() => {
    let cancelled = false;
    void (async () => {
      if (!groupId) return;
      const messages = await repo.listRecentMessagesForGroup(db, groupId, 200);
      if (!cancelled) {
        setRecentMessages(messages);
      }
      const isOnline = group ? await isGroupChannelOnline(group, { discoveryOn: lanPresenceActive }) :
        !!discovered && discoveredPeers.some((peer) => peer.identityId === discovered.hostIdentityId || discovered.announcers?.some((a) => a.identityId === peer.identityId));
      if (!cancelled) setOnline(lanPresenceActive && isOnline);
    })();
    return () => { cancelled = true; };
  }, [db, discovered, discoveredPeers, group, groupId, lanPresenceActive]);

  useEffect(() => {
    let cancelled = false;
    const fileMessages = recentMessages.filter((message) => message.messageType === 'file');
    void repo.listFileTransfersByMessages(db, fileMessages.map((message) => message.messageId)).then((rows) => {
      if (!cancelled) setTransferUris(Object.fromEntries(rows.map((row) => [row.messageId, row.localUri])));
    }).catch(() => undefined);
    return () => { cancelled = true; };
  }, [db, recentMessages]);

  useEffect(() => {
    let cancelled = false;
    void repo.getPendingLanActionCreatedAt(db, 'group_join_request', groupId, true)
      .then((createdAt) => { if (!cancelled) setPendingAt(createdAt); });
    const timer = setInterval(() => setNow(Date.now()), 15_000);
    return () => { cancelled = true; clearInterval(timer); };
  }, [db, groupId]);

  const run = async (action: () => Promise<void>) => {
    setBusy(true);
    try { await action(); } catch (error) { Alert.alert('Action failed', error instanceof Error ? error.message : String(error)); }
    finally { setBusy(false); }
  };

  async function saveMemberNickname() {
    const nickname = memberNicknameDraft.trim();
    if (!nickname || !activeIdentity || !ownGroupMember) return;
    await run(async () => {
      await repo.setGroupMemberNickname(db, groupId, activeIdentity.identityId, nickname);
      setMemberNicknameOverride(nickname);
      setEditingMemberNickname(false);
      if (!instance?.installationId) return;
      await Promise.allSettled(members
        .filter((member) => member.identityId !== activeIdentity.identityId)
        .map(async (member) => {
          const contact = contacts.find((candidate) => candidate.identityId === member.identityId);
          const encPublicKey = member.encPublicKey || contact?.encPublicKey;
          if (!encPublicKey) return;
          await sendSystemToPeer({
            db,
            selfIdentityId: activeIdentity.identityId,
            selfInstallationId: instance.installationId,
            peerIdentityId: member.identityId,
            recipientEncPublicKey: encPublicKey,
            prefix: SYS.groupMemberNicknameUpdate,
            body: { groupId, identityId: activeIdentity.identityId, nickname },
            requireEncrypted: true,
          });
        }));
    });
  }

  async function join() {
    if (!activeIdentity || !instance || !discovered) return;
    setPendingBusy(true);
    try {
      try {
        const { clearRelationStub } = await import('@/services/relation-stubs');
        await clearRelationStub({ db, selfIdentityId: activeIdentity.identityId, peerOrGroupId: groupId, relationType: 'group' });
      } catch { /* best-effort cleanup of an old leave marker */ }
      const target = pickRandomJoinMember({ group: discovered, discoveredPeers });
      if (!target) throw new Error('No online group member to ask. Keep Discover on and try again.');
      if (requestExpired) {
        await repo.expirePendingGroupJoinRequests(db, groupId);
      }
      if (!lanTransport.canSendSystemMessageNative()) {
        try { await lanTransport.connectPeer(target.identityId, target.host, target.port); } catch { /* best effort */ }
      }
      await requestGroupJoin({ db, selfIdentityId: activeIdentity.identityId,
        selfInstallationId: instance.installationId, selfPublicKey: activeIdentity.publicKey,
        selfEncPublicKey: activeIdentity.encPublicKey, selfNickname: activeIdentity.nickname,
        memberIdentityId: target.identityId, groupId, host: target.host, port: target.port, discoveredPeers });
      Alert.alert('Request sent', `Your request to join “${name}” was sent.`);
      setPendingAt(Date.now());
      await refresh();
    } finally { setPendingBusy(false); }
  }

  function confirmLeave() {
    if (!activeIdentity || !group) return;
    Alert.alert('Leave group', `Leave “${name}”?`, [
      { text: 'Cancel', style: 'cancel' },
      { text: 'Leave group', style: 'destructive', onPress: () => void run(async () => {
        await leaveGroup({ db, groupId, selfIdentityId: activeIdentity.identityId,
          selfInstallationId: instance?.installationId, discoveredPeers });
        await refresh(); await refreshConversations(); router.back();
      }) },
    ]);
  }

  function toggleBlock() {
    if (!activeIdentity || !groupId) return;
    const nextBlocked = !blocked;
    Alert.alert(nextBlocked ? 'Block group?' : 'Unblock group?', nextBlocked
      ? `New messages from “${name}” will be hidden on this device, and you will not be able to send to it.`
      : `Allow new messages from “${name}” again?`, [
      { text: 'Cancel', style: 'cancel' },
      { text: nextBlocked ? 'Block' : 'Unblock', style: nextBlocked ? 'destructive' : 'default', onPress: () => void run(async () => {
        if (nextBlocked) await blockChatTarget({ db, ownerId: activeIdentity.identityId, type: 'group', targetId: groupId });
        else await unblockChatTarget({ db, ownerId: activeIdentity.identityId, type: 'group', targetId: groupId });
        setBlocked(nextBlocked);
      }) },
    ]);
  }

  const canOpen = !!group;
  const headerMeta = useMemo(() => `${bound ? formatLanBoundLabel(group?.boundLanHint) : 'Open LAN group'} · ${memberCount} member${memberCount === 1 ? '' : 's'} locally`, [bound, group?.boundLanHint, memberCount]);
  const attachments = useMemo<ProfileAttachment[]>(() => recentMessages.flatMap((message) => {
    if (message.messageType !== 'file') return [];
    const descriptor = parseChatFileDescriptor(message.plaintext);
    if (!descriptor) return [];
    const transfer = getChatFileProgress(descriptor.fileId);
    return [{ messageId: message.messageId, fileId: descriptor.fileId, name: descriptor.fileName, mime: descriptor.mime,
      uri: transfer?.localUri ?? transferUris[message.messageId] ?? null, createdAt: message.createdAt,
      size: descriptor.fileSize, width: descriptor.w, height: descriptor.h }];
  }).sort((a, b) => b.createdAt - a.createdAt), [recentMessages, transferUris]);
  const photos = useMemo(() => attachments.filter((item) => item.mime.startsWith('image/')), [attachments]);
  const media = useMemo(() => attachments.filter((item) => item.mime.startsWith('image/') || item.mime.startsWith('video/')), [attachments]);
  const files = useMemo(() => attachments.filter((item) => !item.mime.startsWith('image/') && !item.mime.startsWith('video/')), [attachments]);

  return <>
    <ProfileShareSheet visible={shareVisible} title={name} content={shareContent} onClose={closeProfileSheet} />
    <ProfileSearchSheet visible={searchVisible} scope="group" targetId={groupId} title={name} onClose={closeProfileSheet} />
    <Stack.Screen options={{ title: 'Group profile', headerShadowVisible: false,
      headerStyle: { backgroundColor: theme.background } }} />
    <ProfileTransitionFrame transitionId={transitionId} avatarContent={(size) => <GroupNameAvatar name={name} size={size} />} title="Group profile"
      contentStyle={[styles.content, { paddingBottom: bottomInset }]}>
      <Text selectable numberOfLines={2} style={[styles.name, { color: theme.text, fontFamily: Fonts.rounded }]}>{name}</Text>
      <View style={[styles.presencePill, { backgroundColor: online ? theme.tintMuted : theme.backgroundSelected }]}>
        <View style={[styles.presenceDot, { backgroundColor: online ? theme.tint : theme.textSecondary }]} />
        <Text style={{ color: online ? theme.tint : theme.textSecondary, fontSize: 12, fontWeight: '700' }}>{online ? 'ONLINE' : 'OFFLINE'}</Text>
      </View>

      <ProfileTransitionPhase start={0.16} end={0.58}><ProfileActionRow items={[
        { key: 'message', label: 'Message', icon: 'message', disabled: !canOpen || blocked,
          onPressIn: () => {
            beginChatOpenPerf(groupId, 'group');
            preloadGroupChat(groupId, { group: group ?? undefined, selfId: activeIdentity?.identityId,
              lanPresenceActive, discoveredPeers, contacts }, chatSource);
            touchWarmGroupSession(db, groupId, { group: group ?? undefined, selfId: activeIdentity?.identityId,
              lanPresenceActive, discoveredPeers, contacts });
          },
          onPress: () => openGroupChat(db, groupId, { group: group ?? undefined, selfId: activeIdentity?.identityId, lanPresenceActive, discoveredPeers, contacts }, chatSource) },
        { key: 'block', label: blocked ? 'Unblock' : 'Block', icon: 'block', destructive: !blocked, disabled: !activeIdentity || (!group && !discovered) || busy, onPress: toggleBlock },
        { key: 'search', label: 'Search', icon: 'search', disabled: !canOpen, onPress: openSearch },
        { key: 'share', label: 'Share', icon: 'share', disabled: !canOpen, onPress: () => void (async () => {
          if (!group || !activeIdentity) return;
          const payload = await createGroupDiscoverPayload({ group, hostIdentityId: activeIdentity.identityId });
          setShareContent(encodeSystemPayload(SYS.groupInviteLink, payload));
          openShare();
        })().catch((error) => Alert.alert('Share failed', String(error))) },
        { key: 'leave', label: 'Leave', icon: 'leave', destructive: true, disabled: !canOpen || busy, onPress: confirmLeave },
      ]} /></ProfileTransitionPhase>

      <ProfileTransitionPhase start={0.32} end={0.88}><ProfileInfoCard>
        {ownGroupMember ? <ProfileInfoRow label="Your group nickname">
          <View style={styles.nicknameValueRow}>
            <Text numberOfLines={1} style={[styles.nicknameValue, { color: theme.text }]}>{ownGroupMember.nickname}</Text>
            <Pressable accessibilityRole="button" accessibilityLabel="Edit your nickname in this group"
              onPress={() => { setMemberNicknameDraft(ownGroupMember.nickname); setEditingMemberNickname(true); }} style={styles.editNicknameButton}>
              <Text style={{ color: theme.tint, fontSize: 13, fontWeight: '600' }}>Edit</Text>
            </Pressable>
          </View>
        </ProfileInfoRow> : null}
        <ProfileInfoRow label="Group ID">
          <View style={styles.idTools}>
            <Text selectable numberOfLines={1} style={[styles.idValue, { color: theme.text, fontFamily: Fonts.mono }]}>{shortId}</Text>
            <Pressable accessibilityRole="button" accessibilityLabel="Copy group ID" onPress={() => void Clipboard.setStringAsync(groupId)} hitSlop={8} style={styles.iconButton}>
              <CopyIcon size={18} color={theme.tint} />
            </Pressable>
            {canOpen ? <Pressable accessibilityRole="button" accessibilityLabel="Show group invite QR" onPress={() => router.push({ pathname: '/group-invite-qr', params: { groupId } })} hitSlop={8}>
              <QrCodeIcon size={21} color={theme.tint} />
            </Pressable> : null}
          </View>
        </ProfileInfoRow>
        <ProfileInfoRow label="Type"><Text style={[styles.fact, { color: theme.textSecondary }]}>{headerMeta}</Text></ProfileInfoRow>
        {source === 'discover' && discovered ? <View style={[styles.endpointBlock, { borderTopColor: theme.border }]}>
          <Pressable accessibilityRole="button" accessibilityState={{ expanded: endpointVisible }} onPress={() => setEndpointVisible((value) => !value)} style={styles.endpointToggle}>
            <Text style={[styles.label, { color: theme.textSecondary }]}>UDP endpoint</Text>
            <Text style={{ color: theme.tint }}>{endpointVisible ? 'Hide' : 'Show'}</Text>
          </Pressable>
          {endpointVisible ? <>
            <EndpointField label="IP" value={announcer?.host ?? discovered.host ?? '—'} />
            <EndpointField label="Port" value={String(announcer?.port ?? discovered.port ?? '—')} />
            <EndpointField label="QUIC port" value={String(announcer?.quicPort ?? '—')} />
          </> : null}
        </View> : null}
      </ProfileInfoCard></ProfileTransitionPhase>

      {canOpen ? <>
        <ProfileSectionTitle>Group content</ProfileSectionTitle>
        <ProfileTabs tabs={[{ key: 'members', label: 'Members' }, { key: 'photos', label: 'Photos' }, { key: 'media', label: 'Media' }, { key: 'files', label: 'Files' }]}
          value={activeTab} onChange={setActiveTab} />
        <ProfileTabPanel active={activeTab === 'members'}>
          <AppButton title="Manage members & requests" variant="secondary" style={{ alignSelf: 'stretch' }}
            onPress={() => openGroupMembers(groupId)} />
          {members.map((member) => {
          const memberOnline = member.identityId === activeIdentity?.identityId || isGroupMemberOnlineForGroup(groupId, member, discoveredPeers, contacts);
          return <Pressable key={member.identityId}
          accessibilityRole="button" accessibilityLabel={`Open ${member.nickname}'s profile, ${memberOnline ? 'online' : 'offline'}`}
          disabled={!member.grantPublicKey}
          onPress={() => {
            const memberPublicKey = member.publicKey.trim().toLowerCase();
            const contact = contacts.find((entry) => entry.identityId === member.identityId) ??
              (memberPublicKey ? contacts.find((entry) => entry.publicKey.trim().toLowerCase() === memberPublicKey) : undefined);
            router.push({ pathname: profileRoutePath('peer', source), params: {
              identityId: contact?.identityId ?? member.identityId,
              source: 'group-member',
              groupId,
              tabSource: source,
              memberGrantPublicKey: member.grantPublicKey ?? '',
            } } as Href);
          }}
          style={({ pressed }) => [styles.contentRow, { backgroundColor: pressed ? theme.backgroundSelected : theme.backgroundElement, opacity: member.grantPublicKey ? 1 : 0.55 }]}>
          <IdentityAvatar avatarId={member.identityId === activeIdentity?.identityId ? normalizeAvatarId(activeIdentity?.avatarId) : DEFAULT_AVATAR_ID} size={40} />
          <View style={{ flex: 1, minWidth: 0 }}>
            <Text numberOfLines={1} style={[styles.rowTitle, { color: theme.text }]}>{member.identityId === activeIdentity?.identityId ? `${member.nickname} · You` : member.nickname}</Text>
            <View style={styles.memberStatus}>
              <View style={[styles.memberStatusDot, { backgroundColor: memberOnline ? theme.online : theme.textSecondary }]} />
              <Text style={[styles.rowSubtitle, { color: memberOnline ? theme.online : theme.textSecondary }]}>{memberOnline ? 'Online' : 'Offline'}</Text>
            </View>
          </View>
          <ProfileGlyph name="group" color={theme.textSecondary} size={18} />
          </Pressable>;
          })}
        </ProfileTabPanel>
        <ProfileTabPanel active={activeTab === 'photos'}>
          <ProfileAttachments items={photos} empty="No group photos yet." layout="grid" />
        </ProfileTabPanel>
        <ProfileTabPanel active={activeTab === 'media'}>
          <ProfileAttachments items={media} empty="No group media yet." layout="grid" />
        </ProfileTabPanel>
        <ProfileTabPanel active={activeTab === 'files'}>
          <ProfileAttachments items={files} empty="No group files yet." />
        </ProfileTabPanel>
      </> : <>
        <View style={[styles.note, { backgroundColor: theme.backgroundElement }]}>
          <Text style={[styles.noteTitle, { color: theme.text }]}>Joining this group</Text>
          <Text style={[styles.hint, { color: theme.textSecondary }]}>A current member must approve your request. New members do not receive message history.</Text>
          {requestPending ? <Text style={[styles.hint, { color: theme.tint, fontWeight: '600' }]}>Join request pending</Text> : null}
        </View>
        <AppButton title={pendingBusy ? 'Sending request…' : requestExpired ? 'Resend request' : requestPending ? 'Pending' : 'Request to join'}
          variant={requestPending ? 'secondary' : undefined}
          disabled={pendingBusy || requestPending || !activeIdentity || !instance || !discovered}
          onPress={() => void run(join)} />
      </>}
    </ProfileTransitionFrame>
    <Modal visible={editingMemberNickname} transparent animationType="fade" statusBarTranslucent
      onRequestClose={() => setEditingMemberNickname(false)}>
      <View style={styles.nicknameModalRoot}>
        <Pressable accessibilityRole="button" accessibilityLabel="Close nickname editor" style={StyleSheet.absoluteFill}
          onPress={() => setEditingMemberNickname(false)} />
        <View style={[styles.nicknameModalCard, { backgroundColor: theme.backgroundElement, borderColor: theme.border }]}>
          <Text style={[styles.nicknameModalTitle, { color: theme.text }]}>Group nickname</Text>
          <Text style={[styles.nicknameModalHint, { color: theme.textSecondary }]}>This name is used only for you in this group.</Text>
          <TextInput accessibilityLabel="Your group nickname" autoFocus value={memberNicknameDraft} onChangeText={setMemberNicknameDraft} maxLength={40}
            placeholder="Group nickname" placeholderTextColor={theme.textSecondary} returnKeyType="done"
            onSubmitEditing={() => void saveMemberNickname()}
            style={[styles.nicknameInput, { color: theme.text, backgroundColor: theme.background, borderColor: theme.border }]} />
          <View style={styles.nicknameModalActions}>
            <Pressable accessibilityRole="button" disabled={busy} onPress={() => setEditingMemberNickname(false)} style={[styles.modalAction, { backgroundColor: theme.backgroundSelected }]}>
              <Text style={{ color: theme.textSecondary, fontSize: 14, fontWeight: '600' }}>Cancel</Text>
            </Pressable>
            <Pressable accessibilityRole="button" disabled={busy || !memberNicknameDraft.trim()} onPress={() => void saveMemberNickname()}
              style={[styles.modalAction, { backgroundColor: theme.tint, opacity: busy || !memberNicknameDraft.trim() ? 0.5 : 1 }]}>
              <Text style={{ color: theme.textOnAccent, fontSize: 14, fontWeight: '700' }}>{busy ? 'Saving…' : 'Save'}</Text>
            </Pressable>
          </View>
        </View>
      </View>
    </Modal>
  </>;
}

const styles = StyleSheet.create({
  content: { paddingHorizontal: Spacing.four, paddingTop: Spacing.two, paddingBottom: Spacing.four, alignItems: 'center', gap: Spacing.two },
  name: { fontSize: 22, fontWeight: '700', textAlign: 'center' },
  nicknameValueRow: { flexDirection: 'row', alignItems: 'center', justifyContent: 'flex-end', gap: Spacing.two, maxWidth: '100%' },
  nicknameValue: { flexShrink: 1, fontSize: 13, textAlign: 'right' },
  editNicknameButton: { minHeight: 34, justifyContent: 'center', paddingHorizontal: 4 },
  nicknameModalRoot: { flex: 1, alignItems: 'center', justifyContent: 'center', padding: Spacing.four, backgroundColor: 'rgba(10, 18, 32, 0.42)' },
  nicknameModalCard: { width: '100%', maxWidth: 420, borderRadius: 20, borderWidth: StyleSheet.hairlineWidth, padding: Spacing.four, gap: Spacing.two, elevation: 14 },
  nicknameModalTitle: { fontSize: 19, fontWeight: '700' },
  nicknameModalHint: { fontSize: 13, lineHeight: 19 },
  nicknameInput: { minHeight: 48, paddingHorizontal: 12, borderRadius: 12, borderWidth: StyleSheet.hairlineWidth, fontSize: 16 },
  nicknameModalActions: { flexDirection: 'row', justifyContent: 'flex-end', gap: Spacing.two, marginTop: Spacing.one },
  modalAction: { minHeight: 44, minWidth: 94, paddingHorizontal: Spacing.three, borderRadius: 12, alignItems: 'center', justifyContent: 'center' },
  presencePill: { flexDirection: 'row', alignItems: 'center', gap: 6, paddingHorizontal: 10, paddingVertical: 5, borderRadius: 8 },
  presenceDot: { width: 7, height: 7, borderRadius: 4 },
  note: { alignSelf: 'stretch', borderRadius: 14, padding: Spacing.three, gap: Spacing.two },
  noteTitle: { fontSize: 14, fontWeight: '700' },
  label: { fontSize: 12, fontWeight: '600', textTransform: 'uppercase', letterSpacing: 0.4 },
  idTools: { flexDirection: 'row', alignItems: 'center', justifyContent: 'flex-end', gap: Spacing.two, maxWidth: '100%' },
  iconButton: { width: 32, height: 32, alignItems: 'center', justifyContent: 'center' },
  idValue: { fontSize: 14, fontWeight: '600', flexShrink: 1 },
  fact: { fontSize: 12, textAlign: 'right', flexShrink: 1 },
  hint: { fontSize: 13, textAlign: 'center', lineHeight: 19 },
  contentRow: { alignSelf: 'stretch', minHeight: 62, flexDirection: 'row', alignItems: 'center', gap: Spacing.two, paddingHorizontal: Spacing.two, paddingVertical: Spacing.two, borderRadius: 14 },
  attachmentIcon: { width: 38, height: 38, borderRadius: 12, alignItems: 'center', justifyContent: 'center' },
  rowTitle: { fontSize: 14, fontWeight: '600' },
  rowSubtitle: { fontSize: 12, marginTop: 2 },
  memberStatus: { flexDirection: 'row', alignItems: 'center', gap: 5 },
  memberStatusDot: { width: 7, height: 7, borderRadius: 4 },
  endpointToggle: { flexDirection: 'row', justifyContent: 'space-between', alignItems: 'center' },
  endpointBlock: { borderTopWidth: StyleSheet.hairlineWidth, paddingTop: Spacing.two, gap: Spacing.one },
  endpointRow: { flexDirection: 'row', justifyContent: 'space-between', alignItems: 'center', minHeight: 28 },
});

function EndpointField({ label, value }: { label: string; value: string }) {
  const theme = useTheme();
  return <View style={styles.endpointRow}>
    <Text style={{ color: theme.textSecondary, fontSize: 13 }}>{label}</Text>
    <Text selectable style={{ color: theme.text, fontSize: 13, fontFamily: Fonts.mono }}>{value}</Text>
  </View>;
}

function AttachmentList({ items, empty, onPress }: {
  items: Array<{ message: Message; descriptor: ChatFileDescriptor }>;
  empty: string;
  onPress: (messageId: string) => void;
}) {
  const theme = useTheme();
  if (!items.length) return <Text style={[styles.hint, { color: theme.textSecondary }]}>{empty}</Text>;
  return <View style={{ alignSelf: 'stretch', gap: Spacing.one }}>
    {items.map(({ message, descriptor }) => {
      const glyph = descriptor.mime.startsWith('image/') ? 'photo' : descriptor.mime.startsWith('video/') ? 'media' : 'file';
      return <Pressable key={message.messageId} accessibilityRole="button"
        accessibilityLabel={`Open ${descriptor.fileName} in chat`} onPress={() => onPress(message.messageId)}
        style={({ pressed }) => [styles.contentRow, { backgroundColor: pressed ? theme.backgroundSelected : theme.backgroundElement }]}>
        <View style={[styles.attachmentIcon, { backgroundColor: theme.tintMuted }]}><ProfileGlyph name={glyph} color={theme.tint} size={20} /></View>
        <View style={{ flex: 1, minWidth: 0 }}>
          <Text numberOfLines={1} style={[styles.rowTitle, { color: theme.text }]}>{descriptor.fileName}</Text>
          <Text style={[styles.rowSubtitle, { color: theme.textSecondary }]}>{new Date(message.createdAt).toLocaleDateString()}</Text>
        </View>
        <ProfileGlyph name="message" color={theme.textSecondary} size={18} />
      </Pressable>;
    })}
  </View>;
}
