import { useCallback, useMemo, useState } from 'react';
import { Platform } from 'react-native';
import { AppAlert as Alert } from '@/components/app-alert';
import { router } from 'expo-router';
import { type NativeProfileRouteAction, type NativeProfileRouteCommand } from 'chat-thread';
import { NativeHostedPage } from '@/components/native-hosted-page';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { useNativeProfileActions } from '@/hooks/use-native-profile-actions';
import { openGroupChatNative, openP2pChatNative } from '@/utils/chat-open';
import { createConversationId } from '@/utils/ids';
import { getProfileTransition } from '@/utils/profile-transition';
import { clearMemoryGroupKey } from '@/services/group-crypto';
import { clearChatSessionSnapshot, chatCacheKeyForGroup } from '@/utils/chat-session-cache';
import { ProfileShareSheet } from '@/components/profile-share-sheet';

type Props = { kind: 'peer' | 'group'; identityId?: string; groupId?: string; source: string; transitionId?: string };

export function NativeProfileRouteScreen({ kind, identityId = '', groupId = '', source, transitionId }: Props) {
  const theme = useTheme();
  const { activeIdentity, refresh } = useApp();
  const [share, setShare] = useState<{ title: string; content: string } | null>(null);
  const handleProfileAction = useNativeProfileActions(null);
  const origin = useMemo(() => getProfileTransition(transitionId), [transitionId]);

  const openChat = useCallback((target: NativeProfileRouteAction, targetMessageId?: string) => {
    if (target.group || kind === 'group') {
      const id = target.groupId || target.targetId || groupId;
      if (!id) return;
      openGroupChatNative(id, { title: target.title, targetMessageId,
        from: source === 'discover' || source === 'contacts' || source === 'groups' ? source : 'groups' });
      return;
    }
    const id = target.targetId || identityId;
    if (!id || !activeIdentity) return;
    void createConversationId(activeIdentity.identityId, id).then((conversationId) => openP2pChatNative(conversationId, {
      title: target.title,
      targetMessageId,
      from: source === 'contacts' ? 'contacts' : 'chats',
    }));
  }, [activeIdentity, groupId, identityId, kind, source]);

  const onAction = useCallback(({ nativeEvent: event }: { nativeEvent: NativeProfileRouteAction }) => {
    if (event.action === 'back') router.back();
    else if (event.action === 'failed') Alert.alert('Could not load profile', event.message ?? 'Profile is unavailable.');
    else if (event.action === 'groupLeft' && event.groupId) {
      clearMemoryGroupKey(event.groupId);
      clearChatSessionSnapshot(chatCacheKeyForGroup(event.groupId));
      void refresh();
    }
    else if (event.action === 'message') openChat(event);
    else if (event.action === 'share' && event.content) setShare({ title: event.title ?? 'Profile', content: event.content });
    else if (event.action === 'locate' || event.action === 'openMedia') openChat(event, event.messageId);
    else if (event.action === 'openPeer' && event.identityId) {
      if (event.groupId && event.memberGrantPublicKey) {
        router.push({ pathname: '/group-member-profile', params: {
          groupId: event.groupId, memberGrantPublicKey: event.memberGrantPublicKey,
        } } as never);
      } else {
        router.push({ pathname: '/peer-profile', params: {
          identityId: event.identityId, source: 'group-member', groupId: event.groupId ?? '',
        } } as never);
      }
    }
  }, [openChat, refresh]);

  const onProfileAction = useCallback(({ nativeEvent: command }: { nativeEvent: NativeProfileRouteCommand }) => {
    void (async () => {
      await handleProfileAction(command as Parameters<typeof handleProfileAction>[0]);
      if (command.action === 'leave' || command.action === 'deleteContact') router.back();
    })();
  }, [handleProfileAction]);

  if (Platform.OS !== 'android') return null;
  return <>
    <NativeHostedPage
      kind="profile"
      style={{ flex: 1 }}
      model={JSON.stringify({ kind, group: kind === 'group', groupId, identityId, selfNickname: activeIdentity?.nickname ?? '', selfAvatarId: activeIdentity?.avatarId ?? 1, source, palette: theme,
        origin: origin ? { x: origin.x, y: origin.y, width: origin.width, height: origin.height } : null })}
      onAction={onAction}
      onProfileAction={onProfileAction}
    />
    <ProfileShareSheet
      visible={share !== null}
      title={share?.title ?? ''}
      content={share?.content ?? ''}
      onClose={() => setShare(null)}
    />
  </>;
}
