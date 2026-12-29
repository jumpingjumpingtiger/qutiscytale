import { useNativeDetail, type DetailChild } from '@/components/native-detail';
import { AppAlert as Alert } from '@/components/app-alert';
import {router, Stack, type Href } from 'expo-router';
import * as Application from 'expo-application';
import { useEffect, useState } from 'react';
import { NativeHostedPage } from '@/components/native-hosted-page';
import { Platform, ScrollView, StyleSheet, Switch, Text, View} from 'react-native';
import * as WebBrowser from 'expo-web-browser';

import { ListRow } from '@/components/list-row';
import { ABOUT_LINKS, PROJECT_PAGE_URL } from '@/constants/about-links';
import {
  ChevronRightIcon,
  CodeIcon,
  CohortIcon,
  BroadcastIcon,
  DeleteIcon,
  IdentityIcon,
  InfoIcon,
  InstallInstanceIcon,
  LanguageIcon,
  PaletteIcon,
  ShieldIcon,
} from '@/components/qr-icons';
import { Fonts, Spacing } from '@/constants/theme';
import { APP_LANGUAGES } from '@/constants/localization';
import { useBottomSafePadding } from '@/hooks/use-bottom-safe-padding';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { useLocale } from '@/providers/locale-provider';
import { useThemePalette } from '@/providers/theme-provider';
import { saveAutoDiscoverPref } from '@/services/app-entry-prefs';
import { openPlayStore, playUpdateCopy } from '@/services/play-updates';
import {
  applyFindMoreWithBssid,
  enableFindMoreWithBssidFlow,
} from '@/services/find-more-bssid';
import {
  patchSettingsOpenState,
  readSettingsOpenState,
  warmSettingsOpenState,
} from '@/utils/settings-open-state';

async function openAboutLink(url: string) {
  try {
    await WebBrowser.openBrowserAsync(url);
  } catch (e) {
    Alert.alert('Could not open link', e instanceof Error ? e.message : 'Unknown error');
  }
}

const THEME_NAME_KEYS = { blue: 'theme.blue', night: 'theme.night', mono: 'theme.mono', emerald: 'theme.emerald' } as const;

