import { useLocalSearchParams } from 'expo-router';
import { useState } from 'react';
import { Vibration } from 'react-native';
import { NativeHostedPage } from '@/components/native-hosted-page';
import { useTheme } from '@/hooks/use-theme';

export default function GroupInviteQrAndroidScreen() {
  const { groupId } = useLocalSearchParams<{ groupId: string }>();
  return <GroupInviteQrContent groupId={groupId} />;
}

export function GroupInviteQrContent({ groupId }: { groupId?: string }) {
  const theme = useTheme();
  const [copied, setCopied] = useState(false);
  return <NativeHostedPage kind="migration" style={{ flex: 1 }} model={JSON.stringify({
    palette: theme,
    title: 'Group invite',
    nativeGroupId: groupId ?? '',
    status: groupId ? 'Preparing invite QR…' : 'Missing group',
    busy: !!groupId,
    error: !groupId,
    actions: groupId ? [{ id: 'copyNativeQr', label: copied ? 'Copied' : 'Copy invite JSON' }] : [],
  })} onAction={({ nativeEvent }) => {
    if (nativeEvent.id !== 'copyNativeQr') return;
    Vibration.vibrate(12);
    setCopied(true);
    setTimeout(() => setCopied(false), 1400);
  }} />;
}
