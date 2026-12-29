import { memo, useCallback, useEffect, useRef, useState } from 'react';
import type { SQLiteDatabase } from 'expo-sqlite';
import { Image } from 'expo-image';
import { StyleSheet, Text, View } from 'react-native';
import { SwipeLeaveRow } from '@/components/swipe-leave-row';
import { IdentityAvatar } from '@/components/identity-avatar';
import { GroupNameAvatar } from '@/components/group-name-avatar';
import { GroupIcon, PersonIcon } from '@/components/qr-icons';
import { AppButton } from '@/components/ui';
import { DEFAULT_AVATAR_ID } from '@/constants/avatars';
import type { Contact, Conversation, DiscoveredPeer, Group, GroupMember } from '@/types/models';
import { beginChatOpenPerf } from '@/utils/chat-open-perf';
import { openGroupChat, openP2pChat, preloadGroupChatAfterSessionWarm, preloadP2pChatAfterSessionWarm } from '@/utils/chat-open';
import { useTheme } from '@/hooks/use-theme';
import { repo } from '@/db/repository';
import type { Message } from '@/types/models';
import { chatFileKind, chatFileKindGlyph } from '@/services/chat-file-preview';
import { ensureVideoPoster } from '@/services/chat-file-preview';
import { getChatFileProgress, hydrateChatFileProgress, parseChatFileDescriptor, subscribeChatFileUi } from '@/services/chat-files';
import { displayTextFromPlaintext } from '@/services/chat-reply';

function useLatestMediaPreview(db: SQLiteDatabase, conversationId: string, groupId: string | null, updatedAt: number, fallback: string | null,
  senderLabelFor: (message: Message) => string) {
  const theme = useTheme();
  const [preview, setPreview] = useState<{ kind: string; uri: string | null; text: string; sender: string; createdAt: number } | null>(null);
  const [failedImageUri, setFailedImageUri] = useState<string | null>(null);

  useEffect(() => {
    let cancelled = false;
    let loaded = false;
    let loading: Promise<void> | null = null;
    let latest: Message | null = null;
    let descriptor: ReturnType<typeof parseChatFileDescriptor> = null;
    const refresh = async (hydrateFileProgress = false) => {
      if (!loaded) {
        loading ??= (async () => {
          const messages = groupId
            ? await repo.listRecentMessagesForGroup(db, groupId, 1)
            : await repo.listRecentMessagesForConversation(db, conversationId, 1);
          latest = messages[0] ?? null;
          descriptor = latest?.messageType === 'file' ? parseChatFileDescriptor(latest.plaintext) : null;
          loaded = true;
        })();
        await loading;
      }
      if (!latest) {
        if (!cancelled) setPreview({ kind: 'text', uri: null, text: fallback || 'No messages', sender: '', createdAt: updatedAt });
        return;
      }
      if (!descriptor) {
        if (!cancelled) setPreview({ kind: 'text', uri: null, text: displayTextFromPlaintext(latest.plaintext) || fallback || '', sender: senderLabelFor(latest), createdAt: latest.createdAt });
        return;
      }
      // Hydration notifies chat-file subscribers. Only the initial load should
      // read the DB; subscriber refreshes must read the updated cache only.
      if (hydrateFileProgress) await hydrateChatFileProgress(db, [latest.messageId]);
      if (cancelled) return;
      const progress = getChatFileProgress(descriptor.fileId);
      const kind = chatFileKind(descriptor.mime, descriptor.fileName);
      // Incoming files expose their destination URI as soon as a pull starts.
      // Do not bind that still-growing file to Glide: it can fail to decode the
      // partial image and keep showing a blank tile after the transfer finishes
      // (the URI itself does not change). Outgoing images have a separate,
      // already-complete picker preview URI and can render immediately.
      let uri = progress?.previewUri || (progress?.status === 'completed' ? progress.localUri : null) || null;
      if (kind === 'video' && uri) uri = (await ensureVideoPoster({ fileId: descriptor.fileId, videoUri: uri })) || null;
      if (!cancelled) setPreview({ kind, uri, text: '', sender: senderLabelFor(latest), createdAt: latest.createdAt });
    };
    const unsubscribe = subscribeChatFileUi(() => { void refresh(); });
    void refresh(true);
    return () => { cancelled = true; unsubscribe(); };
  }, [conversationId, db, fallback, groupId, senderLabelFor, updatedAt]);

  useEffect(() => {
    setFailedImageUri(null);
  }, [preview?.uri]);

  const fallbackKind = fallback?.startsWith('🖼') ? 'image' : fallback?.startsWith('🎬') ? 'video' : fallback?.startsWith('📎') ? 'file' : null;
  // File messages already carry a stable kind/name preview on the conversation
  // row. Use its tile immediately instead of painting text and replacing that
  // entire subtitle after the async latest-message lookup completes.
  const value = preview ?? (fallbackKind
    ? { kind: fallbackKind, uri: null, text: '', sender: '', createdAt: updatedAt }
    : { kind: 'text', uri: null, text: fallback || 'No messages', sender: '', createdAt: updatedAt });
  const content = value.kind === 'text'
    ? <Text numberOfLines={1} style={[previewStyles.text, { color: theme.textSecondary }]}>
        {value.sender ? <Text style={{ color: theme.text, fontWeight: '600' }}>{value.sender}: </Text> : null}{value.text}
      </Text>
    : <View style={previewStyles.line}>
        {value.uri && value.uri !== failedImageUri ? <Image source={{ uri: value.uri }} contentFit="cover" transition={0} onError={() => setFailedImageUri(value.uri)} style={[previewStyles.image, { backgroundColor: theme.backgroundSelected }]} /> :
          <View style={[previewStyles.fileTile, { backgroundColor: theme.backgroundSelected }]}>
            <Text style={{ fontSize: 18 }}>{chatFileKindGlyph(value.kind as ReturnType<typeof chatFileKind>)}</Text>
          </View>}
        {value.sender ? <Text numberOfLines={1} style={[previewStyles.mediaSender, { color: theme.textSecondary }]}>{value.sender}</Text> : null}
      </View>;
  const time = new Date(value.createdAt).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
  return { content, time };
}