export default function SettingsScreen() {
  const detail = useNativeDetail();
  const theme = useTheme();
  const { language, t } = useLocale();
  const updateCopy = playUpdateCopy(language);
  const { paletteId } = useThemePalette();
  const { activeIdentity, identityCount, lanPresenceActive, startLanPresence, stopLanPresence } =
    useApp();
  const bottomInset = useBottomSafePadding(Spacing.five);
  const chevron = <ChevronRightIcon size={20} color={theme.textSecondary} />;
  const [autoDiscover, setAutoDiscover] = useState(() => readSettingsOpenState()?.autoDiscover ?? false);
  const [findMore, setFindMore] = useState(() => readSettingsOpenState()?.findMore ?? false);
  const [busy, setBusy] = useState(false);
  const [presenceBusy, setPresenceBusy] = useState<'start' | 'stop' | null>(null);

  useEffect(() => {
    let mounted = true;
    void warmSettingsOpenState().then(({ autoDiscover, findMore }) => {
      if (!mounted) return;
      setAutoDiscover(autoDiscover);
      setFindMore(findMore);
    });
    return () => { mounted = false; };
  }, []);

  async function onToggleAutoDiscover(next: boolean) {
    if (busy) return;
    if (!next) {
      Alert.alert(
        t('settings.turnOffAutoTitle'),
        t('settings.turnOffAutoBody'),
        [
          { text: t('common.cancel'), style: 'cancel' },
          {
            text: t('common.turnOff'),
            style: 'destructive',
            onPress: () => {
              void (async () => {
                setBusy(true);
                try {
                  await saveAutoDiscoverPref(false);
                  setAutoDiscover(false);
                  patchSettingsOpenState({ autoDiscover: false });
                } finally {
                  setBusy(false);
                }
              })();
            },
          },
        ]
      );
      return;
    }

    setBusy(true);
    try {
      await saveAutoDiscoverPref(true);
      setAutoDiscover(true);
      patchSettingsOpenState({ autoDiscover: true });
      if (!lanPresenceActive) {
        await startLanPresence();
      }
    } finally {
      setBusy(false);
    }
  }

  async function onToggleLocation(next: boolean) {
    if (busy) return;
    if (!next) {
      Alert.alert(
        t('settings.turnOffLocationTitle'),
        t('settings.turnOffLocationBody'),
        [
          { text: t('common.cancel'), style: 'cancel' },
          {
            text: t('common.turnOff'),
            style: 'destructive',
            onPress: () => {
              void (async () => {
                setBusy(true);
                try {
                  await applyFindMoreWithBssid(false);
                  setFindMore(false);
                  patchSettingsOpenState({ findMore: false });
                } finally {
                  setBusy(false);
                }
              })();
            },
          },
        ]
      );
      return;
    }

    setBusy(true);
    try {
      const result = await enableFindMoreWithBssidFlow();
      setFindMore(result.enabled);
      patchSettingsOpenState({ findMore: result.enabled });
      if (!result.enabled) {
        Alert.alert(t('settings.locationNotEnabled'), result.note);
      }
    } finally {
      setBusy(false);
    }
  }

  async function onTogglePresence() {
    if (presenceBusy) return;
    const stopping = lanPresenceActive;
    setPresenceBusy(stopping ? 'stop' : 'start');
    try {
      if (stopping) {
        await stopLanPresence();
      } else {
        await startLanPresence();
      }
    } catch (e) {
      Alert.alert(
        stopping ? t('settings.stopFailed') : t('settings.startFailed'),
        e instanceof Error ? e.message : t('common.unknownError')
      );
    } finally {
      setPresenceBusy(null);
    }
  }

  return (
    <>
      {!detail && <Stack.Screen options={{ title: t('settings.title'), headerShadowVisible: false, headerShown: Platform.OS !== 'android' }} />}
      {Platform.OS === 'android' ? <NativeHostedPage kind="settings" title={t('settings.title')} style={{ flex: 1 }} model={JSON.stringify({ palette: theme, projectLabel: 'Qutiscytale', footer: `${t('settings.appVersion', { version: Application.nativeApplicationVersion ?? '—' })} · ${t('settings.codeVersion', { version: Application.nativeBuildVersion ?? '—' })}`, sections: [
        { title: t('settings.appearanceSection'), items: [
          { id: 'theme', icon: 'theme', label: t('settings.theme'), subtitle: `${t('settings.current')}: ${t(THEME_NAME_KEYS[paletteId])}` },
          { id: 'language', icon: 'language', label: t('settings.language'), subtitle: `${t('settings.current')}: ${APP_LANGUAGES.find((item) => item.id === language)?.nativeName ?? 'English'}` },
        ] },
        { title: t('settings.deviceSection'), items: [
          { id: 'install', label: t('settings.installDetails'), subtitle: t('settings.installDetailsSubtitle') },
          { id: 'play-update', icon: 'refresh', label: updateCopy.check, subtitle: updateCopy.hint },
        ] },
        { title: t('settings.accountSection'), hint: t('settings.switchAccounts'), items: [{ id: 'account', icon: 'account', label: t('settings.account'), subtitle: activeIdentity ? t('settings.accountCount', { name: activeIdentity.nickname, count: identityCount }) : t('settings.noAccount') }] },
        { hint: t('settings.discoveryWarning'), items: [
          { id: 'auto', icon: 'broadcast', label: t('settings.autoDiscovery'), subtitle: t('settings.autoDiscoveryHint'), checked: autoDiscover, disabled: busy },
          { id: 'location', icon: 'location', label: t('settings.locationBssid'), subtitle: t('settings.locationBssidHint'), checked: findMore, disabled: busy },
          { id: 'presence', icon: 'broadcast', label: t('settings.lanPresence'), subtitle: lanPresenceActive ? t('settings.discoveryVisible') : t('settings.discoveryOff'), checked: lanPresenceActive, disabled: busy || presenceBusy !== null },
        ] },
        { title: t('settings.about'), hint: t('settings.aboutHint'), items: ABOUT_LINKS.map((link) => ({ id: `about:${link.id}`, icon: link.id, label: t(({ home: 'settings.aboutHome', privacy: 'settings.privacy', deletion: 'settings.deletion', opensource: 'settings.openSource' } as const)[link.id]) })) },
      ] })} onAction={({ nativeEvent }) => {
        const { id, checked } = nativeEvent;
        if (id === 'auto') void onToggleAutoDiscover(!!checked);
        else if (id === 'location-state') {
          setFindMore(!!checked);
          patchSettingsOpenState({ findMore: !!checked });
        }
        else if (id === 'presence') void onTogglePresence();
        else if (id === 'play-update') void openPlayStore(language);
        else if (id === 'project-page') void openAboutLink(PROJECT_PAGE_URL);
        else if (id.startsWith('about:')) { const link = ABOUT_LINKS.find((link) => `about:${link.id}` === id); if (link) void openAboutLink(link.url); }
        else if (['theme', 'language', 'install', 'account'].includes(id)) {
          if (detail) detail.open(id as DetailChild);
          else router.push(`/(tabs)/me/${id}` as Href);
        }
      }} /> : <ScrollView
        style={{ backgroundColor: theme.background }}
        contentInsetAdjustmentBehavior="automatic"
        contentContainerStyle={[styles.content, { paddingBottom: bottomInset }]}>
        <Text style={[styles.section, { color: theme.textSecondary, fontFamily: Fonts.rounded }]}>
          {t('settings.appearanceSection')}
        </Text>
        <View style={[styles.group, { backgroundColor: theme.backgroundElement }]}>
          <ListRow
            leading={<PaletteIcon size={22} color={theme.tint} />}
            title={t('settings.theme')}
            subtitle={`${t('settings.current')}: ${t(THEME_NAME_KEYS[paletteId])}`}
            right={chevron}
            onPress={() => router.push('/(tabs)/me/theme' as Href)}
          />
          <View style={[styles.divider, { backgroundColor: theme.border }]} />
          <ListRow
            leading={<LanguageIcon size={22} color={theme.tint} />}
            title={t('settings.language')}
            subtitle={`${t('settings.current')}: ${APP_LANGUAGES.find((item) => item.id === language)?.nativeName ?? 'English'}`}
            right={chevron}
            onPress={() => router.push('/(tabs)/me/language' as Href)}
          />
        </View>
        <Text style={[styles.section, { color: theme.textSecondary, fontFamily: Fonts.rounded }]}>
          {t('settings.deviceSection')}
        </Text>
        <View style={[styles.group, { backgroundColor: theme.backgroundElement }]}>
          <ListRow
            leading={<InstallInstanceIcon size={22} color={theme.tint} />}
            title={t('settings.installDetails')}
            subtitle={t('settings.installDetailsSubtitle')}
            right={chevron}
            onPress={() => router.push('/(tabs)/me/install' as Href)}
          />
        </View>
        <Text style={[styles.section, { color: theme.textSecondary, fontFamily: Fonts.rounded }]}>
          {t('settings.accountSection')}
        </Text>
        <View style={[styles.group, { backgroundColor: theme.backgroundElement }]}>
          <ListRow
            leading={<IdentityIcon size={22} color={theme.tint} />}
            title={t('settings.account')}
            subtitle={
              activeIdentity
                ? t('settings.accountCount', { name: activeIdentity.nickname, count: identityCount })
                : t('settings.noAccount')
            }
            right={chevron}
            onPress={() => router.push('/(tabs)/me/account')}
          />
        </View>
        <Text style={[styles.hint, { color: theme.textSecondary }]}>
          {t('settings.switchAccounts')}
        </Text>

        <View style={[styles.group, styles.discoveryGroup, { backgroundColor: theme.backgroundElement }]}>
          <View style={styles.toggleRow}>
            <BroadcastIcon size={22} color={theme.tint} />
            <View style={styles.toggleText}>
              <Text style={[styles.toggleTitle, { color: theme.text, fontFamily: Fonts.rounded }]}>
                {t('settings.autoDiscovery')}
              </Text>
              <Text style={[styles.toggleSubtitle, { color: theme.textSecondary }]}>
                {t('settings.autoDiscoveryHint')}
              </Text>
            </View>
            <Switch
              value={autoDiscover}
              disabled={busy}
              onValueChange={(v) => void onToggleAutoDiscover(v)}
              trackColor={{ false: theme.border, true: theme.tint }}
            />
          </View>
          <View style={[styles.divider, { backgroundColor: theme.border }]} />
          <View style={styles.toggleRow}>
            <CohortIcon size={22} color={theme.tint} />
            <View style={styles.toggleText}>
              <Text style={[styles.toggleTitle, { color: theme.text, fontFamily: Fonts.rounded }]}>
                {t('settings.locationBssid')}
              </Text>
              <Text style={[styles.toggleSubtitle, { color: theme.textSecondary }]}>
                {t('settings.locationBssidHint')}
              </Text>
            </View>
            <Switch
              value={findMore}
              disabled={busy}
              onValueChange={(v) => void onToggleLocation(v)}
              trackColor={{ false: theme.border, true: theme.tint }}
            />
          </View>
          <View style={[styles.divider, { backgroundColor: theme.border }]} />
          <View style={styles.toggleRow}>
            <BroadcastIcon size={22} color={theme.tint} />
            <View style={styles.toggleText}>
              <Text style={[styles.toggleTitle, { color: theme.text, fontFamily: Fonts.rounded }]}>
                {t('settings.lanPresence')}
              </Text>
              <Text style={[styles.toggleSubtitle, { color: theme.textSecondary }]}>
                {lanPresenceActive ? t('settings.discoveryVisible') : t('settings.discoveryOff')}
              </Text>
            </View>
            <Switch
              value={lanPresenceActive}
              disabled={busy || presenceBusy !== null}
              onValueChange={() => void onTogglePresence()}
              trackColor={{ false: theme.border, true: theme.tint }}
            />
          </View>
          <Text style={[styles.hint, { color: theme.textSecondary }]}>
            {t('settings.discoveryWarning')}
          </Text>
        </View>

        <Text style={[styles.section, { color: theme.textSecondary, fontFamily: Fonts.rounded }]}>
          {t('settings.about')}
        </Text>
        <View style={[styles.group, { backgroundColor: theme.backgroundElement }]}>
          {ABOUT_LINKS.map((link) => (
            <ListRow
              key={link.id}
              leading={
                link.id === 'home' ? <InfoIcon size={22} color={theme.tint} />
                  : link.id === 'privacy' ? <ShieldIcon size={22} color={theme.tint} />
                    : link.id === 'deletion' ? <DeleteIcon size={22} color={theme.tint} />
                      : <CodeIcon size={22} color={theme.tint} />
              }
              title={t(({ home: 'settings.aboutHome', privacy: 'settings.privacy', deletion: 'settings.deletion', opensource: 'settings.openSource' } as const)[link.id])}
              right={chevron}
              onPress={() => void openAboutLink(link.url)}
            />
          ))}
        </View>
        <Text style={[styles.hint, { color: theme.textSecondary }]}>
          {t('settings.aboutHint')}
        </Text>
        <Text style={[styles.versionInfo, { color: theme.textSecondary }]}>
          {t('settings.appVersion', { version: Application.nativeApplicationVersion ?? '—' })}
          {'  ·  '}
          {t('settings.codeVersion', { version: Application.nativeBuildVersion ?? '—' })}
        </Text>
        <ListRow
          leading={<CodeIcon size={22} color={theme.tint} />}
          title="Qutiscytale"
          right={chevron}
          onPress={() => void openAboutLink(PROJECT_PAGE_URL)}
        />
      </ScrollView>}
    </>
  );
}

const styles = StyleSheet.create({
  content: {
    padding: Spacing.three,
    gap: Spacing.two,
  },
  section: {
    fontSize: 13,
    fontWeight: '600',
    textTransform: 'uppercase',
    letterSpacing: 0.4,
    marginLeft: Spacing.one,
    marginTop: Spacing.two,
  },
  group: {
    borderRadius: 14,
    overflow: 'hidden',
  },
  discoveryGroup: {
    paddingVertical: 4,
  },
  toggleRow: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: Spacing.two,
    paddingHorizontal: Spacing.three,
    paddingVertical: 12,
  },
  toggleText: {
    flex: 1,
    gap: 2,
  },
  toggleTitle: {
    fontSize: 16,
    fontWeight: '600',
  },
  toggleSubtitle: {
    fontSize: 13,
    lineHeight: 17,
  },
  divider: {
    height: StyleSheet.hairlineWidth,
    marginLeft: Spacing.three,
  },
  hint: {
    fontSize: 13,
    lineHeight: 18,
    marginHorizontal: Spacing.one,
  },
  versionInfo: {
    fontSize: 12,
    lineHeight: 18,
    textAlign: 'center',
    marginTop: Spacing.three,
  },
});
