import { router, useLocalSearchParams } from 'expo-router';
import { NativeHostedPage } from '@/components/native-hosted-page';
import { useApp } from '@/providers/app-provider';
import { useTheme } from '@/hooks/use-theme';

export default function PlazaSearchAndroidScreen() {
  const { plazaId = '' } = useLocalSearchParams<{ plazaId: string }>();
  const { activeIdentity } = useApp();
  const theme = useTheme();

  return (
    <>
      <NativeHostedPage
        kind="plaza-search"
        style={{ flex: 1, backgroundColor: theme.background }}
        model={JSON.stringify({
          palette: theme,
          ownerId: activeIdentity?.identityId ?? '',
          plazaId,
          rows: [],
          error: '',
          loading: false,
          hasMore: false,
          empty: 'Search messages received on this phone.',
        })}
        onAction={({ nativeEvent }) => router.push({ pathname: '/plaza/[plazaId]', params: { plazaId, targetId: nativeEvent.id } })}
      />
    </>
  );
}
