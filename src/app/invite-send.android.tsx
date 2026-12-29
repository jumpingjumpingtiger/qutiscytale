import { router, useLocalSearchParams } from 'expo-router';
import { useNativeDetail } from '@/components/native-detail';
import { NativeHostedPage } from '@/components/native-hosted-page';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';

export default function InviteSendAndroidScreen() {
  const params = useLocalSearchParams<{ groupId?: string; mode?: string }>();
  return <InviteSendContent params={params} />;
}

export function InviteSendContent({ params: { groupId, mode } }: { params: { groupId?: string; mode?: string } }) {
  const detail = useNativeDetail();
  const close = () => { if (detail) detail.close(); else router.back(); };
  const theme = useTheme();
  const { activeIdentity, refresh } = useApp();
  const pickMode = mode === 'group' ? 'group' : 'contact';

  return <>
    <NativeHostedPage kind="share" style={{ width: 0, height: 0 }} model={JSON.stringify({
      visible: true,
      fullScreen: true,
      tabs: false,
      scope: `group-invite:${groupId ?? ''}:${pickMode}`,
      mode: 'group-invite',
      nativeRecipients: true,
      targetType: pickMode === 'group' ? 'group' : 'peer',
      ownerId: activeIdentity?.identityId ?? '',
      sourceGroupId: groupId ?? '',
      title: pickMode === 'group' ? 'Invite via group' : 'Invite contact',
      palette: theme,
      enabled: !!groupId && !!activeIdentity,
    })}
      onAction={({ nativeEvent }) => {
        if (nativeEvent.action === 'close') close();
        else if (nativeEvent.action === 'sent') void refresh().catch(() => undefined).finally(close);
      }} />
  </>;
}
