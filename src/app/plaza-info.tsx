import { AppAlert as Alert } from '@/components/app-alert';
import {router, Stack, useLocalSearchParams } from 'expo-router';
import { useEffect, useMemo, useState } from 'react';
import { NativePlazaDetails } from 'chat-thread';
import { Platform, Share, StyleSheet, Text, TextInput, View} from 'react-native';
import QRCode from 'react-native-qrcode-svg';
import * as Clipboard from 'expo-clipboard';
import { useSQLiteContext } from 'expo-sqlite';
import { InteractionPressable as Pressable } from '@/components/interaction-pressable';
import { AppButton } from '@/components/ui';
import { GroupNameAvatar } from '@/components/group-name-avatar';
import { ChevronDownIcon, ChevronRightIcon, CloseIcon, CopyIcon, QrCodeIcon } from '@/components/qr-icons';
import { ProfileActionRow, ProfileInfoCard, ProfileInfoRow, ProfileSectionTitle, ProfileTabPanel, ProfileTabs } from '@/components/profile-layout';
import { ProfileAttachments, type ProfileAttachment } from '@/components/profile-attachments';
import { ProfileTransitionFrame, ProfileTransitionPhase } from '@/components/profile-transition-frame';
import { ProfileShareSheet } from '@/components/profile-share-sheet';
import { ProfileSearchSheet } from '@/components/profile-search-sheet';
import { useProfileSheet } from '@/hooks/use-profile-sheet';
import { Fonts, Spacing } from '@/constants/theme';
import { useTheme } from '@/hooks/use-theme';
import { useBottomSafePadding } from '@/hooks/use-bottom-safe-padding';
import { usePlazas } from '@/providers/plaza-provider';
import { useApp } from '@/providers/app-provider';
import { plazaInvite, validPlazaInfo } from '@/services/plaza-protocol';
import { plazaRepo } from '@/services/plazas';
import { blockChatTarget, isChatTargetBlocked, unblockChatTarget } from '@/services/chat-blocks';
import { SYS, encodeSystemPayload } from '@/services/system-protocol';
import { formatPlazaName } from '@/utils/plaza-name';

