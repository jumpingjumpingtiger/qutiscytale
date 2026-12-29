import { useMemo, useState } from 'react';
import { router, useLocalSearchParams } from 'expo-router';
import { NativeHostedPage } from '@/components/native-hosted-page';
import { AppAlert as Alert } from '@/components/app-alert';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { upsertDiscoveredContactNative } from '@/services/messaging';
import type { IdentityQrPayload } from '@/types/models';

export default function IdentityShareOpenAndroidScreen() {
  const theme = useTheme();
  const { payload: raw } = useLocalSearchParams<{ payload?: string }>();
  const { activeIdentity, refresh } = useApp();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const identity = useMemo((): IdentityQrPayload | null => {
    if (!raw) return null;
    try {
      const value = JSON.parse(decodeURIComponent(raw)) as IdentityQrPayload;
      return value?.kind === 'identity' && value.identityId && value.publicKey && value.nickname ? value : null;
    } catch {
      return null;
    }
  }, [raw]);

  const openProfile = async () => {
    if (!identity || !activeIdentity || identity.identityId === activeIdentity.identityId || busy) return;
    setBusy(true);
    setError('');
    try {
      const saved = await upsertDiscoveredContactNative({
        identityId: identity.identityId,
        publicKey: identity.publicKey,
        encPublicKey: identity.encPublicKey,
        nickname: identity.nickname,
        installationId: 'shared-card',
      });
      if (!saved) throw new Error('Native contact storage is unavailable.');
      await refresh();
      router.replace({ pathname: '/peer-profile', params: { identityId: identity.identityId, source: 'shared' } });
    } catch (cause) {
      const message = cause instanceof Error ? cause.message : 'Could not open profile';
      setError(message);
      Alert.alert('Could not open profile', message);
    } finally {
      setBusy(false);
    }
  };

  const canOpen = !!identity && !!activeIdentity && identity.identityId !== activeIdentity.identityId;
  return <>
    <NativeHostedPage kind="settings"
      style={{ flex: 1 }}
      model={JSON.stringify({
        palette: theme,
        title: 'Shared contact',
        sections: [{
          title: 'Shared contact',
          hint: error || (!identity ? 'This contact card is invalid.' : ''),
          items: [
            ...(identity ? [{ id: 'identity', label: identity.nickname, subtitle: identity.identityId, icon: 'account', disabled: true }] : []),
            { id: 'open', label: busy ? 'Opening profile…' : 'View profile', icon: 'account', disabled: busy || !canOpen },
            { id: 'cancel', label: 'Cancel', icon: 'privacy', disabled: busy },
          ],
        }],
      })}
      onAction={({ nativeEvent }) => {
        if (nativeEvent.id === 'open') void openProfile();
        else if (nativeEvent.id === 'cancel' && !busy) router.back();
      }}
    />
  </>;
}
