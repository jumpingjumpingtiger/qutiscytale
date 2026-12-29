import { router, useLocalSearchParams } from 'expo-router';
import { NativeHostedPage } from '@/components/native-hosted-page';
import { NativeProfileRouteScreen } from '@/components/native-profile-route-screen';
import { useApp } from '@/providers/app-provider';
import { useTheme } from '@/hooks/use-theme';
import { createConversationId } from '@/utils/ids';
import { openP2pChatNative } from '@/utils/chat-open';

export default function PeerProfileAndroidScreen() {
  const params = useLocalSearchParams<{
    identityId?: string;
    source?: string;
    groupId?: string;
    memberGrantPublicKey?: string;
    transitionId?: string;
  }>();
  if (params.source !== 'group-member') {
    return (
      <NativeProfileRouteScreen
        kind="peer"
        identityId={typeof params.identityId === 'string' ? params.identityId : ''}
        source={typeof params.source === 'string' ? params.source : 'chat'}
        transitionId={typeof params.transitionId === 'string' ? params.transitionId : undefined}
      />
    );
  }
  return <AndroidGroupMemberProfile groupId={params.groupId} memberGrantPublicKey={params.memberGrantPublicKey} />;
}

function AndroidGroupMemberProfile({ groupId: rawGroupId, memberGrantPublicKey: rawGrantPublicKey }: {
  groupId?: string;
  memberGrantPublicKey?: string;
}) {
  const theme = useTheme();
  const { activeIdentity } = useApp();
  const groupId = typeof rawGroupId === 'string' ? rawGroupId : '';
  const memberGrantPublicKey = typeof rawGrantPublicKey === 'string' ? rawGrantPublicKey : '';
  return (
    <>
      <NativeHostedPage
        kind="member-profile"
        style={{ flex: 1 }}
        model={JSON.stringify({ groupId, memberGrantPublicKey, palette: theme })}
        onAction={({ nativeEvent }) => {
          if (nativeEvent.action === 'back') router.back();
          else if (nativeEvent.action === 'message' && nativeEvent.identityId && activeIdentity) {
            void createConversationId(activeIdentity.identityId, nativeEvent.identityId).then((conversationId) =>
              openP2pChatNative(conversationId, { from: 'contacts' }));
          }
        }}
      />
    </>
  );
}
