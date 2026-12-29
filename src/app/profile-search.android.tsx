import { router, useLocalSearchParams } from 'expo-router';
import { NativeHostedPage } from '@/components/native-hosted-page';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { createConversationId } from '@/utils/ids';
import { openGroupChatNative, openP2pChatNative } from '@/utils/chat-open';

export default function ProfileSearchAndroidScreen() {
  const params = useLocalSearchParams<{ scope?: string; targetId?: string; title?: string }>();
  const scope = params.scope === 'group' || params.scope === 'plaza' ? params.scope : 'peer';
  const targetId = typeof params.targetId === 'string' ? params.targetId : '';
  const title = typeof params.title === 'string' ? params.title : 'Chat';
  const theme = useTheme();
  const { activeIdentity } = useApp();

  return <NativeHostedPage kind={scope === 'plaza' ? 'plaza-search' : 'profile-search'} style={{ flex: 1 }}
    model={JSON.stringify(scope === 'plaza'
      ? { palette: theme, ownerId: activeIdentity?.identityId ?? '', plazaId: targetId }
      : { visible: true, scope, scopeKey: `${activeIdentity?.identityId ?? ''}:${targetId}:profile-search`,
          ownerId: activeIdentity?.identityId ?? '', targetId, title, palette: theme })}
    onAction={({ nativeEvent: event }) => {
      if (scope === 'plaza' && event.id) {
        router.replace({ pathname: '/plaza/[plazaId]', params: { plazaId: targetId, targetId: event.id } });
      } else if (event.action === 'select' && event.id) {
        if (event.kind === 'member') router.replace({ pathname: '/peer-profile', params: { identityId: event.id, source: 'group-member' } });
        else if (event.kind === 'group') router.replace({ pathname: '/group-profile', params: { groupId: event.id, source: 'contacts' } });
        else {
          router.back();
          requestAnimationFrame(() => {
            if (scope === 'group') openGroupChatNative(targetId, { title, from: 'chat-search' });
            else if (activeIdentity?.identityId) void createConversationId(activeIdentity.identityId, targetId).then((id) =>
              openP2pChatNative(id, { title, from: 'chat-search' }));
          });
        }
      }
    }}
  />;
}
