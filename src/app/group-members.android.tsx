import { router, useLocalSearchParams } from 'expo-router';
import { NativeDetailHost, useNativeDetail } from '@/components/native-detail';
import { GroupMemberProfileContent } from '@/app/group-member-profile.android';
import { useState } from 'react';
import { NativeHostedPage } from '@/components/native-hosted-page';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { openGroupChatNative } from '@/utils/chat-open';

export default function GroupMembersAndroidScreen() {
  const { groupId } = useLocalSearchParams<{ groupId: string }>();
  return <GroupMembersContent groupId={groupId} />;
}

export function GroupMembersContent({ groupId }: { groupId?: string }) {
  const detail = useNativeDetail();
  const theme = useTheme();
  const { activeIdentity } = useApp();
  const [memberGrant, setMemberGrant] = useState<{ key: string } | null>(null);

  return (
    <>
      <NativeHostedPage
        kind="members"
        style={{ flex: 1 }}
        model={JSON.stringify({ groupId: groupId ?? '', selfIdentityId: activeIdentity?.identityId ?? '', palette: theme })}
        onAction={({ nativeEvent }) => {
          if (nativeEvent.action === 'back') { if (detail) detail.close(); else router.back(); }
          else if (nativeEvent.action === 'openPeer' && nativeEvent.identityId) {
            setMemberGrant({ key: nativeEvent.memberGrantPublicKey ?? '' });
          } else if (nativeEvent.action === 'approvedAll') {
            const openedGroupId = nativeEvent.groupId ?? groupId;
            if (activeIdentity && openedGroupId) openGroupChatNative(openedGroupId, {
              from: 'groups',
              replace: true,
            });
          }
        }}
      />
      {memberGrant && <NativeDetailHost binding={{
        close: () => setMemberGrant(null),
        handoff: (to) => { setMemberGrant(null); if (typeof to === 'function') to(); else router.push(to); },
        open: () => undefined, migrationScan: false,
      }}>
        <GroupMemberProfileContent groupId={groupId} memberGrantPublicKey={memberGrant.key} />
      </NativeDetailHost>}
    </>
  );
}
