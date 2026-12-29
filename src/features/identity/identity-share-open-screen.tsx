import { AppAlert as Alert } from '@/components/app-alert';
import { router, Stack, useLocalSearchParams } from 'expo-router';
import { useMemo, useState } from 'react';
import { StyleSheet, Text, View } from 'react-native';
import type { SQLiteDatabase } from 'expo-sqlite';
import { AppButton } from '@/components/ui';
import { IdentityAvatar } from '@/components/identity-avatar';
import { Spacing } from '@/constants/theme';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { upsertDiscoveredContact } from '@/services/messaging';
import type { IdentityQrPayload } from '@/types/models';

export function IdentityShareOpenScreenCore({ db, upsert }: { db: SQLiteDatabase | null; upsert?: (peer: {
  identityId: string; publicKey: string; encPublicKey?: string; nickname: string; installationId: string;
}) => Promise<unknown> }) {
  const theme = useTheme();
  const { payload: raw } = useLocalSearchParams<{ payload?: string }>();
  const { activeIdentity, refresh } = useApp();
  const [busy, setBusy] = useState(false);
  const identity = useMemo((): IdentityQrPayload | null => {
    if (!raw) return null;
    try {
      const value = JSON.parse(decodeURIComponent(raw)) as IdentityQrPayload;
      return value?.kind === 'identity' && value.identityId && value.publicKey && value.nickname ? value : null;
    } catch { return null; }
  }, [raw]);

  async function openProfile() {
    if (!identity || !activeIdentity || identity.identityId === activeIdentity.identityId) return;
    setBusy(true);
    try {
      const peer = { identityId: identity.identityId, publicKey: identity.publicKey,
        encPublicKey: identity.encPublicKey, nickname: identity.nickname, installationId: 'shared-card' };
      if (upsert) await upsert(peer);
      else if (db) await upsertDiscoveredContact(db, peer);
      else throw new Error('A local database is required to open this contact.');
      await refresh();
      router.replace({ pathname: '/peer-profile', params: { identityId: identity.identityId, source: 'shared' } });
    } catch (error) {
      Alert.alert('Could not open profile', error instanceof Error ? error.message : 'Unknown error');
    } finally { setBusy(false); }
  }

  return <View style={[styles.screen, { backgroundColor: theme.background }]}>
    <Stack.Screen options={{ title: 'Shared contact', presentation: 'modal' }} />
    {!identity ? <Text style={{ color: theme.textSecondary }}>This contact card is invalid.</Text> : <>
      <IdentityAvatar size={96} />
      <Text style={[styles.name, { color: theme.text }]}>{identity.nickname}</Text>
      <Text style={[styles.id, { color: theme.textSecondary }]} selectable>{identity.identityId}</Text>
      <AppButton title={busy ? 'Opening…' : 'View profile'} disabled={busy || !activeIdentity || activeIdentity.identityId === identity.identityId} onPress={() => void openProfile()} />
    </>}
  </View>;
}

const styles = StyleSheet.create({
  screen: { flex: 1, alignItems: 'center', justifyContent: 'center', padding: Spacing.four, gap: Spacing.three },
  name: { fontSize: 24, fontWeight: '700' },
  id: { fontSize: 12, textAlign: 'center' },
});