const previewStyles = StyleSheet.create({
  line: { flexDirection: 'row', alignItems: 'center', minHeight: 36 },
  image: { width: 38, height: 32, borderRadius: 6 },
  fileTile: { width: 34, height: 30, alignItems: 'center', justifyContent: 'center', borderRadius: 6 },
  // Reserve the same subtitle height while the async last-message lookup
  // changes the initial text fallback into an image/file preview.
  text: { fontSize: 13, lineHeight: 18, minHeight: 36, textAlignVertical: 'center' },
  mediaSender: { fontSize: 12, marginLeft: 8, flexShrink: 1 },
});

/** Matches tab glyphs: Contacts = person.2, Groups = person.3. */
function ConversationKindIcon({ group, online }: { group: boolean; online: boolean }) {
  const theme = useTheme();
  const color = online ? theme.tint : theme.textSecondary;
  return group ? <GroupIcon size={22} color={color} /> : <PersonIcon size={22} color={color} />;
}

type GroupRowProps = {
  item: Conversation;
  group: Group | undefined;
  groupMembers: GroupMember[];
  online: boolean;
  db: SQLiteDatabase;
  selfId: string | undefined;
  selfNickname: string | undefined;
  lanPresenceActive: boolean;
  discoveredPeers: DiscoveredPeer[];
  contacts: Contact[];
  onLeave: () => void;
  /** Optional open override (defaults to unified `/chat/...`). */
  onOpen?: () => void;
  showKindIcon?: boolean;
};

export const GroupConversationRow = memo(function GroupConversationRow({
  item,
  group,
  groupMembers,
  online,
  db,
  selfId,
  selfNickname,
  lanPresenceActive,
  discoveredPeers,
  contacts,
  onLeave,
  onOpen,
  showKindIcon = false,
}: GroupRowProps) {
  const bound = group?.groupType === 'lan_bound';
  const title = group?.groupName ?? 'Group';
  const groupId = item.groupId!;
  const pressTraceStarted = useRef(false);
  const senderLabelFor = useCallback((message: Message) => {
    if (message.isOutgoing || message.senderIdentityId === selfId) return selfNickname || 'You';
    const member = groupMembers.find((candidate) => candidate.groupId === groupId && candidate.identityId === message.senderIdentityId);
    if (member?.nickname?.trim()) return member.nickname.trim();
    const contact = contacts.find((candidate) => candidate.identityId === message.senderIdentityId);
    return contact?.remark?.trim() || contact?.nickname?.trim() || message.senderIdentityId.slice(0, 8);
  }, [contacts, groupId, groupMembers, selfId, selfNickname]);
  const latestPreview = useLatestMediaPreview(db, item.conversationId, groupId, item.updatedAt, item.lastMessagePreview, senderLabelFor);

  const onPressIn = useCallback(() => {
    // Lab New Chats supplies onOpen and mounts a native thread immediately.
    // Starting SQLite/group prefetch on finger-down competes with the native
    // stack transition and makes the pressed row fade/jank before the push.
    if (onOpen) return;
    beginChatOpenPerf(groupId, 'group');
    pressTraceStarted.current = true;
    preloadGroupChatAfterSessionWarm(db, groupId, {
      group,
      selfId,
      lanPresenceActive,
      discoveredPeers,
      contacts,
    }, 'chats');
  }, [contacts, db, discoveredPeers, group, groupId, lanPresenceActive, onOpen, selfId]);

  const onPress = useCallback(() => {
    if (onOpen) {
      onOpen();
      return;
    }
    if (!pressTraceStarted.current) beginChatOpenPerf(groupId, 'group');
    pressTraceStarted.current = false;
    openGroupChat(
      db,
      groupId,
      { group, selfId, lanPresenceActive, discoveredPeers, contacts },
      'chats'
    );
  }, [contacts, db, discoveredPeers, group, groupId, lanPresenceActive, onOpen, selfId]);

  return (
    <SwipeLeaveRow
      title={title}
      subtitleContent={latestPreview.content}
      meta={latestPreview.time}
      badge={showKindIcon ? undefined : bound ? '🔒 LAN' : 'Group'}
      badgeContent={
        showKindIcon ? <ConversationKindIcon group online={online} /> : undefined
      }
      online={online}
      unreadCount={item.unreadCount}
      leaveLabel="Delete"
      leading={<GroupNameAvatar name={title} size={40} />}
      pressHighlight
      onPressIn={onPressIn}
      onPress={onPress}
      onLeave={onLeave}
    />
  );
});