export default function PlazaInfoScreen() {
  const db = useSQLiteContext();
  const params = useLocalSearchParams<{ plazaId: string; name?: string; source?: string; transitionId?: string }>();
  const source = typeof params.source === 'string' ? params.source : '';
  const { plazas, discovered, messages, join, leave, clear } = usePlazas();
  const { activeIdentity } = useApp();
  const existing = plazas.find((p) => p.plazaId === params.plazaId);
  const info = existing ?? discovered.find((p) => p.plazaId === params.plazaId) ?? { plazaId: params.plazaId, name: params.name ?? '' };
  const theme = useTheme();
  const bottom = useBottomSafePadding(Spacing.four);
  const [nativeHeight, setNativeHeight] = useState(500);
  const [nickname, setNickname] = useState(existing?.nickname ?? 'Anonymous');
  const [editingNickname, setEditingNickname] = useState(false);
  const [showQr, setShowQr] = useState(false);
  const [showUdpAnnouncement, setShowUdpAnnouncement] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [activeTab, setActiveTab] = useState('photos');
  const [blocked, setBlocked] = useState(false);
  const { shareVisible, searchVisible, openShare, openSearch, close: closeProfileSheet } = useProfileSheet();
  const [shareContent, setShareContent] = useState('');
  const [nativeAttachments, setNativeAttachments] = useState<{
    key: string; rows: ProfileAttachment[]; nativeOwner: boolean;
  } | null>(null);

  useEffect(() => {
    if (Platform.OS !== 'android' || !existing || !activeIdentity?.identityId) {
      setNativeAttachments(null);
      return;
    }
    let cancelled = false;
    const key = `${activeIdentity.identityId}:${info.plazaId}`;
    setNativeAttachments({ key, rows: [], nativeOwner: true });
    void plazaRepo.attachments(activeIdentity.identityId, info.plazaId)
      .then((rows) => {
        if (!cancelled) setNativeAttachments({ key, rows: rows ?? [], nativeOwner: rows !== null });
      })
      .catch(() => { if (!cancelled) setNativeAttachments({ key, rows: [], nativeOwner: true }); });
    return () => { cancelled = true; };
  }, [activeIdentity?.identityId, !!existing, info.plazaId]);

  useEffect(() => {
    let cancelled = false;
    void isChatTargetBlocked(db, activeIdentity?.identityId ?? '', 'plaza', params.plazaId)
      .then((value) => { if (!cancelled) setBlocked(value); })
      .catch(() => { if (!cancelled) setBlocked(false); });
    return () => { cancelled = true; };
  }, [activeIdentity?.identityId, db, params.plazaId]);

  const plazaMessages = Platform.OS === 'android'
    ? existing?.latestMessage ? [existing.latestMessage] : []
    : messages[info.plazaId] ?? [];
  const projectedAttachments = useMemo<ProfileAttachment[]>(() => plazaMessages.flatMap((row) => {
    if (row.packet.type !== 'message' || !row.packet.file) return [];
    return [{ messageId: row.packet.messageId, fileId: row.packet.messageId, name: row.packet.file.name,
      mime: row.packet.file.mime, uri: row.uri, createdAt: row.receivedAt,
      size: row.packet.file.size, width: row.packet.file.width, height: row.packet.file.height }];
  }).sort((a, b) => b.createdAt - a.createdAt), [plazaMessages]);
  const attachmentKey = activeIdentity?.identityId ? `${activeIdentity.identityId}:${info.plazaId}` : '';
  const currentNativeAttachments = nativeAttachments?.key === attachmentKey ? nativeAttachments : null;
  const attachments = Platform.OS === 'android'
    ? currentNativeAttachments
      ? currentNativeAttachments.nativeOwner ? currentNativeAttachments.rows : projectedAttachments
      : []
    : projectedAttachments;
  const photos = useMemo(() => attachments.filter((item) => item.mime.startsWith('image/')), [attachments]);
  const media = useMemo(() => attachments.filter((item) => item.mime.startsWith('image/') || item.mime.startsWith('video/')), [attachments]);
  const files = useMemo(() => attachments.filter((item) => !item.mime.startsWith('image/') && !item.mime.startsWith('video/')), [attachments]);
  if (!validPlazaInfo(info)) return <Text>Invalid plaza invitation.</Text>;
  const invite = plazaInvite(info);
  const joined = !!existing?.joined;
  const act = async (action: () => Promise<void>) => {
    setBusy(true);
    setError('');
    try { await action(); } catch (e) { setError(e instanceof Error ? e.message : String(e)); }
    finally { setBusy(false); }
  };

  const joinAndOpen = () => void act(async () => {
    await join(info, nickname.trim() || 'Anonymous');
    router.replace({ pathname: '/plaza/[plazaId]', params: { plazaId: info.plazaId } });
  });

  const confirmBlockChange = (nextBlocked: boolean) => {
    if (!activeIdentity) return;
    Alert.alert(nextBlocked ? 'Block plaza?' : 'Unblock plaza?', nextBlocked
      ? `New posts from “${formatPlazaName(info.name)}” will be hidden on this device, and you will not be able to post there.`
      : `Allow posts from “${formatPlazaName(info.name)}” again?`, [
      { text: 'Cancel', style: 'cancel' },
      { text: nextBlocked ? 'Block' : 'Unblock', style: nextBlocked ? 'destructive' : 'default', onPress: () => void act(async () => {
        if (nextBlocked) await blockChatTarget({ db, ownerId: activeIdentity.identityId, type: 'plaza', targetId: info.plazaId });
        else await unblockChatTarget({ db, ownerId: activeIdentity.identityId, type: 'plaza', targetId: info.plazaId });
        setBlocked(nextBlocked);
      }) },
    ]);
  };
  const toggleBlock = () => confirmBlockChange(!blocked);

  const saveNickname = () => void act(async () => {
    const next = nickname.trim() || 'Anonymous';
    setNickname(next);
    if (joined) await join(info, next);
    setEditingNickname(false);
  });

  return <>
    <ProfileShareSheet visible={shareVisible} title={formatPlazaName(info.name)} content={shareContent} onClose={closeProfileSheet} />
    <ProfileSearchSheet visible={searchVisible} scope="plaza" targetId={info.plazaId} title={formatPlazaName(info.name)} onClose={closeProfileSheet} />
    <Stack.Screen options={{ title: 'Public plaza', headerShadowVisible: false, headerStyle: { backgroundColor: theme.background } }} />
    <ProfileTransitionFrame transitionId={params.transitionId} title="Public plaza" avatarContent={(size) => <GroupNameAvatar name={formatPlazaName(info.name)} size={size} />}
      contentStyle={[styles.content, { paddingBottom: bottom }]}>
      {Platform.OS === 'android' ? <NativePlazaDetails style={{ height: nativeHeight, alignSelf: 'stretch' }} model={JSON.stringify({ palette: theme, id: info.plazaId, ownerId: activeIdentity?.identityId ?? '', name: formatPlazaName(info.name), rawName: info.name, nickname: nickname || 'Anonymous', announcementNickname: discovered.find((item) => item.plazaId === info.plazaId)?.nickname ?? '—', discovery: source === 'discover', joined, blocked, busy, exists: !!existing, hasIdentity: !!activeIdentity, invite, error })}
        onContentSize={({ nativeEvent }) => setNativeHeight(Math.ceil(nativeEvent.height))}
        onAction={({ nativeEvent }) => {
          const { action, value, joined: nativeJoined } = nativeEvent;
          if (action === 'message') router.push({ pathname: '/plaza/[plazaId]', params: { plazaId: info.plazaId } });
          else if (action === 'leave-complete') router.replace('/(tabs)/groups');
          else if (action === 'block') confirmBlockChange(value === 'block');
          else if (action === 'search') openSearch();
          else if (action === 'share') { setShareContent(encodeSystemPayload(SYS.profileShareLink, { kind: 'plaza', plazaId: info.plazaId, name: info.name })); openShare(); }
          else if (action === 'join') joinAndOpen();
          else if (action === 'leave') Alert.alert('Leave plaza?', 'Stop receiving new messages. Local history is retained.', [{ text: 'Cancel', style: 'cancel' }, { text: 'Leave', style: 'destructive', onPress: () => void act(async () => { await leave(info.plazaId); router.replace('/(tabs)/groups'); }) }]);
          else if (action === 'nickname' && typeof value === 'string') void act(async () => { const next = value.trim().slice(0, 40) || 'Anonymous'; if (nativeJoined ?? joined) await join(info, next); setNickname(next); });
        }} /> : (<>        <Text selectable numberOfLines={2} style={[styles.title, { color: theme.text, fontFamily: Fonts.rounded }]}>
          {formatPlazaName(info.name)}
        </Text>
        {!editingNickname ? <Pressable accessibilityRole="button" accessibilityLabel="Edit your nickname in this plaza"
          onPress={() => { setNickname(existing?.nickname ?? nickname); setEditingNickname(true); }} style={styles.nicknameLine}>
          <Text numberOfLines={1} style={[styles.nicknameLineText, { color: theme.textSecondary }]}>Your plaza nickname · {existing?.nickname || nickname || 'Anonymous'}</Text>
          <Text style={{ color: theme.tint, fontSize: 13, fontWeight: '600' }}>Edit</Text>
        </Pressable> : <View style={styles.nicknameEditor}>
          <TextInput accessibilityLabel="Plaza nickname" autoFocus value={nickname} onChangeText={setNickname} maxLength={40}
            placeholder="Anonymous" placeholderTextColor={theme.textSecondary} returnKeyType="done" onSubmitEditing={saveNickname}
            style={[styles.nicknameInput, { color: theme.text, backgroundColor: theme.backgroundElement, borderColor: theme.border }]} />
          <Pressable accessibilityRole="button" accessibilityLabel="Cancel nickname editing" onPress={() => { setNickname(existing?.nickname ?? 'Anonymous'); setEditingNickname(false); }} style={styles.iconAction}>
            <CloseIcon size={18} color={theme.textSecondary} />
          </Pressable>
          <Pressable accessibilityRole="button" disabled={busy} onPress={saveNickname} style={[styles.saveAction, { backgroundColor: theme.tint, opacity: busy ? 0.55 : 1 }]}>
            <Text style={[styles.saveText, { color: theme.textOnAccent }]}>Save</Text>
          </Pressable>
        </View>}

      <ProfileTransitionPhase start={0.16} end={0.58}><ProfileActionRow items={[
        { key: 'message', label: 'Message', icon: 'message', disabled: !joined || blocked, onPress: () => router.push({ pathname: '/plaza/[plazaId]', params: { plazaId: info.plazaId } }) },
        { key: 'block', label: blocked ? 'Unblock' : 'Block', icon: 'block', destructive: !blocked, disabled: !activeIdentity || busy, onPress: toggleBlock },
        { key: 'search', label: 'Search', icon: 'search', disabled: !existing, onPress: openSearch },
        { key: 'share', label: 'Share', icon: 'share', onPress: () => {
          setShareContent(encodeSystemPayload(SYS.profileShareLink, { kind: 'plaza', plazaId: info.plazaId, name: info.name }));
          openShare();
        } },
        { key: 'leave', label: 'Leave', icon: 'leave', destructive: true, disabled: !joined || busy, onPress: () => Alert.alert('Leave plaza?', 'Stop receiving new messages. Local history is retained.', [
          { text: 'Cancel', style: 'cancel' },
          { text: 'Leave', style: 'destructive', onPress: () => void act(async () => { await leave(info.plazaId); router.replace('/(tabs)/groups'); }) },
        ]) },
      ]} /></ProfileTransitionPhase>
      {!joined ? <AppButton title={blocked ? 'Unblock plaza to join' : busy ? 'Joining…' : existing ? 'Rejoin plaza' : 'Join plaza'} disabled={busy || blocked}
        onPress={joinAndOpen} /> : null}

      <ProfileTransitionPhase start={0.32} end={0.88}><ProfileInfoCard>
        <ProfileInfoRow label="Plaza ID"><View style={styles.idTools}>
          <Text selectable numberOfLines={1} style={[styles.infoValue, { color: theme.text, fontFamily: Fonts.mono }]}>{info.plazaId.slice(0, 8)}</Text>
          <Pressable accessibilityRole="button" accessibilityLabel="Copy plaza ID" onPress={() => void Clipboard.setStringAsync(info.plazaId)} hitSlop={8} style={styles.iconAction}>
            <CopyIcon size={18} color={theme.tint} />
          </Pressable>
        </View></ProfileInfoRow>
        <ProfileInfoRow label="Type"><Text style={[styles.infoValue, { color: theme.textSecondary }]}>Public · Anonymous · UDP</Text></ProfileInfoRow>
        <ProfileInfoRow label="Delivery"><Text style={[styles.infoValue, { color: theme.textSecondary }]}>No approval or retry</Text></ProfileInfoRow>
      </ProfileInfoCard></ProfileTransitionPhase>

      {source === 'discover' ? <View style={[styles.card, { backgroundColor: theme.backgroundElement, borderColor: theme.border }]}>
        <Pressable accessibilityRole="button" accessibilityState={{ expanded: showUdpAnnouncement }} onPress={() => setShowUdpAnnouncement((value) => !value)} style={styles.cardHeader}>
          <View style={{ flex: 1 }}>
            <Text style={[styles.sectionTitle, { color: theme.text }]}>UDP announcement</Text>
            <Text style={[styles.helper, { color: theme.textSecondary }]}>Public plaza discovery packet</Text>
          </View>
          {showUdpAnnouncement ? <ChevronDownIcon size={20} color={theme.textSecondary} /> : <ChevronRightIcon size={20} color={theme.textSecondary} />}
        </Pressable>
        {showUdpAnnouncement ? <>
          <AnnouncementField label="Type" value="Plaza advert · UDP" />
          <AnnouncementField label="Version" value="1" />
          <AnnouncementField label="Plaza ID" value={info.plazaId} />
          <AnnouncementField label="Name" value={info.name} />
          <AnnouncementField label="Nickname" value={discovered.find((item) => item.plazaId === info.plazaId)?.nickname ?? '—'} />
        </> : null}
      </View> : null}

      <View style={[styles.card, { backgroundColor: theme.backgroundElement, borderColor: theme.border }]}>
        <Pressable accessibilityRole="button" accessibilityState={{ expanded: showQr }} onPress={() => setShowQr((value) => !value)} style={styles.cardHeader}>
          <View style={styles.inviteTitle}>
            <QrCodeIcon size={20} color={theme.tint} />
            <View style={{ flex: 1 }}>
              <Text style={[styles.sectionTitle, { color: theme.text }]}>Plaza invite</Text>
              <Text style={[styles.helper, { color: theme.textSecondary }]}>Tap to {showQr ? 'hide' : 'show'} QR code</Text>
            </View>
          </View>
          {showQr ? <ChevronDownIcon size={20} color={theme.textSecondary} /> : <ChevronRightIcon size={20} color={theme.textSecondary} />}
        </Pressable>
        {showQr ? (
          <>
            <View style={styles.qrWrap}><QRCode value={invite} size={196} /></View>
            <View style={styles.inviteActions}>
              <Pressable accessibilityRole="button" onPress={() => void Share.share({ message: invite })} style={[styles.secondaryAction, { backgroundColor: theme.backgroundSelected }]}>
                <Text style={{ color: theme.text, fontWeight: '600' }}>Share invite</Text>
              </Pressable>
              <Pressable accessibilityRole="button" onPress={() => void Clipboard.setStringAsync(invite)} style={[styles.secondaryAction, { backgroundColor: theme.backgroundSelected }]}>
                <Text style={{ color: theme.text, fontWeight: '600' }}>Copy invite</Text>
              </Pressable>
            </View>
          </>
        ) : null}
      </View>

      <View style={[styles.note, { backgroundColor: theme.backgroundElement }]}>
        <Text style={[styles.noteTitle, { color: theme.text }]}>About this plaza</Text>
        <Text selectable style={[styles.helper, { color: theme.textSecondary }]}>
          Public messages use UDP. Joining has no approval, and messages are not retried or caught up later. Anonymity applies to message identity, not network addresses or attachment metadata.
        </Text>
      </View>

</>)}

      {existing ? <>
        <ProfileSectionTitle>Plaza content</ProfileSectionTitle>
        <ProfileTabs tabs={[{ key: 'photos', label: 'Photos' }, { key: 'media', label: 'Media' }, { key: 'files', label: 'Files' }]}
          value={activeTab} onChange={setActiveTab} />
        <ProfileTabPanel active={activeTab === 'photos'}>
          <ProfileAttachments items={photos} empty="No plaza photos on this device." layout="grid" />
        </ProfileTabPanel>
        <ProfileTabPanel active={activeTab === 'media'}>
          <ProfileAttachments items={media} empty="No plaza media on this device." layout="grid" />
        </ProfileTabPanel>
        <ProfileTabPanel active={activeTab === 'files'}>
          <ProfileAttachments items={files} empty="No plaza files on this device." />
        </ProfileTabPanel>
      </> : null}

      {existing ? <View style={styles.manage}>
        {!joined ? <AppButton title="View local history" variant="secondary" onPress={() => router.push({ pathname: '/plaza/[plazaId]', params: { plazaId: info.plazaId } })} /> : null}
        <AppButton title="Clear local history" variant="secondary" disabled={busy} onPress={() => Alert.alert('Clear local history?', 'Only this phone’s plaza messages will be removed. They cannot be downloaded again.', [
          { text: 'Cancel', style: 'cancel' },
          { text: 'Clear history', style: 'destructive', onPress: () => void act(() => clear(info.plazaId)) },
        ])} />
      </View> : null}

      {error && Platform.OS !== 'android' ? <Text selectable style={{ color: theme.danger }}>{error}</Text> : null}
    </ProfileTransitionFrame>
  </>;
}

