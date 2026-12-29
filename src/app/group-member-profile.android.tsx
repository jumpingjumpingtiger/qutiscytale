import { router, useLocalSearchParams } from 'expo-router';
import { NativeHostedPage } from '@/components/native-hosted-page';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { createConversationId } from '@/utils/ids';
import { openP2pChatNative } from '@/utils/chat-open';
import { useNativeDetail } from '@/components/native-detail';

export default function GroupMemberProfileAndroidScreen() {
  const params = useLocalSearchParams<{ groupId?: string; memberGrantPublicKey?: string }>();
  return <GroupMemberProfileContent groupId={params.groupId} memberGrantPublicKey={params.memberGrantPublicKey} />;
}

export function GroupMemberProfileContent({ groupId = '', memberGrantPublicKey = '' }: {
  groupId?: string; memberGrantPublicKey?: string;
}) {
  const detail = useNativeDetail();
  const theme = useTheme();
  const { activeIdentity } = useApp();

  return (
    <>
      <NativeHostedPage
        kind="member-profile"
        style={{ flex: 1 }}
        model={JSON.stringify({ groupId, memberGrantPublicKey, palette: theme })}
        onAction={({ nativeEvent }) => {
          if (nativeEvent.action === 'back') { if (detail) detail.close(); else router.back(); }
          else if (nativeEvent.action === 'message' && nativeEvent.identityId && activeIdentity) {
            void createConversationId(activeIdentity.identityId, nativeEvent.identityId).then((conversationId) =>
              openP2pChatNative(conversationId, { from: 'contacts' }));
          }
        }}
      />
    </>
  );
}
