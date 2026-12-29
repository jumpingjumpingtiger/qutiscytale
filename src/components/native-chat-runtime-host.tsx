import { useCallback, useEffect, useLayoutEffect, useMemo, useState, useSyncExternalStore } from 'react';
import { requireNativeModule } from 'expo';
import { Platform, Share } from 'react-native';
import { AppAlert as Alert } from '@/components/app-alert';
import { useGlobalSearchParams, usePathname, useRouter } from 'expo-router';
import { useApp } from '@/providers/app-provider';
import { useTheme } from '@/hooks/use-theme';
import { useNativeProfileMediaActions, type NativeProfileMediaAction } from '@/hooks/use-native-profile-media-actions';
import { useNativeProfileActions, type NativeProfileCommand } from '@/hooks/use-native-profile-actions';
import type { GroupMenuAction } from '@/components/group-overflow-menu';
import { ProfileShareSheet } from '@/components/profile-share-sheet';
import { NativeDetailHost } from '@/components/native-detail';
import { ShareTargetsContent } from '@/app/share-targets.android';
import { InviteSendContent } from '@/app/invite-send.android';
import { ChatSearchContent } from '@/app/chat-search.android';
import { GroupMembersContent } from '@/app/group-members.android';
import { GroupInviteQrContent } from '@/app/group-invite-qr.android';
import { pickAndSendChatAttachmentsNative } from '@/services/chat-files';
import { stageProfileForwardBatch } from '@/services/profile-forward-batch';
import { repo } from '@/db/repository';
import { createGroupDiscoverPayload, leaveGroupNative } from '@/services/groups';
import type { ChatReplyRef, Group } from '@/types/models';
import {
  getNativeChatHostState, subscribeNativeChatHost, finishNativeChatHostClose, setNativeChatEntryPath, presentNativeChat,
  type NativeChatHostTarget, setNativeChatRuntimeContext, restoreNativeChatHost, adoptNativeChatHost, markNativeChatHostOpen,
} from '@/utils/native-chat-host';

const nativeChatModule = Platform.OS === 'android' ? requireNativeModule<{
  addListener(name: 'onNativeChatEvent', callback: (event: { name: string; sessionId: number; payload: NativeChatHostTarget & NativeProfileCommand & NativeProfileMediaAction & Record<string, unknown> }) => void): { remove(): void };
  clearNativeChatHistory: (id: number) => Promise<void>;
  closeNativeChat: (id: number) => Promise<void>;
  buildGroupDiscoverQrPayload: (groupId: string, ttlMs?: number) => Promise<string>;
  attachNativeChatBusiness: (id: number) => Promise<void>;
  detachNativeChatBusiness: (id: number) => Promise<void>;
  replyFromNativeChatMessage: (id: number, messageId: string) => Promise<boolean>;
  clearNativeChatReply: (id: number) => Promise<void>;
}>('ChatThread') : null;

function useNativeOriginKey(): string {
  const pathname = usePathname();
  const params = useGlobalSearchParams();
  const entries = Object.keys(params).sort().map((key) => [key, params[key]]);
  return entries.length ? `${pathname}?${JSON.stringify(entries)}` : pathname;
}