const styles = StyleSheet.create({
  content: { padding: Spacing.four, gap: Spacing.three },
  title: { fontSize: 23, fontWeight: '700', textAlign: 'center' },
  nicknameLine: { alignSelf: 'stretch', minHeight: 36, flexDirection: 'row', alignItems: 'center', justifyContent: 'center', gap: Spacing.two },
  nicknameLineText: { maxWidth: '85%', fontSize: 13, textAlign: 'center' },
  nicknameEditor: { alignSelf: 'stretch', flexDirection: 'row', alignItems: 'center', gap: Spacing.one },
  idTools: { flexDirection: 'row', alignItems: 'center', gap: Spacing.one },
  infoValue: { maxWidth: '100%', flexShrink: 1, fontSize: 13, textAlign: 'right' },
  card: { borderRadius: 16, borderWidth: StyleSheet.hairlineWidth, padding: Spacing.three, gap: Spacing.two },
  cardHeader: { minHeight: 32, flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', gap: Spacing.two },
  sectionTitle: { fontSize: 16, fontWeight: '700' },
  iconAction: { width: 36, height: 36, alignItems: 'center', justifyContent: 'center' },
  nicknameInput: { minHeight: 48, paddingHorizontal: 12, borderRadius: 10, borderWidth: StyleSheet.hairlineWidth, fontSize: 16 },
  helper: { fontSize: 13, lineHeight: 19 },
  saveAction: { minHeight: 42, borderRadius: 10, alignItems: 'center', justifyContent: 'center' },
  saveText: { fontSize: 14, fontWeight: '700' },
  inviteTitle: { flexDirection: 'row', alignItems: 'center', gap: Spacing.two, flex: 1 },
  qrWrap: { alignSelf: 'center', backgroundColor: '#FFFFFF', padding: 14, borderRadius: 14 },
  inviteActions: { flexDirection: 'row', gap: Spacing.two },
  secondaryAction: { minHeight: 42, flex: 1, borderRadius: 10, alignItems: 'center', justifyContent: 'center' },
  endpointRow: { minHeight: 28, flexDirection: 'row', justifyContent: 'space-between', alignItems: 'center', gap: Spacing.two },
  note: { borderRadius: 14, padding: Spacing.three, gap: 6 },
  noteTitle: { fontSize: 14, fontWeight: '700' },
  manage: { gap: Spacing.two },
  id: { fontSize: 11, textAlign: 'center' },
});

function AnnouncementField({ label, value }: { label: string; value: string }) {
  const theme = useTheme();
  return <View style={styles.endpointRow}>
    <Text style={{ color: theme.textSecondary, fontSize: 13 }}>{label}</Text>
    <Text selectable style={{ color: theme.text, fontSize: 13, fontFamily: Fonts.mono, flexShrink: 1, textAlign: 'right' }}>{value}</Text>
  </View>;
}
