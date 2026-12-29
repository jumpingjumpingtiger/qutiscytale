import { useLocalSearchParams } from 'expo-router';
import { NativeHostedPage } from '@/components/native-hosted-page';
import { useTheme } from '@/hooks/use-theme';

export default function IdentityQrAndroidScreen() {
  const theme = useTheme();
  const { identityId: routeIdentityId } = useLocalSearchParams<{ identityId?: string }>();
  return (
    <NativeHostedPage kind="migration"
      style={{ flex: 1 }}
      model={JSON.stringify({
        palette: theme,
        title: 'Identity QR',
        status: 'Preparing identity QR…',
        nativeIdentityQr: true,
        nativeIdentityQrId: typeof routeIdentityId === 'string' ? routeIdentityId : '',
        actions: [],
      })}
      onAction={() => {}}
    />
  );
}