/** Expo keeps route/UI boundaries; Android NativeChatRuntime owns the visible session and chat state. */
export function NativeChatRuntimeHost() {
  const pathname = useNativeOriginKey();
  const router = useRouter();
  const { activeIdentity, groups, refresh, refreshBadges } = useApp();
  const theme = useTheme();
  const [menu, setMenu] = useState<{ target: NativeChatHostTarget; action: string } | null>(null);
  const [menuGroupSnapshot, setMenuGroupSnapshot] = useState<{ ownerId: string; group: Group } | null>(null);
  const [recipientPage, setRecipientPage] = useState<
    { kind: 'share'; content?: string; title: string; attachmentBatch?: string } |
    { kind: 'invite'; groupId: string; mode: 'contact' | 'group' } |
    { kind: 'search'; conversationId: string; title: string } |
    { kind: 'members' | 'qr'; groupId: string } | null
  >(null);
  const [profileShare, setProfileShare] = useState<{ title: string; content: string } | null>(null);
  const handleProfileCommand = useNativeProfileActions(null);
  const handleProfileMedia = useNativeProfileMediaActions(null);
  const handleNativeAttach = useCallback(async (payload: Record<string, unknown>) => {
    const state = getNativeChatHostState();
    const action = payload.action;
    if (!state.target || state.target.mode === 'profile' || !['gallery', 'video_gallery', 'audio', 'file', 'camera'].includes(String(action))) return;
    try {
      const replyTo = typeof payload.replyToJson === 'string' && payload.replyToJson
        ? JSON.parse(payload.replyToJson) as ChatReplyRef
        : null;
      const count = await pickAndSendChatAttachmentsNative(
        action as 'gallery' | 'video_gallery' | 'audio' | 'file' | 'camera',
        state.target.conversationId,
        replyTo,
      );
      if (count === null) Alert.alert('Attachment unavailable', 'The native attachment picker is not available.');
      else if (count > 0 && state.target.sessionId != null) {
        if (!nativeChatModule) throw new Error('Android native chat module is unavailable.');
        await nativeChatModule.clearNativeChatReply(state.target.sessionId);
      }
    } catch (error) {
      Alert.alert('Attachment failed', error instanceof Error ? error.message : 'Could not select or send the attachment.');
    }
  }, []);
  const handleNativeLongPress = useCallback((payload: Record<string, unknown>) => {
    if (payload.action !== 'forward') return;
    const uri = typeof payload.fileUri === 'string' ? payload.fileUri.trim() : '';
    const name = typeof payload.fileName === 'string' ? payload.fileName.trim() : '';
    const mime = typeof payload.fileMime === 'string' ? payload.fileMime.trim() : '';
    const isFile = payload.kind === 'file' || !!name || !!payload.mediaKind;
    if (isFile) {
      if (!uri) {
        Alert.alert('Not ready', 'This attachment is not stored on this device yet.');
        return;
      }
      const token = stageProfileForwardBatch([{ uri, name: name || 'Attachment', mime: mime || 'application/octet-stream' }]);
      setRecipientPage({ kind: 'share', attachmentBatch: token, title: `Forward ${name || 'Attachment'}` });
      return;
    }
    const content = typeof payload.text === 'string' ? payload.text.trim() : '';
    if (content) setRecipientPage({ kind: 'share', content, title: 'Forward message' });
  }, []);
  const menuGroupId = menu?.target.conversationId.startsWith('group:') ? menu.target.conversationId.slice(6) : null;
  const menuGroup = menuGroupId
    ? (Platform.OS === 'android' ? null : groups.find((group) => group.groupId === menuGroupId))
      ?? (menuGroupSnapshot !== null && menuGroupSnapshot.ownerId === activeIdentity?.identityId && menuGroupSnapshot.group.groupId === menuGroupId
        ? menuGroupSnapshot.group
        : null)
    : null;
  useEffect(() => {
    let live = true;
    if (menuGroupId) {
      void repo.getGroupNative(menuGroupId).then((group) => {
        if (live && group && activeIdentity?.identityId) setMenuGroupSnapshot({ ownerId: activeIdentity.identityId, group });
      });
    }
    return () => { live = false; };
  }, [activeIdentity?.identityId, menuGroupId]);
  const menuActions = useMemo<GroupMenuAction[]>(() => {
    if (!menu) return [];
    const groupId = menuGroupId;
    const actions: GroupMenuAction[] = [
      { key: 'search', icon: '🔍', label: 'Search messages', onPress: () => setRecipientPage({ kind: 'search', conversationId: menu.target.conversationId, title: menu.target.title || menuGroup?.groupName || 'Chat' }) },
      { key: 'clear', icon: '⌫', label: 'Clear chat history', destructive: true, onPress: () => Alert.alert('Clear chat history?', 'All messages in this chat will be removed from this device. Other participants’ copies are not affected.', [
        { text: 'Cancel', style: 'cancel' },
        { text: 'Clear', style: 'destructive', onPress: () => void (async () => {
          try {
            if (menu.target.sessionId == null || !nativeChatModule) throw new Error('Native chat session is unavailable');
            await nativeChatModule.clearNativeChatHistory(menu.target.sessionId);
            await refreshBadges();
            setMenu(null);
          } catch (error) { Alert.alert('Could not clear chat', error instanceof Error ? error.message : String(error)); }
        })() },
      ]) },
    ];
    if (groupId) actions.push(
      { key: 'members', icon: '👥', label: 'Members', onPress: () => setRecipientPage({ kind: 'members', groupId }) },
      { key: 'qr', icon: 'QR', label: 'QR', onPress: () => setRecipientPage({ kind: 'qr', groupId }) },
      { key: 'invite', icon: '+', label: 'Invite', onPress: () => Alert.alert('Invite', 'Send a join-link message to a contact or into another group chat.', [
        { text: 'Contacts', onPress: () => setRecipientPage({ kind: 'invite', groupId, mode: 'contact' }) },
        { text: 'Group', onPress: () => setRecipientPage({ kind: 'invite', groupId, mode: 'group' }) },
        { text: 'Cancel', style: 'cancel' },
      ]) },
      { key: 'share', icon: '↗', label: 'Share', onPress: () => void (async () => {
        try {
          const payload = Platform.OS === 'android'
            ? JSON.parse(await nativeChatModule?.buildGroupDiscoverQrPayload(groupId!) ?? 'null')
            : menuGroup && activeIdentity
              ? await createGroupDiscoverPayload({ group: menuGroup, hostIdentityId: activeIdentity.identityId })
              : null;
          if (!payload) throw new Error('Group share is unavailable');
          await Share.share({ message: JSON.stringify(payload) });
        } catch (error) { Alert.alert('Share failed', error instanceof Error ? error.message : 'Could not share this group.'); }
      })() },
      { key: 'leave', icon: '×', label: 'Leave group', destructive: true, onPress: () => {
        if (!activeIdentity || menu.target.sessionId == null) return;
        const leaveTarget = menu.target;
        Alert.alert('Leave group', `Leave “${menuGroup?.groupName || menu.target.title || 'Group'}”?`, [
          { text: 'Cancel', style: 'cancel' },
          { text: 'Leave Group', style: 'destructive', onPress: () => void (async () => {
            try {
              await leaveGroupNative({ groupId, selfIdentityId: activeIdentity.identityId });
              await refresh();
              if (!nativeChatModule) throw new Error('Android native chat module is unavailable.');
              await nativeChatModule.closeNativeChat(leaveTarget.sessionId!);
              // The native window restores its existing underlay on close.
            } catch (error) { Alert.alert('Leave failed', error instanceof Error ? error.message : 'Could not leave this group. Try again.'); }
          })() },
        ]);
      } },
    );
    return actions;
  }, [activeIdentity, menu, menuGroup, menuGroupId, refresh, refreshBadges, router]);
  useEffect(() => {
    if (!menu) return;
    const action = menuActions.find(item => item.key === menu.action);
    let cancelled = false;
    queueMicrotask(() => {
      if (cancelled) return;
      setMenu(null);
      action?.onPress();
    });
    return () => { cancelled = true; };
  }, [menu, menuActions]);
  useLayoutEffect(() => {
    setNativeChatRuntimeContext({
      entryPath: pathname, selfIdentityId: activeIdentity?.identityId ?? '', selfNickname: activeIdentity?.nickname ?? 'Me',
      selfAvatarId: activeIdentity?.avatarId ?? 1,
      palette: { ...theme, backgroundColor: theme.background, textColor: theme.text,
        composerBackground: theme.backgroundElement, composerField: theme.backgroundElement,
        senderColor: theme.tint, borderColor: theme.border },
    });
  }, [activeIdentity, theme, pathname]);
  useEffect(() => {
    if (Platform.OS !== 'android') return;
    const native = nativeChatModule;
    if (!native) throw new Error('Android native chat module is unavailable.');
    const subscription = native.addListener('onNativeChatEvent', (event) => {
      if (event.name === 'onNativeWindowOpened') markNativeChatHostOpen(undefined, event.sessionId);
      if (event.name === 'onNativeWindowClosed') finishNativeChatHostClose(undefined, event.sessionId);
      if (event.name === 'onNativeProfileMediaAction') void handleProfileMedia(event.payload);
      if (event.name === 'onNativeChatRestored') restoreNativeChatHost(event.payload);
      if (event.name === 'onNativeChatIntent') adoptNativeChatHost(event.payload);
      if (event.name === 'onNativeOpenChat' && typeof event.payload.conversationId === 'string') presentNativeChat({ ...event.payload, from: 'chat' });
      if (event.name === 'onHeaderMenu') {
        const target = getNativeChatHostState().target;
        if (target && target.mode !== 'profile' && (target.sessionId == null || target.sessionId === event.sessionId)) {
          setMenu({ target, action: String(event.payload.action ?? "") });
        }
      }
      if (event.name === 'onNativeReadCommitted') void refreshBadges();
      if (event.name === 'onNativeProfileAction') void handleProfileCommand(event.payload);
      if (event.name === 'onNativeShare' && typeof event.payload.content === 'string') {
        setProfileShare({
          title: typeof event.payload.title === 'string' ? event.payload.title : 'Profile',
          content: event.payload.content,
        });
      }
      if (event.name === 'onAttach') {
        const target = getNativeChatHostState().target;
        if (target && target.mode !== 'profile' && (target.sessionId == null || target.sessionId === event.sessionId)) {
          void handleNativeAttach(event.payload);
        }
      }
      if (event.name === 'onNativeSendError') {
        const target = getNativeChatHostState().target;
        if (target && target.mode !== 'profile' && (target.sessionId == null || target.sessionId === event.sessionId)) {
          Alert.alert('Send failed', typeof event.payload.message === 'string' ? event.payload.message : 'Message could not be sent');
        }
      }
      if (event.name === 'onNativeSessionError') {
        const target = getNativeChatHostState().target;
        if (target && target.sessionId === event.sessionId) {
          void native.closeNativeChat(event.sessionId);
          Alert.alert('Chat unavailable', typeof event.payload.message === 'string' ? event.payload.message : 'This chat could not be opened.');
        }
      }
      if (event.name === 'onLongPress') {
        if (event.payload.action === 'reply') {
          const target = getNativeChatHostState().target;
          const messageId = typeof event.payload.id === 'string' ? event.payload.id : '';
          if (target?.sessionId === event.sessionId && messageId) {
            void native.replyFromNativeChatMessage(event.sessionId, messageId).then((handled) => {
              if (!handled) Alert.alert('Reply unavailable', 'This message cannot be replied to.');
            }).catch((error: unknown) => Alert.alert('Reply failed', error instanceof Error ? error.message : 'Could not reply to this message.'));
          }
        } else handleNativeLongPress(event.payload);
      }
    });
    return () => subscription.remove();
  }, [refreshBadges, handleProfileCommand, handleProfileMedia, handleNativeAttach, handleNativeLongPress]);
  useEffect(() => { setNativeChatEntryPath(pathname); }, [pathname]);
  const state = useSyncExternalStore(subscribeNativeChatHost, getNativeChatHostState, getNativeChatHostState);
  if (Platform.OS !== 'android') return null;
  return <>
    {state.target && state.target.mode !== 'profile' && <>
      <Session key={state.target.sessionId ?? state.target.conversationId} target={state.target} />
    </>}
    {recipientPage && <NativeDetailHost binding={{
      close: () => setRecipientPage(null),
      handoff: (to) => { setRecipientPage(null); if (typeof to === 'function') to(); else router.push(to); },
      open: () => undefined,
      migrationScan: false,
    }}>
      {recipientPage.kind === 'share' ? <ShareTargetsContent params={recipientPage} />
        : recipientPage.kind === 'invite' ? <InviteSendContent params={recipientPage} />
        : recipientPage.kind === 'search' ? <ChatSearchContent params={recipientPage} />
        : recipientPage.kind === 'members' ? <GroupMembersContent groupId={recipientPage.groupId} />
        : <GroupInviteQrContent groupId={recipientPage.groupId} />}
    </NativeDetailHost>}
    <ProfileShareSheet
      visible={profileShare !== null}
      title={profileShare?.title ?? ''}
      content={profileShare?.content ?? ''}
      onClose={() => setProfileShare(null)}
    />
  </>;
}

function Session({ target }: { target: NativeChatHostTarget }) {
  useEffect(() => {
    const id = target.sessionId;
    if (id == null || Platform.OS !== 'android') return;
    if (!nativeChatModule) throw new Error('Android native chat module is unavailable.');
    void nativeChatModule.attachNativeChatBusiness(id);
    return () => { void nativeChatModule.detachNativeChatBusiness(id); };
  }, [target.sessionId]);
  return null;
}
