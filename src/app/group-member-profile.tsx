import { AppAlert as Alert } from '@/components/app-alert';
import {Stack, router, useLocalSearchParams } from 'expo-router';
import { useEffect, useState } from 'react';
import { StyleSheet, Text, View} from 'react-native';
import { InteractionPressable as Pressable } from '@/components/interaction-pressable';
import * as Clipboard from 'expo-clipboard';
import { useSQLiteContext } from 'expo-sqlite';

import { ProfileTransitionFrame } from '@/components/profile-transition-frame';
import { IdentityAvatar } from '@/components/identity-avatar';
import { ProfileInfoCard, ProfileInfoRow } from '@/components/profile-layout';
import { AppButton } from '@/components/ui';
import { CopyIcon } from '@/components/qr-icons';
import { DEFAULT_AVATAR_ID, normalizeAvatarId } from '@/constants/avatars';
import { Fonts, Spacing } from '@/constants/theme';
import { repo } from '@/db/repository';
import { useBottomSafePadding } from '@/hooks/use-bottom-safe-padding';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { isGroupMemberOnlineForGroup } from '@/services/channel-online';
import { addDiscoveredPeer, sendFriendRequest, upsertDiscoveredContact } from '@/services/messaging';
import { shortShaId } from '@/utils/crypto';
import { createConversationId } from '@/utils/ids';
import { openP2pChat, preloadP2pChat } from '@/utils/chat-open';
import type { Group, GroupMember } from '@/types/models';

export default function GroupMemberProfileScreen() {
  return <GroupMemberProfileScreenRn />;
}

