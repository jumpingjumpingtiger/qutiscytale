import { useNativeDetail } from '@/components/native-detail';
import { router, Stack } from 'expo-router';
import { useState } from 'react';
import { NativeHostedPage } from '@/components/native-hosted-page';
import { Platform, ScrollView, StyleSheet, Text, View } from 'react-native';
import { InteractionPressable } from '@/components/interaction-pressable';
import { APP_LANGUAGES, type AppLanguage } from '@/constants/localization';
import { Spacing } from '@/constants/theme';
import { useTheme } from '@/hooks/use-theme';
import { useLocale } from '@/providers/locale-provider';

export default function LanguageScreen() {
  const detail = useNativeDetail();
  const goBack = () => { if (detail) detail.close(); else router.back(); };
  const theme = useTheme();
  const { language, setLanguage, t } = useLocale();
  const [saving, setSaving] = useState(false);

  async function choose(next: AppLanguage) {
    if (saving || next === language) {
      if (next === language) goBack();
      return;
    }
    setSaving(true);
    try {
      await setLanguage(next);
      goBack();
    } finally {
      setSaving(false);
    }
  }

  return (
    <>
      {!detail && <Stack.Screen options={{ title: t('language.title'), headerShadowVisible: false, headerShown: Platform.OS !== 'android' }} />}
      {Platform.OS === 'android' ? <NativeHostedPage kind="choice" title={t('language.title')} style={{ flex: 1 }} model={JSON.stringify({ palette: theme, selected: language, busy: saving, hint: t('language.choose'), items: APP_LANGUAGES.map((item) => ({ id: item.id, label: item.nativeName })) })} onAction={({ nativeEvent }) => { const item = APP_LANGUAGES.find((item) => item.id === nativeEvent.id); if (item) void choose(item.id); }} /> : <ScrollView
        style={{ flex: 1, backgroundColor: theme.background }}
        contentInsetAdjustmentBehavior="automatic"
        contentContainerStyle={styles.content}
      >
        {APP_LANGUAGES.map((item, index) => {
          const selected = item.id === language;
          return (
            <InteractionPressable
              key={item.id}
              accessibilityRole="radio"
              accessibilityLabel={item.nativeName}
              accessibilityState={{ checked: selected, disabled: saving }}
              disabled={saving}
              onPress={() => void choose(item.id)}
              style={({ pressed }) => [
                styles.row,
                { backgroundColor: pressed ? theme.backgroundSelected : theme.backgroundRecord },
                index === 0 && styles.firstRow,
                index === APP_LANGUAGES.length - 1 && styles.lastRow,
              ]}
            >
              <Text style={[styles.label, { color: theme.text }]}>{item.nativeName}</Text>
              {selected ? <Text style={[styles.check, { color: theme.tint }]}>✓</Text> : null}
            </InteractionPressable>
          );
        })}
        <View style={styles.footer}>
          <Text style={[styles.hint, { color: theme.textSecondary }]}>
            {t('language.choose')}
          </Text>
        </View>
      </ScrollView>}
    </>
  );
}

const styles = StyleSheet.create({
  content: { paddingHorizontal: Spacing.three, paddingTop: Spacing.three, gap: Spacing.one },
  row: { minHeight: 58, paddingHorizontal: Spacing.three, flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between' },
  firstRow: { borderTopLeftRadius: 14, borderTopRightRadius: 14 },
  lastRow: { borderBottomLeftRadius: 14, borderBottomRightRadius: 14 },
  label: { fontSize: 16, fontWeight: '600' },
  check: { fontSize: 21, fontWeight: '800' },
  footer: { paddingHorizontal: Spacing.one, paddingTop: Spacing.two },
  hint: { fontSize: 13 },
});
