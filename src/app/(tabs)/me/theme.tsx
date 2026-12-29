import { useNativeDetail } from '@/components/native-detail';
import { router, Stack } from 'expo-router';
import { NativeHostedPage } from '@/components/native-hosted-page';
import { useState } from 'react';
import { AppAlert } from '@/components/app-alert';
import { Platform, ScrollView, StyleSheet, Text, View } from 'react-native';
import { useColorScheme } from '@/hooks/use-color-scheme';
import { InteractionPressable } from '@/components/interaction-pressable';
import { resolveThemeColors, Spacing, ThemePalettes, type ThemePaletteId } from '@/constants/theme';
import { useTheme } from '@/hooks/use-theme';
import { useLocale } from '@/providers/locale-provider';
import { useThemePalette } from '@/providers/theme-provider';

const PALETTE_COPY = {
  blue: ['theme.blue', 'theme.blueDescription'],
  night: ['theme.night', 'theme.nightDescription'],
  mono: ['theme.mono', 'theme.nightDescription'],
  emerald: ['theme.emerald', 'theme.nightDescription'],
} as const;

export default function ThemeScreen() {
  const detail = useNativeDetail();
  const goBack = () => { if (detail) detail.close(); else router.back(); };
  const theme = useTheme();
  const scheme = useColorScheme() === 'dark' ? 'dark' : 'light';
  const { t } = useLocale();
  const { paletteId, setPaletteId } = useThemePalette();

  const [saving, setSaving] = useState(false);
  async function choose(next: ThemePaletteId) {
    if (saving) return;
    setSaving(true);
    try { await setPaletteId(next); goBack(); }
    catch (error) { AppAlert.alert('Could not change theme', error instanceof Error ? error.message : 'Please try again'); }
    finally { setSaving(false); }
  }

  return (
    <>
      {!detail && <Stack.Screen options={{ title: t('theme.title'), headerShadowVisible: false, headerShown: Platform.OS !== 'android' }} />}
      {Platform.OS === 'android' ? <NativeHostedPage kind="choice" title="Theme" style={{ flex: 1 }} model={JSON.stringify({ palette: theme, selected: paletteId, busy: saving, items: (Object.keys(ThemePalettes) as ThemePaletteId[]).map((id) => {
        const [nameKey, descriptionKey] = PALETTE_COPY[id];
        return { id, label: t(nameKey), description: t(descriptionKey), preview: resolveThemeColors(id, scheme) };
      }) })} onAction={({ nativeEvent }) => { if (Object.prototype.hasOwnProperty.call(ThemePalettes, nativeEvent.id)) void choose(nativeEvent.id as ThemePaletteId); }} /> : <ScrollView
        style={{ flex: 1, backgroundColor: theme.background }}
        contentInsetAdjustmentBehavior="automatic"
        contentContainerStyle={styles.content}
      >
        {(Object.keys(ThemePalettes) as ThemePaletteId[]).map((id) => {
          const colors = resolveThemeColors(id, scheme);
          const [nameKey, descriptionKey] = PALETTE_COPY[id];
          const selected = paletteId === id;
          return (
            <InteractionPressable
              key={id}
              accessibilityRole="button"
              accessibilityLabel={t(nameKey)}
              accessibilityState={{ selected }}
              onPress={() => void choose(id)}
              style={({ pressed }) => [
                styles.card,
                { backgroundColor: colors.backgroundElement, opacity: pressed ? 0.88 : 1 },
              ]}
            >
              <View style={styles.cardHeading}>
                <View style={styles.copy}>
                  <Text style={[styles.name, { color: colors.text }]}>{t(nameKey)}</Text>
                  <Text style={[styles.description, { color: colors.textSecondary }]}>{t(descriptionKey)}</Text>
                </View>
                {selected ? <Text style={[styles.selected, { color: theme.tint }]}>✓</Text> : null}
              </View>
              <View style={[styles.preview, { backgroundColor: colors.background }]}>
                <View style={[styles.sampleBubble, { backgroundColor: colors.bubbleTheirs }]}>
                  <Text style={{ color: colors.bubbleTheirsText, fontSize: 11 }}>Hello</Text>
                </View>
                <View style={[styles.sampleBubble, styles.mine, { backgroundColor: colors.bubbleMine }]}>
                  <Text style={{ color: colors.bubbleMineText, fontSize: 11 }}>Hi</Text>
                </View>
                <View style={styles.swatches}>
                  {[colors.background, colors.backgroundElement, colors.backgroundRecord, colors.tint].map((color, index) => (
                    <View key={`${id}-${index}`} style={[styles.swatch, { backgroundColor: color }]} />
                  ))}
                </View>
              </View>
            </InteractionPressable>
          );
        })}
      </ScrollView>}
    </>
  );
}

const styles = StyleSheet.create({
  content: { padding: Spacing.three, gap: Spacing.three },
  card: { borderRadius: 18, padding: Spacing.three, gap: Spacing.two },
  cardHeading: { flexDirection: 'row', alignItems: 'center', gap: Spacing.two },
  copy: { flex: 1, gap: 3 },
  name: { fontSize: 16, fontWeight: '700' },
  description: { fontSize: 13, lineHeight: 18 },
  selected: { fontSize: 22, fontWeight: '800', paddingHorizontal: 4 },
  preview: { minHeight: 70, borderRadius: 12, padding: 9, flexDirection: 'row', alignItems: 'center', gap: 8 },
  sampleBubble: { paddingHorizontal: 11, paddingVertical: 7, borderRadius: 12 },
  mine: { marginLeft: 'auto' },
  swatches: { flexDirection: 'row', gap: 4, marginLeft: 4 },
  swatch: { width: 13, height: 13, borderRadius: 7 },
});
