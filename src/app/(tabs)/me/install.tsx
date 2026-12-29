import { useNativeDetail } from '@/components/native-detail';
import { useCallback, useState } from 'react';
import { NativeHostedPage } from '@/components/native-hosted-page';
import { Platform, ScrollView, StyleSheet, Text, View } from 'react-native';
import { Stack, useFocusEffect } from 'expo-router';
import { InteractionPressable as Pressable } from '@/components/interaction-pressable';
import { EyeIcon, EyeOffIcon } from '@/components/me-header-icons';
import { InstallInstanceIcon } from '@/components/qr-icons';
import { Fonts, Spacing } from '@/constants/theme';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { getShellPublicInfo, type ShellPublicInfo } from '@/services/lan-shell';
import { maskSensitive } from '@/utils/mask-sensitive';

export default function InstallDetailsScreen() {
  const detail = useNativeDetail();
  const theme = useTheme();
  const { instance } = useApp();
  const [masked, setMasked] = useState(true);
  const [info, setInfo] = useState<ShellPublicInfo | null>(null);

  useFocusEffect(useCallback(() => {
    let cancelled = false;
    let busy = false;
    const refresh = async () => {
      if (busy) return;
      busy = true;
      try {
        const next = await getShellPublicInfo();
        if (!cancelled) setInfo(next);
      } finally { busy = false; }
    };
    void refresh();
    const timer = setInterval(refresh, 5_000);
    return () => { cancelled = true; clearInterval(timer); };
  }, []));

  const appVersion = info?.appVer ?? instance?.appVersion ?? '1.0.0';
  const rows = [
    ['Installation ID', maskSensitive(instance?.installationId, masked), !masked],
    ['LAN IP', maskSensitive(instance?.currentIp ?? 'unknown', masked), !masked],
    ['App version', maskSensitive(appVersion, masked), !masked],
    ['Version code', String(info?.versionCode ?? '—'), false],
    ['Package', maskSensitive(info?.packageName, masked), !masked],
    ['First installed', info?.firstInstallTime ? new Date(info.firstInstallTime).toLocaleString() : '—', false],
    ['Install source', maskSensitive(info?.installerPackage, masked), !masked],
    ['Android SDK', `${info?.deviceSdkInt ?? '—'} · target ${info?.targetSdkInt ?? '—'}`, false],
    ['Signing certificate', maskSensitive(info?.signingCertShort, masked), !masked],
  ] as const;

  return <>
    {!detail && <Stack.Screen options={{ title: 'Install', headerShadowVisible: false, headerShown: Platform.OS !== 'android' }} />}
    {Platform.OS === 'android' ? <NativeHostedPage
      kind="choice"
      title="Install"
      headerAction="mask"
      style={{ flex: 1 }}
      model={JSON.stringify({
        palette: theme,
        masked,
        maskLabel: masked ? 'Show installation details' : 'Hide installation details',
        items: rows.map(([label, value, selectable]) => ({ id: label, label, value, selectable })),
      })}
      onAction={({ nativeEvent }) => { if (nativeEvent.id === 'mask') setMasked((current) => !current); }}
    /> : <ScrollView style={{ backgroundColor: theme.background }} contentContainerStyle={styles.content}>
      <View style={[styles.card, { backgroundColor: theme.backgroundElement }]}>
        <View style={styles.header}>
          <InstallInstanceIcon size={22} color={theme.tint} />
          <Text style={[styles.title, { color: theme.text }]}>Installation details</Text>
          <Pressable accessibilityRole="button" accessibilityLabel={masked ? 'Reveal install details' : 'Mask install details'} onPress={() => setMasked((value) => !value)} style={[styles.eye, { backgroundColor: theme.tintMuted }]}>
            {masked ? <EyeIcon color={theme.tint} /> : <EyeOffIcon color={theme.tint} />}
          </Pressable>
        </View>
        {rows.map(([label, value, selectable]) => <DetailRow key={label} label={label} value={value} color={theme.text} secondary={theme.textSecondary} selectable={selectable} />)}
      </View>
    </ScrollView>}
  </>;
}

function DetailRow({ label, value, color, secondary, selectable = false }: { label: string; value: string; color: string; secondary: string; selectable?: boolean }) {
  return <View style={styles.row}><Text style={[styles.label, { color: secondary }]}>{label}</Text><Text style={[styles.value, { color }]} selectable={selectable}>{value}</Text></View>;
}

const styles = StyleSheet.create({
  content: { padding: Spacing.three, paddingBottom: 40 },
  card: { borderRadius: 18, padding: Spacing.three, gap: Spacing.two },
  header: { flexDirection: 'row', alignItems: 'center', gap: Spacing.two, marginBottom: Spacing.one },
  title: { flex: 1, fontSize: 16, fontWeight: '700' },
  eye: { width: 48, height: 48, borderRadius: 14, alignItems: 'center', justifyContent: 'center' },
  row: { flexDirection: 'row', alignItems: 'flex-start', gap: Spacing.two, paddingVertical: 5 },
  label: { width: 118, fontSize: 12, fontWeight: '600' },
  value: { flex: 1, fontSize: 12, fontFamily: Fonts.mono },
});
