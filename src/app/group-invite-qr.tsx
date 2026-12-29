import { useLocalSearchParams } from 'expo-router';
import { useEffect, useState } from 'react';
import { ScrollView, StyleSheet, Text, View } from 'react-native';
import QRCode from 'react-native-qrcode-svg';
import * as Clipboard from 'expo-clipboard';
import { useSQLiteContext } from 'expo-sqlite';

import { AppButton } from '@/components/ui';
import { Fonts, Spacing } from '@/constants/theme';
import { useBottomSafePadding } from '@/hooks/use-bottom-safe-padding';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { createGroupDiscoverPayloadForId } from '@/services/groups';
import type { GroupDiscoverPayload } from '@/types/models';

export default function GroupInviteQrScreen() {
  const { groupId } = useLocalSearchParams<{ groupId: string }>();
  const theme = useTheme();
  const db = useSQLiteContext();
  const { activeIdentity } = useApp();
  const bottomInset = useBottomSafePadding(Spacing.four);
  const [payload, setPayload] = useState<string | null>(null);
  const [title, setTitle] = useState('Group invite');
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    let cancelled = false;
    (async () => {
      if (!groupId || !activeIdentity) {
        setError('Missing group or identity');
        return;
      }
      const discover: GroupDiscoverPayload = await createGroupDiscoverPayloadForId({
        db,
        groupId,
        hostIdentityId: activeIdentity?.identityId,
      });
      if (cancelled) return;
      setTitle(discover.groupName);
      setPayload(JSON.stringify(discover));
    })().catch((error) => { if (!cancelled) setError(error instanceof Error ? error.message : 'Could not prepare QR'); });
    return () => {
      cancelled = true;
    };
  }, [activeIdentity, db, groupId]);

  if (error) {
    return (
      <View style={[styles.center, { backgroundColor: theme.background }]}>
        <Text style={{ color: theme.text }}>{error}</Text>
      </View>
    );
  }

  if (!payload) {
    return (
      <View style={[styles.center, { backgroundColor: theme.background }]}>
        <Text style={{ color: theme.textSecondary }}>Preparing invite QR…</Text>
      </View>
    );
  }

  return (
    <ScrollView
      style={{ backgroundColor: theme.background }}
      contentInsetAdjustmentBehavior="automatic"
      contentContainerStyle={[styles.content, { paddingBottom: bottomInset }]}>
      <Text style={[styles.title, { color: theme.text, fontFamily: Fonts.rounded }]}>{title}</Text>
      <Text style={{ color: theme.textSecondary, textAlign: 'center', lineHeight: 20 }}>
        Same LAN peers can Scan this QR to request joining. A member must Approve — scanning alone
        does not grant membership. LAN-bound groups also require the same Wi‑Fi BSSID.
      </Text>
      <View style={[styles.qrWrap, { backgroundColor: '#FFFFFF' }]}>
        <QRCode value={payload} size={220} />
      </View>
      <AppButton
        title="Copy invite JSON"
        variant="secondary"
        onPress={() => void Clipboard.setStringAsync(payload)}
      />
    </ScrollView>
  );
}

const styles = StyleSheet.create({
  center: {
    flex: 1,
    alignItems: 'center',
    justifyContent: 'center',
    padding: Spacing.three,
  },
  content: {
    padding: Spacing.three,
    alignItems: 'center',
    gap: Spacing.three,
  },
  title: {
    fontSize: 22,
    fontWeight: '700',
    textAlign: 'center',
  },
  qrWrap: {
    padding: Spacing.three,
    borderRadius: 16,
  },
});
