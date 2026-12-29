import { useLocalSearchParams } from 'expo-router';
import { useState } from 'react';
import { Vibration } from 'react-native';
import { NativeHostedPage } from '@/components/native-hosted-page';
import { useTheme } from '@/hooks/use-theme';

export default function FileTicketQrAndroidScreen() {
  const { fileId } = useLocalSearchParams<{ fileId: string }>();
  return <FileTicketQrContent fileId={fileId} />;
}

export function FileTicketQrContent({ fileId }: { fileId?: string }) {
  const theme = useTheme();
  const [copied, setCopied] = useState(false);
  return <NativeHostedPage kind="migration" style={{ flex: 1 }} model={JSON.stringify({
    palette: theme,
    title: 'File ticket',
    nativeFileTicketQrId: fileId ?? '',
    busy: false,
    error: !fileId,
    status: fileId ? 'Preparing file QR…' : 'Missing file',
    actions: fileId ? [{ id: 'copyNativeFileQr', label: copied ? 'Copied' : 'Copy ticket' }] : [],
  })} onAction={({ nativeEvent }) => {
    if (nativeEvent.id !== 'copyNativeFileQr') return;
    Vibration.vibrate(12);
    setCopied(true);
    setTimeout(() => setCopied(false), 1400);
  }} />;
}
