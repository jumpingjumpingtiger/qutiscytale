import { useNativeDetail } from '@/components/native-detail';
import { router, useLocalSearchParams, type Href } from 'expo-router';
import { NativeHostedPage } from '@/components/native-hosted-page';
import { AppAlert } from '@/components/app-alert';
import { useState } from 'react';
import { Platform, ScrollView, StyleSheet, Text, View } from 'react-native';

import { QrCodeIcon, ScanIcon } from '@/components/qr-icons';
import { AppButton } from '@/components/ui';
import { Fonts, Spacing } from '@/constants/theme';
import { useBottomSafePadding } from '@/hooks/use-bottom-safe-padding';
import { useTheme } from '@/hooks/use-theme';

/**
 * Device migration hub: Export (show QR) or Import (scan).
 * Crypto handshakes live on the export/import screens.
 */
export default function MigrateHubScreen() {
  const detail = useNativeDetail();
  const params = useLocalSearchParams<{ source?: string }>();
  const source = detail ? 'me' : params.source;
  const fromMe = source === 'me';
  const theme = useTheme();
  const bottomInset = useBottomSafePadding(Spacing.four);
  const [opening, setOpening] = useState(false);
  async function openImportScan() {
    if (opening) return;
    setOpening(true);
    try {
    // CameraX owns Android's QR scanner permission and lifecycle. Only warm
    // Expo Camera on iOS before navigation, where that platform uses its camera.
    if (Platform.OS !== 'android') {
      const { Camera } = await import('expo-camera');
      const permission = await Camera.getCameraPermissionsAsync();
      if (!permission.granted) {
        const next = await Camera.requestCameraPermissionsAsync();
        if (!next.granted) return;
      }
    }
    if (detail) { detail.open('importScan'); return; }
    router.push({
      pathname: fromMe ? '/(tabs)/me/scan' : '/scan',
      params: { intent: 'migration', ...(fromMe ? { source: 'me' } : {}) },
    } as Href);
    } catch (error) {
      AppAlert.alert('Could not open scanner', error instanceof Error ? error.message : 'Please try again');
    } finally { setOpening(false); }
  }

  return (
    Platform.OS === 'android' ? <NativeHostedPage kind="settings" title="Device migration" style={{ flex: 1 }} model={JSON.stringify({ palette: theme, sections: [
      { title: 'Device migration', items: [], hint: 'Move identities, contacts, groups, messages, and locally available attachments to a new device on the same Wi-Fi. After the new device verifies the import, this device signs out but keeps its old data for recovery. Unavailable or unfinished attachments cannot be copied. The target must not contain a separate chat/group history; this flow does not merge two histories. The QR carries a short token and public key; the snapshot is encrypted.' },
      { title: 'Export (this device → new)', items: [{ id: 'export', label: 'Start export', subtitle: 'Show a QR (~2 min scan window). The new phone scans it, TCP handshakes and derives AES in about a second, then both confirm before the encrypted snapshot moves.' }] },
      { title: 'Import (scan → this device)', items: [{ id: 'import', label: 'Scan to import', disabled: opening, subtitle: 'Grant camera once, scan the other phone’s QR, review what will arrive, confirm, and wait for the old device to approve.' }] },
    ] })} onAction={({ nativeEvent }) => {
      if (nativeEvent.id === 'export') {
        if (detail) detail.open('exportMigration');
        else router.push((fromMe ? '/(tabs)/me/migrate-export' : '/migrate-export') as Href);
      }
      else if (nativeEvent.id === 'import') void openImportScan();
    }} /> : <ScrollView
      style={{ backgroundColor: theme.background }}
      contentInsetAdjustmentBehavior="automatic"
      contentContainerStyle={[styles.content, { paddingBottom: bottomInset }]}>
      <Text style={[styles.title, { color: theme.text, fontFamily: Fonts.rounded }]}>
        Device migration
      </Text>
      <Text style={[styles.body, { color: theme.textSecondary }]}>
        Move identities, contacts, groups, messages, and locally available attachments to a new
        device on the same Wi‑Fi. After the new device verifies the import, this device signs out
        but keeps its old data for recovery. Unavailable or unfinished attachments cannot be copied.
        The target must not contain a separate chat/group history; this flow does not merge two
        histories. The QR carries a short token and public key; the snapshot is encrypted.
      </Text>

      <View style={[styles.card, { backgroundColor: theme.backgroundElement, borderColor: theme.border }]}>
        <View style={styles.cardIcon}>
          <QrCodeIcon size={28} color={theme.tint} />
        </View>
        <Text style={[styles.cardTitle, { color: theme.text }]}>Export (this device → new)</Text>
        <Text style={[styles.cardBody, { color: theme.textSecondary }]}>
          Show a QR (~2 min scan window). The new phone scans it, TCP handshakes and derives AES
          in about a second, then both confirm before the encrypted snapshot moves.
        </Text>
        <AppButton
          title="Start export"
          icon={<QrCodeIcon size={18} color={theme.textOnAccent} />}
          onPress={() => router.push((fromMe ? '/(tabs)/me/migrate-export' : '/migrate-export') as Href)}
        />
      </View>

      <View style={[styles.card, { backgroundColor: theme.backgroundElement, borderColor: theme.border }]}>
        <View style={styles.cardIcon}>
          <ScanIcon size={28} color={theme.tint} />
        </View>
        <Text style={[styles.cardTitle, { color: theme.text }]}>Import (scan → this device)</Text>
        <Text style={[styles.cardBody, { color: theme.textSecondary }]}>
          Grant camera once, scan the other phone’s QR, review what will arrive, confirm, and wait
          for the old device to approve.
        </Text>
        <AppButton title="Scan to import" icon={<ScanIcon size={18} color={theme.text} />} variant="secondary" onPress={() => void openImportScan()} />
      </View>
    </ScrollView>
  );
}

const styles = StyleSheet.create({
  content: {
    padding: Spacing.four,
    gap: Spacing.three,
    flexGrow: 1,
  },
  title: {
    fontSize: 24,
    fontWeight: '700',
  },
  body: {
    fontSize: 14,
    lineHeight: 20,
  },
  card: {
    borderRadius: 16,
    borderWidth: StyleSheet.hairlineWidth,
    padding: Spacing.three,
    gap: Spacing.two,
  },
  cardIcon: {
    marginBottom: 4,
  },
  cardTitle: {
    fontSize: 16,
    fontWeight: '700',
  },
  cardBody: {
    fontSize: 13,
    lineHeight: 18,
    marginBottom: 4,
  },
});
