import { useLocalSearchParams } from 'expo-router';
import { useEffect, useState } from 'react';
import { ScrollView, StyleSheet, Text, Vibration, View } from 'react-native';
import { InteractionPressable as Pressable } from '@/components/interaction-pressable';
import QRCode from 'react-native-qrcode-svg';
import * as Clipboard from 'expo-clipboard';
import { useSQLiteContext } from 'expo-sqlite';

import { CopyIcon } from '@/components/qr-icons';
import { Fonts, Spacing } from '@/constants/theme';
import { repo } from '@/db/repository';
import { useBottomSafePadding } from '@/hooks/use-bottom-safe-padding';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { buildFileTicketPayload, refreshExpiredFileTicket } from '@/services/files';

export default function FileTicketQrScreen() {
  const { fileId } = useLocalSearchParams<{ fileId: string }>();
  const theme = useTheme();
  const db = useSQLiteContext();
  const { startLanPresence, lanAvailable, lanPresenceActive } = useApp();
  const bottomInset = useBottomSafePadding(Spacing.four);
  const [payload, setPayload] = useState<string | null>(null);
  const [title, setTitle] = useState('File ticket');
  const [error, setError] = useState<string | null>(null);
  const [copied, setCopied] = useState(false);
  const [refreshed, setRefreshed] = useState(false);

  useEffect(() => {
    let cancelled = false;
    (async () => {
      if (!fileId) {
        setError('Missing file');
        return;
      }
      const files = await repo.listFiles(db);
      let file = files.find((f) => f.fileId === fileId);
      if (!file) {
        setError('File ticket not found');
        return;
      }
      if (cancelled) return;

      // UI-59: expired local broadcast → new ticket before showing QR.
      if (file.localUri && file.expiredAt <= Date.now()) {
        if (lanAvailable && !lanPresenceActive) {
          await startLanPresence().catch(() => undefined);
        }
        file = await refreshExpiredFileTicket({ db, file });
        if (!cancelled) setRefreshed(true);
      }

      setTitle(file.fileName);
      const ticket = await buildFileTicketPayload(file);
      if (cancelled) return;
      setPayload(JSON.stringify(ticket));
    })().catch((error) => { if (!cancelled) setError(error instanceof Error ? error.message : 'Could not prepare QR'); });
    return () => {
      cancelled = true;
    };
  }, [db, fileId, lanAvailable, lanPresenceActive, startLanPresence]);

  async function onCopy() {
    if (!payload) return;
    await Clipboard.setStringAsync(payload);
    Vibration.vibrate(12);
    setCopied(true);
    setTimeout(() => setCopied(false), 1400);
  }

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
        <Text style={{ color: theme.textSecondary }}>Preparing file QR…</Text>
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
        {refreshed
          ? 'Ticket was expired — refreshed automatically. Peers can Scan to download while you stay online.'
          : 'Same LAN peers can Scan this QR to download the file (QUIC dial from QR).'}
      </Text>
      <View style={[styles.qrWrap, { backgroundColor: '#FFFFFF' }]}>
        <QRCode value={payload} size={220} />
      </View>
      <Pressable
        accessibilityRole="button"
        accessibilityLabel="Copy ticket"
        onPress={() => {
          void onCopy();
        }}
        style={({ pressed }) => [
          styles.copyBtn,
          {
            borderColor: theme.border,
            backgroundColor: theme.backgroundElement,
            opacity: pressed ? 0.75 : 1,
          },
        ]}>
        <CopyIcon size={20} color={theme.tint} />
        <Text style={[styles.copyLabel, { color: theme.tint, fontFamily: Fonts.rounded }]}>
          {copied ? 'Copied' : 'Copy'}
        </Text>
      </Pressable>
    </ScrollView>
  );
}

const styles = StyleSheet.create({
  content: {
    padding: Spacing.four,
    alignItems: 'center',
    gap: Spacing.three,
  },
  center: {
    flex: 1,
    alignItems: 'center',
    justifyContent: 'center',
    padding: Spacing.four,
  },
  title: {
    fontSize: 20,
    fontWeight: '600',
    textAlign: 'center',
  },
  qrWrap: {
    padding: Spacing.three,
    borderRadius: 12,
  },
  copyBtn: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 8,
    minHeight: 44,
    paddingHorizontal: 16,
    borderRadius: 12,
    borderWidth: StyleSheet.hairlineWidth,
  },
  copyLabel: {
    fontSize: 15,
    fontWeight: '700',
  },
});