type P2pRowProps = {
  item: Conversation;
  contact: Contact | undefined;
  selfId: string | undefined;
  selfNickname: string | undefined;
  contacts: Contact[];
  online: boolean;
  notFriend: boolean;
  db: SQLiteDatabase;
  onLeave: () => void;
  onAddFriend: () => void;
  /** Optional open override (defaults to unified `/chat/...`). */
  onOpen?: () => void;
  showKindIcon?: boolean;
};

export const P2pConversationRow = memo(function P2pConversationRow({
  item,
  contact,
  selfId,
  selfNickname,
  contacts,
  online,
  notFriend,
  db,
  onLeave,
  onAddFriend,
  onOpen,
  showKindIcon = false,
}: P2pRowProps) {
  const title =
    contact?.remark || contact?.nickname || item.peerIdentityId?.slice(0, 8) || 'Chat';
  const senderLabelFor = useCallback((message: Message) => {
    if (message.isOutgoing || message.senderIdentityId === selfId) return selfNickname || 'You';
    const senderContact = contacts.find((candidate) => candidate.identityId === message.senderIdentityId);
    return senderContact?.remark?.trim() || senderContact?.nickname?.trim() || contact?.remark?.trim() || contact?.nickname?.trim() || message.senderIdentityId.slice(0, 8);
  }, [contact?.nickname, contact?.remark, contacts, selfId, selfNickname]);
  const latestPreview = useLatestMediaPreview(db, item.conversationId, null, item.updatedAt, item.lastMessagePreview, senderLabelFor);
  const pressTraceStarted = useRef(false);

  const onPressIn = useCallback(() => {
    if (onOpen) return;
    beginChatOpenPerf(item.conversationId, 'p2p');
    pressTraceStarted.current = true;
    preloadP2pChatAfterSessionWarm(db, item.conversationId, { title, from: 'chats' });
  }, [db, item.conversationId, onOpen]);

  const onPress = useCallback(() => {
    if (onOpen) {
      onOpen();
      return;
    }
    if (!pressTraceStarted.current) beginChatOpenPerf(item.conversationId, 'p2p');
    pressTraceStarted.current = false;
    openP2pChat(db, item.conversationId, { title, from: 'chats' });
  }, [db, item.conversationId, onOpen, title]);

  return (
    <SwipeLeaveRow
      title={title}
      subtitleContent={latestPreview.content}
      meta={latestPreview.time}
      badge={showKindIcon ? undefined : 'Chat'}
      badgeContent={showKindIcon ? <ConversationKindIcon group={false} online={online} /> : undefined}
      online={online}
      unreadCount={item.unreadCount}
      leaveLabel="Delete"
      leading={<IdentityAvatar avatarId={DEFAULT_AVATAR_ID} size={40} />}
      pressHighlight
      onPressIn={onPressIn}
      onPress={onPress}
      onLeave={onLeave}
      right={
        notFriend && contact && contact.status !== 'incoming' ? (
          <AppButton
            title="Add"
            variant="secondary"
            style={{ minHeight: 36, paddingHorizontal: 12 }}
            onPress={onAddFriend}
          />
        ) : undefined
      }
    />
  );
});