function GroupMemberProfileScreenRn() {
  const theme = useTheme();
  const db = useSQLiteContext();
  const bottomInset = useBottomSafePadding(Spacing.four);
  const { groupId: rawGroupId, memberGrantPublicKey: rawGrantPublicKey, isSelf: rawIsSelf } =
    useLocalSearchParams<{ groupId?: string; memberGrantPublicKey?: string; isSelf?: string }>();
  const groupId = typeof rawGroupId === 'string' ? rawGroupId : '';
  const memberGrantPublicKey = typeof rawGrantPublicKey === 'string' ? rawGrantPublicKey : '';
  const isSelf = rawIsSelf === 'true';
  const { activeIdentity, instance, discoveredPeers, contacts, refresh } = useApp();
  const [group, setGroup] = useState<Group | null>(null);
  const [member, setMember] = useState<GroupMember | null>(null);
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    let cancelled = false;
    void Promise.all([repo.getGroup(db, groupId), repo.listGroupMembers(db, groupId)]).then(([nextGroup, members]) => {
      if (cancelled) return;
      setGroup(nextGroup);
      setMember(members.find((item) => item.grantPublicKey === memberGrantPublicKey) ?? null);
    });
    return () => { cancelled = true; };
  }, [db, groupId, memberGrantPublicKey]);

  const contact = member ? contacts.find((item) => item.identityId === member.identityId) : undefined;
  const isFriend = contact?.status === 'accepted';
  const name = member?.nickname?.trim() || 'Group member';
  const friendNickname = contact?.remark?.trim() || contact?.nickname?.trim();
  const scopedKey = member?.grantPublicKey?.trim() ?? '';
  const scopedId = scopedKey ? shortShaId(`${groupId}:${scopedKey}`) : 'Unavailable';
  const online = !!member && isGroupMemberOnlineForGroup(groupId, member, discoveredPeers, contacts);
  const avatarId = isSelf && member?.identityId === activeIdentity?.identityId
    ? normalizeAvatarId(activeIdentity?.avatarId)
    : DEFAULT_AVATAR_ID;

  async function addContact() {
    if (!member || !activeIdentity || !instance || isSelf) return;
    setBusy(true);
    try {
      const peer = discoveredPeers.find((item) => item.identityId === member.identityId);
      if (peer) {
        await addDiscoveredPeer({ db, selfIdentityId: activeIdentity.identityId,
          selfPublicKey: activeIdentity.publicKey, selfEncPublicKey: activeIdentity.encPublicKey,
          selfNickname: activeIdentity.nickname, selfInstallationId: instance.installationId,
          peer, discoveredPeers });
      } else {
        await upsertDiscoveredContact(db, { identityId: member.identityId, publicKey: member.publicKey,
          nickname: member.nickname, installationId: '' });
        await sendFriendRequest(db, { identityId: member.identityId, selfIdentityId: activeIdentity.identityId,
          selfPublicKey: activeIdentity.publicKey, selfEncPublicKey: activeIdentity.encPublicKey,
          selfNickname: activeIdentity.nickname, selfInstallationId: instance.installationId, discoveredPeers });
      }
      await refresh();
      Alert.alert('Request sent', `Waiting for ${member.nickname} to accept.`);
    } catch (error) {
      Alert.alert('Could not add contact', error instanceof Error ? error.message : String(error));
    } finally { setBusy(false); }
  }

  async function sendPrivateMessage() {
    if (!member || !activeIdentity || !isFriend) return;
    const conversationId = await createConversationId(activeIdentity.identityId, member.identityId);
    await openP2pChat(db, conversationId, { from: 'contacts' });
  }

  return <>
    <Stack.Screen options={{ title: 'Group member', headerShadowVisible: false, headerStyle: { backgroundColor: theme.background } }} />
    <ProfileTransitionFrame title="Group member" avatarId={avatarId}
      contentStyle={[styles.content, { paddingBottom: bottomInset }]}>
      <Text selectable numberOfLines={2} style={[styles.name, { color: theme.text, fontFamily: Fonts.rounded }]}>
        {name}{isFriend && friendNickname ? ` (${friendNickname})` : ''}
      </Text>
      <Text numberOfLines={1} style={[styles.subtitle, { color: theme.textSecondary }]}>
        {group?.groupName ?? 'Group'} · {online ? 'Online' : 'Offline'}
      </Text>
      <ProfileInfoCard>
        <ProfileInfoRow label="Group ID">
          <Text selectable numberOfLines={1} style={[styles.value, { color: theme.text, fontFamily: Fonts.mono }]}>
            {groupId ? shortShaId(groupId) : 'Unavailable'}
          </Text>
        </ProfileInfoRow>
        <ProfileInfoRow label="Member ID in this group">
          <View style={styles.idTools}>
            <Text selectable numberOfLines={1} style={[styles.value, { color: theme.text, fontFamily: Fonts.mono }]}>{scopedId}</Text>
            {scopedKey ? <Pressable accessibilityRole="button" accessibilityLabel="Copy group member ID"
              onPress={() => void Clipboard.setStringAsync(`${groupId}:${scopedKey}`)} hitSlop={8} style={styles.copyButton}>
              <CopyIcon size={18} color={theme.tint} />
            </Pressable> : null}
          </View>
        </ProfileInfoRow>
        <ProfileInfoRow label="Personal identity">
          <Text selectable numberOfLines={1} style={[styles.value, { color: theme.text, fontFamily: Fonts.mono }]}>
            {member?.identityId ? shortShaId(member.identityId) : 'Unavailable'}
          </Text>
        </ProfileInfoRow>
        <ProfileInfoRow label="Personal contact">
          <Text style={[styles.value, { color: isFriend ? theme.tint : theme.textSecondary }]}>
            {isSelf ? 'You' : isFriend ? `Friend · ${friendNickname || member?.identityId.slice(0, 8)}` : contact?.status === 'requested' ? 'Request pending' : 'Not added'}
          </Text>
        </ProfileInfoRow>
        <ProfileInfoRow label="Membership">
          <Text style={[styles.value, { color: theme.textSecondary }]}>
            {member ? `Joined ${new Date(member.joinedAt).toLocaleDateString()}` : 'Member record unavailable'}
          </Text>
        </ProfileInfoRow>
      </ProfileInfoCard>
      {!isSelf ? isFriend
        ? <AppButton title="Send message" onPressIn={() => {
            if (!member || !activeIdentity || !isFriend) return;
            void createConversationId(activeIdentity.identityId, member.identityId).then((conversationId) => {
              preloadP2pChat(conversationId, { from: 'contacts' });
            });
          }} onPress={() => void sendPrivateMessage()} />
        : <AppButton title={contact?.status === 'requested' ? 'Request pending' : 'Add contact'} disabled={busy || contact?.status === 'requested' || !member || !activeIdentity || !instance} onPress={() => void addContact()} />
        : null}
      <View style={[styles.note, { backgroundColor: theme.backgroundElement, borderColor: theme.border }]}> 
        <Text style={[styles.noteTitle, { color: theme.text }]}>Group scoped identity</Text>
        <Text style={[styles.noteBody, { color: theme.textSecondary }]}>
          This group member is linked to the verified personal identity shown above. Contact status controls private messaging; group messages remain in this group.
        </Text>
      </View>
    </ProfileTransitionFrame>
  </>;
}

const styles = StyleSheet.create({
  content: { paddingHorizontal: Spacing.four, paddingTop: Spacing.two, paddingBottom: Spacing.four, alignItems: 'center', gap: Spacing.two },
  name: { fontSize: 22, fontWeight: '700', textAlign: 'center' },
  subtitle: { fontSize: 13, textAlign: 'center' },
  value: { fontSize: 13, fontWeight: '600', flexShrink: 1, textAlign: 'right' },
  idTools: { flexDirection: 'row', alignItems: 'center', justifyContent: 'flex-end', gap: Spacing.one, maxWidth: '100%' },
  copyButton: { width: 32, height: 32, alignItems: 'center', justifyContent: 'center' },
  note: { alignSelf: 'stretch', borderRadius: 14, borderWidth: StyleSheet.hairlineWidth, padding: Spacing.three, gap: Spacing.one },
  noteTitle: { fontSize: 14, fontWeight: '700' },
  noteBody: { fontSize: 13, lineHeight: 19 },
});
