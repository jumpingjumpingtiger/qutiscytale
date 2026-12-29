import { useNativeDetail } from '@/components/native-detail';
import { useCallback, useState } from 'react';
import { NativeHostedPage } from '@/components/native-hosted-page';
import { Platform, ScrollView, StyleSheet, Text, View } from 'react-native';
import { Stack, useFocusEffect } from 'expo-router';
import { InteractionPressable as Pressable } from '@/components/interaction-pressable';
import { EyeIcon, EyeOffIcon } from '@/components/me-header-icons';
import { CohortIcon, CohortSlotIcon } from '@/components/qr-icons';
import { Fonts, Spacing } from '@/constants/theme';
import { useTheme } from '@/hooks/use-theme';
import { getShellPublicInfo, refreshShellNetworkMaterial, type ShellPublicInfo } from '@/services/lan-shell';
import { getRoomPassphrasePrefix } from '@/services/room-passphrase';
import { maskSensitive } from '@/utils/mask-sensitive';

const cohortHint = 'Nearby devices use matching network details to discover each other. T is the current 10-second window. T-10 and T+10 are the previous and next windows.';

export default function CohortDetailsScreen() {
  const detail = useNativeDetail();
  const theme = useTheme();
  const [masked, setMasked] = useState(true);
  const [info, setInfo] = useState<ShellPublicInfo | null>(null);
  const [roomPrefix, setRoomPrefix] = useState('—');

  useFocusEffect(useCallback(() => {
    let cancelled = false;
    let busy = false;
    const refresh = async () => {
      if (busy) return;
      busy = true;
      try {
        const [next, roomLabel] = await Promise.all([getShellPublicInfo(), getRoomPassphrasePrefix()]);
        if (!cancelled) {
          setInfo(next);
          setRoomPrefix(roomLabel);
        }
      } catch {
        if (!cancelled) setInfo(null);
      } finally { busy = false; }
    };
    void (async () => {
      await refreshShellNetworkMaterial();
      await refresh();
    })();
    // Native holds a changed Wi-Fi fingerprint until it remains stable for
    // 1.5 s. Poll often enough for permission changes to become visible without
    // making the user toggle BSSID lookup off and on to refresh the cache.
    const timer = setInterval(refresh, 2_000);
    return () => { cancelled = true; clearInterval(timer); };
  }, []));

  const value = (item?: string | number | null) => {
    if (item === undefined || item === null || item === '') return '—';
    return maskSensitive(String(item), masked);
  };
  const slotStart = info?.slot ? new Date(info.slot * 10_000).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit', second: '2-digit' }) : '—';
  const rows: [string, string, boolean?][] = [
    ['T-10', value(info?.magicPrev), !masked],
    ['T', value(info?.magicShort), !masked],
    ['T+10', value(info?.magicNext), !masked],
    ['Time slot', `${info?.slot ?? '—'} · 10 s`, !masked],
    ['Slot start', slotStart, !masked],
    ['APK certificate fingerprint', value(info?.signingCertShort), !masked],
    ['Gateway', value(info?.gateway), !masked],
    ['Wi-Fi SSID', value(info?.ssid), !masked],
    ['BSSID prefix', value(info?.bssidPrefix), !masked],
    ['Room MD5', value(roomPrefix), !masked],
    ['BSSID lookup', !info?.findMoreWithBssid
      ? 'Off'
      : info.bssidPrefix
        ? 'On · address available'
        : 'On · address unavailable; check precise location and Wi‑Fi'],
  ];

  return <>
    {!detail && <Stack.Screen options={{ title: 'Cohort', headerShadowVisible: false, headerShown: Platform.OS !== 'android' }} />}
    {Platform.OS === 'android' ? <NativeHostedPage
      kind="choice"
      title="Cohort"
      headerAction="mask"
      style={{ flex: 1 }}
      model={JSON.stringify({
        palette: theme,
        masked,
        maskLabel: masked ? 'Show cohort details' : 'Hide cohort details',
        hint: cohortHint,
        items: rows.map(([label, value, selectable]) => ({ id: label, label, value, selectable, current: label === 'T' })),
      })}
      onAction={({ nativeEvent }) => { if (nativeEvent.id === 'mask') setMasked((current) => !current); }}
    /> : <ScrollView style={{ backgroundColor: theme.background }} contentContainerStyle={styles.content}>
      <View style={[styles.card, { backgroundColor: theme.backgroundElement }]}>
        <View style={styles.header}>
          <CohortIcon size={22} color={theme.tint} />
          <View style={styles.heading}><Text style={[styles.title, { color: theme.text }]}>Discovery cohort</Text><Text style={[styles.subtitle, { color: theme.textSecondary }]}>Rotating 10-second UDP probe window</Text></View>
          <Pressable accessibilityRole="button" accessibilityLabel={masked ? 'Reveal cohort details' : 'Mask cohort details'} onPress={() => setMasked((current) => !current)} style={[styles.eye, { backgroundColor: theme.tintMuted }]}>
            {masked ? <EyeIcon color={theme.tint} /> : <EyeOffIcon color={theme.tint} />}
          </Pressable>
        </View>
        <Text style={[styles.description, { color: theme.textSecondary }]}>
          {cohortHint}
        </Text>
        {rows.map(([label, item, selectable], index) => (
          <DetailRow
            key={label}
            label={label}
            value={item}
            color={index === 1 ? theme.tint : theme.text}
            secondary={index === 1 ? theme.tint : theme.textSecondary}
            selectable={selectable}
            queueStep={index < 3 ? index : undefined}
          />
        ))}
      </View>
    </ScrollView>}
  </>;
}

function DetailRow({ label, value, color, secondary, selectable = false, queueStep }: { label: string; value: string; color: string; secondary: string; selectable?: boolean; queueStep?: number }) {
  return <View style={styles.row}><View style={styles.labelWrap}><Text style={[styles.label, { color: secondary }]}>{label}</Text>{queueStep !== undefined ? <CohortSlotIcon size={13} color={queueStep === 1 ? color : secondary} active={queueStep === 1} /> : null}</View><Text style={[styles.value, { color }]} selectable={selectable}>{value}</Text></View>;
}

const styles = StyleSheet.create({
  content: { padding: Spacing.three, paddingBottom: 40 },
  card: { borderRadius: 18, padding: Spacing.three, gap: Spacing.two },
  header: { flexDirection: 'row', alignItems: 'center', gap: Spacing.two, marginBottom: Spacing.one },
  heading: { flex: 1, gap: 2 },
  title: { fontSize: 16, fontWeight: '700' },
  subtitle: { fontSize: 11 },
  description: { fontSize: 13, lineHeight: 19, marginBottom: Spacing.one },
  eye: { width: 48, height: 48, borderRadius: 14, alignItems: 'center', justifyContent: 'center' },
  row: { flexDirection: 'row', alignItems: 'flex-start', gap: Spacing.two, paddingVertical: 5 },
  labelWrap: { width: 150, flexDirection: 'row', alignItems: 'center', gap: 5 },
  label: { fontSize: 12, fontWeight: '600' },
  value: { flex: 1, fontSize: 12, fontFamily: Fonts.mono },
});
