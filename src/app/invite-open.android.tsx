import { router, useLocalSearchParams } from 'expo-router';
import { NativeHostedPage } from '@/components/native-hosted-page';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { openGroupChatNative } from '@/utils/chat-open';

export default function InviteOpenAndroidScreen() {
  const theme = useTheme();
  const { payload: raw } = useLocalSearchParams<{ payload?: string }>();
  const { activeIdentity, refresh } = useApp();
  let payloadJson = '';
  try { payloadJson = raw ? decodeURIComponent(raw) : ''; } catch { payloadJson = ''; }
  return <>
    <NativeHostedPage kind="invite" style={{ flex: 1 }} model={JSON.stringify({ payloadJson, palette: theme })}
      onAction={({ nativeEvent }) => {
        if (nativeEvent.action === 'join-complete') {
          void refresh().catch(() => undefined).finally(() => router.replace('/(tabs)/discover'));
        } else if (nativeEvent.action === 'open' && nativeEvent.groupId && activeIdentity) {
          openGroupChatNative(nativeEvent.groupId, {
            from: 'groups',
          });
        }
      }} />
  </>;
}
