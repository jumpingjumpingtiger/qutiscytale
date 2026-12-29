import { NativeAccountEditor, NativeMeActions, NativeMeSummary } from 'chat-thread';
import { AppAlert as Alert } from '@/components/app-alert';
import {router, Stack, type Href, useFocusEffect } from 'expo-router';
import type { SQLiteDatabase } from 'expo-sqlite';
import { useCallback, useState } from 'react';
import { Platform, ScrollView, StyleSheet, Text, View} from 'react-native';
import { MotionModal as Modal, MotionPressableCard } from '@/components/motion-modal';
import { InteractionPressable as Pressable } from '@/components/interaction-pressable';

import { AvatarPicker, IdentityAvatar } from '@/components/identity-avatar';
import { EyeIcon, EyeOffIcon, GearIcon } from '@/components/me-header-icons';
import { CohortIcon, CohortSlotIcon, QrCodeIcon, ScanIcon, DeviceMigrateIcon, FilesTransferIcon, IdentityIcon, ChevronRightIcon } from '@/components/qr-icons';
import { MeSponsoredBanner } from '@/components/me-sponsored-banner';
import { RoomPassphraseCard } from '@/components/room-passphrase-card';
import { AppButton } from '@/components/ui';
import { DEFAULT_AVATAR_ID, normalizeAvatarId, type AvatarId } from '@/constants/avatars';
import { Fonts, Spacing } from '@/constants/theme';
import { useBottomSafePadding } from '@/hooks/use-bottom-safe-padding';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { getShellPublicInfo, type ShellPublicInfo } from '@/services/lan-shell';
import { getRoomPassphrasePrefix } from '@/services/room-passphrase';
import { maskSensitive } from '@/utils/mask-sensitive';
import { warmFilesScreenSnapshot } from '@/utils/files-screen-snapshot';
import { warmSettingsOpenState } from '@/utils/settings-open-state';
import { markMeScanTap } from '@/utils/scan-trace';

export default function MeScreenCore({ db }: { db: SQLiteDatabase | null }) {
  const theme = useTheme();
  const { activeIdentity, setActiveAvatar } = useApp();
  const bottomInset = useBottomSafePadding(Spacing.five);
  const [identityMasked, setIdentityMasked] = useState(true);
  const [cohortMasked, setCohortMasked] = useState(true);
  const [meFocused, setMeFocused] = useState(false);
  const [shellInfo, setShellInfo] = useState<ShellPublicInfo | null>(null);
  const [avatarOpen, setAvatarOpen] = useState(false);
  const [avatarDraft, setAvatarDraft] = useState<AvatarId>(DEFAULT_AVATAR_ID);
  const [avatarBusy, setAvatarBusy] = useState(false);
  const [roomPrefix, setRoomPrefix] = useState('—');
  const [identityHeight, setIdentityHeight] = useState(220);
  const [cohortHeight, setCohortHeight] = useState(160);

  useFocusEffect(useCallback(() => {
    let cancelled = false;
    setMeFocused(true);
    void warmSettingsOpenState();
    // Warm Files first paint while Me is still visible — don't block the push.
    if (Platform.OS !== 'android' && db) void warmFilesScreenSnapshot(db).catch(() => undefined);
    if (Platform.OS !== 'android') {
      let refreshing = false;
      const refresh = async () => {
        if (refreshing) return;
        refreshing = true;
        try {
          const [info, roomLabel] = await Promise.all([getShellPublicInfo(), getRoomPassphrasePrefix()]);
          if (!cancelled) { setShellInfo(info); setRoomPrefix(roomLabel); }
        } catch { if (!cancelled) setShellInfo(null); }
        finally { refreshing = false; }
      };
      void refresh();
      const id = setInterval(refresh, 5_000);
      return () => { cancelled = true; setMeFocused(false); clearInterval(id); };
    }
    return () => {
      cancelled = true;
      setMeFocused(false);
    };
  }, [db]));

  const magicPrev = shellInfo?.magicPrev ?? '-----';
  const magicCurrent = shellInfo?.magicShort ?? '-----';
  const magicNext = shellInfo?.magicNext ?? '-----';
  const displayCohortValue = (value: string) => {
    if (!value) return '—';
    return maskSensitive(value, cohortMasked);
  };

  return (
    <>
      <Stack.Screen
        options={{
          title: 'Me',
          headerShown: Platform.OS !== 'android',
          headerShadowVisible: false,
          headerRight: Platform.OS === 'android' ? undefined : () => (
            <View style={styles.headerActions}>
              <Pressable
                accessibilityRole="button"
                accessibilityLabel="Settings"
                onPress={() => router.push('/(tabs)/me/settings')}
                hitSlop={10}
                style={({ pressed }) => [styles.headerIconBtn, { opacity: pressed ? 0.6 : 1 }]}>
                <GearIcon color={theme.text} />
              </Pressable>
            </View>
          ),
        }}
      />
      {Platform.OS === 'android' ? (
        <View style={[styles.androidPageHeader, { backgroundColor: theme.background }]}>
          <Text style={[styles.androidPageTitle, { color: theme.text }]}>Me</Text>
          <Pressable
            accessibilityRole="button"
            accessibilityLabel="Settings"
            onPress={() => router.push('/(tabs)/me/settings')}
            hitSlop={10}
            style={({ pressed }) => [styles.headerIconBtn, { opacity: pressed ? 0.6 : 1 }]}
          >
            <GearIcon color={theme.text} />
          </Pressable>
        </View>
      ) : null}
      <ScrollView
        style={{ backgroundColor: theme.background }}
        contentInsetAdjustmentBehavior="automatic"
        contentContainerStyle={[styles.content, { paddingBottom: bottomInset }]}>
        {Platform.OS === 'android' ? <NativeMeSummary style={{ height: identityHeight }} model={JSON.stringify({ palette: theme, mode: 'identity', ownerId: activeIdentity?.identityId ?? '', nickname: activeIdentity?.nickname ?? '', avatar: activeIdentity?.avatarId ?? 1 })}
          onContentSize={({ nativeEvent }) => setIdentityHeight(Math.ceil(nativeEvent.height))}
          onAction={({ nativeEvent }) => {
            if (nativeEvent.action === 'qr') router.push('/identity-qr');
            else if (nativeEvent.action === 'avatar') { setAvatarDraft(normalizeAvatarId(activeIdentity?.avatarId)); setAvatarOpen(true); }
          }} /> : (        <View style={[styles.card, { backgroundColor: theme.backgroundElement }]}>
          <View style={styles.cardHeader}>
            <View
              accessible
              accessibilityRole="header"
              accessibilityLabel="Identity"
              style={styles.sectionIconWrap}>
              <IdentityIcon size={22} color={theme.tint} />
            </View>
            <View style={styles.cardHeaderActions}>
              <Pressable
                accessibilityRole="button"
                accessibilityLabel="Show identity QR"
                onPress={() => router.push('/identity-qr')}
                hitSlop={10}
                style={({ pressed }) => [styles.cardEyeBtn, { opacity: pressed ? 0.6 : 1 }]}>
                <QrCodeIcon size={20} color={theme.text} />
              </Pressable>
              <Pressable
                accessibilityRole="button"
                accessibilityLabel={identityMasked ? 'Show identity' : 'Mask identity'}
                onPress={() => setIdentityMasked((v) => !v)}
                hitSlop={10}
                style={({ pressed }) => [styles.cardEyeBtn, { opacity: pressed ? 0.6 : 1 }]}>
                {identityMasked ? (
                  <EyeOffIcon color={theme.text} />
                ) : (
                  <EyeIcon color={theme.text} />
                )}
              </Pressable>
            </View>
          </View>

          <View style={styles.profileRow}>
            <IdentityAvatar
              avatarId={activeIdentity?.avatarId}
              size={64}
              onPress={() => {
                setAvatarDraft(normalizeAvatarId(activeIdentity?.avatarId));
                setAvatarOpen(true);
              }}
            />
            <View style={styles.details}>
            <Text style={[styles.fieldLabel, { color: theme.textSecondary }]}>Nickname</Text>
            <Text style={[styles.nickname, { color: theme.text, fontFamily: Fonts.rounded }]}>
              {maskSensitive(activeIdentity?.nickname, identityMasked)}
            </Text>
            <Text style={[styles.fieldLabel, { color: theme.textSecondary }]}>Identity ID</Text>
            <Text style={{ color: theme.textSecondary, fontSize: 12 }} selectable={!identityMasked}>
              {maskSensitive(activeIdentity?.identityId, identityMasked)}
            </Text>
            <Text style={[styles.avatarHint, { color: theme.textSecondary }]}>
              Tap avatar to change
            </Text>
            </View>
          </View>
        </View>)}


        <MeSponsoredBanner />

        {Platform.OS === 'android' ? <NativeMeSummary style={{ height: cohortHeight }} model={JSON.stringify({ palette: theme, mode: 'cohort', ownerId: activeIdentity?.identityId ?? '', active: meFocused })}
          onContentSize={({ nativeEvent }) => setCohortHeight(Math.ceil(nativeEvent.height))}
          onAction={({ nativeEvent }) => { if (nativeEvent.action === 'cohort') router.push('/(tabs)/me/cohort' as Href); }} /> : (        <View style={[styles.card, { backgroundColor: theme.backgroundElement }]}>
          <View style={styles.cardHeader}>
            <Pressable accessibilityRole="button" accessibilityLabel="Cohort details" onPress={() => router.push('/(tabs)/me/cohort' as Href)} style={[styles.sectionTitleWithIcon, styles.summaryTitle]}>
              <CohortIcon size={22} color={theme.tint} />
              <Text style={[styles.section, { color: theme.text }]}>Cohort</Text>
            </Pressable>
            <View style={styles.cardHeaderActions}>
              <Pressable accessibilityRole="button" accessibilityLabel={cohortMasked ? 'Show cohort summary' : 'Mask cohort summary'} onPress={() => setCohortMasked((v) => !v)} hitSlop={10} style={styles.cardEyeBtn}>
                {cohortMasked ? <EyeOffIcon color={theme.text} /> : <EyeIcon color={theme.text} />}
              </Pressable>
            </View>
          </View>
          <View style={styles.queueSummary}>
            <QueueCell label="T-10" value={displayCohortValue(magicPrev)} theme={theme} />
            <QueueCell label="T" value={displayCohortValue(magicCurrent)} theme={theme} current />
            <QueueCell label="T+10" value={displayCohortValue(magicNext)} theme={theme} />
            <Pressable accessibilityRole="button" accessibilityLabel="Open cohort details" onPress={() => router.push('/(tabs)/me/cohort' as Href)} style={styles.queueDetailsButton}>
              <ChevronRightIcon size={22} color={theme.textSecondary} />
            </Pressable>
          </View>
          <Text style={[styles.hint, { color: theme.textSecondary }]}>Time slot · {shellInfo?.slot ?? '—'} · 10 s</Text>
        </View>)}


        <RoomPassphraseCard cohortPrefix={roomPrefix} scanHref="/(tabs)/me/scan?source=me" />

        {Platform.OS === 'android' ? <NativeMeActions style={{ height: 160, marginTop: 16 }} palette={JSON.stringify(theme)} onAction={({ nativeEvent }) => {
          if (nativeEvent.action === 'scan') { markMeScanTap(); router.push('/(tabs)/me/scan?source=me' as Href); }
          else if (nativeEvent.action === 'files') router.push('/(tabs)/me/files?source=me' as Href);
          else if (nativeEvent.action === 'migrate') router.push('/(tabs)/me/migrate?source=me' as Href);
        }} /> : <View style={styles.actions}>
          <AppButton
            title="Device Migration"
            variant="secondary"
            quietPress
            onPress={() => router.push('/(tabs)/me/migrate?source=me' as Href)}
            icon={<DeviceMigrateIcon size={18} color={theme.text} />}
          />
          <AppButton
            title="Files Transfer"
            variant="secondary"
            quietPress
            onPressIn={() => {
              if (Platform.OS !== 'android' && db) void warmFilesScreenSnapshot(db).catch(() => undefined);
            }}
            onPress={() => router.push('/(tabs)/me/files?source=me' as Href)}
            icon={<FilesTransferIcon size={18} color={theme.text} />}
          />
          <AppButton
            title="Scan"
            variant="secondary"
            quietPress
            onPress={() => {
              markMeScanTap();
              router.push('/(tabs)/me/scan?source=me' as Href);
            }}
            icon={<ScanIcon size={18} color={theme.text} />}
          />
        </View>}

        <Text style={[styles.footnote, { color: theme.textSecondary }]}>
          Tap the eye on each card to mask or reveal that section. Rename accounts in Settings →
          Account → Edit.
        </Text>
      </ScrollView>

      {Platform.OS === 'android' ? <NativeAccountEditor style={{ height: 1 }} model={JSON.stringify({ palette: theme, visible: avatarOpen, key: activeIdentity?.identityId ?? 'avatar', title: 'Choose avatar', nickname: 'avatar', avatar: avatarDraft, avatarOnly: true, busy: avatarBusy })}
        onAction={({ nativeEvent }) => {
          if (nativeEvent.action === 'cancel' && !avatarBusy) setAvatarOpen(false);
          else if (nativeEvent.action === 'save' && !avatarBusy) {
            setAvatarBusy(true);
            void setActiveAvatar(normalizeAvatarId(nativeEvent.avatar)).then(() => setAvatarOpen(false)).catch((e) => Alert.alert('Avatar update failed', e instanceof Error ? e.message : 'Unknown error')).finally(() => setAvatarBusy(false));
          }
        }} /> : <Modal
        visible={avatarOpen}
        transparent
        animationType="fade"
        onRequestClose={avatarBusy ? undefined : () => setAvatarOpen(false)}>
        <Pressable
          style={styles.modalBackdrop}
          onPress={avatarBusy ? undefined : () => setAvatarOpen(false)}>
          <MotionPressableCard
            onPress={(e) => e.stopPropagation()}
            style={[
              styles.modalCard,
              {
                backgroundColor: theme.backgroundElement,
              },
            ]}>
            <Text style={[styles.modalTitle, { color: theme.text, fontFamily: Fonts.rounded }]}>
              Choose avatar
            </Text>
            <AvatarPicker value={avatarDraft} onChange={setAvatarDraft} />
            <View style={styles.modalActions}>
              <AppButton
                title="Cancel"
                variant="ghost"
                style={{ flex: 1, minHeight: 44 }}
                disabled={avatarBusy}
                onPress={() => setAvatarOpen(false)}
              />
              <AppButton
                title={avatarBusy ? 'Saving…' : 'Save'}
                style={{ flex: 1, minHeight: 44 }}
                disabled={avatarBusy}
                onPress={() => {
                  void (async () => {
                    setAvatarBusy(true);
                    try {
                      await setActiveAvatar(avatarDraft);
                      setAvatarOpen(false);
                    } catch (e) {
                      Alert.alert(
                        'Avatar update failed',
                        e instanceof Error ? e.message : 'Unknown error'
                      );
                    } finally {
                      setAvatarBusy(false);
                    }
                  })();
                }}
              />
            </View>
          </MotionPressableCard>
        </Pressable>
      </Modal>}
    </>
  );
}

function QueueCell({ label, value, theme, current = false }: { label: string; value: string; theme: ReturnType<typeof useTheme>; current?: boolean }) {
  return (
    <View style={[styles.queueCell, current && { backgroundColor: theme.tintMuted }]}>
      <View style={styles.queueLabelRow}>
        <Text style={[styles.queueLabel, { color: current ? theme.tint : theme.textSecondary }]}>{label}</Text>
        <CohortSlotIcon size={12} color={current ? theme.tint : theme.textSecondary} active={current} />
      </View>
      <Text style={[styles.queueValue, { color: current ? theme.text : theme.textSecondary }]} numberOfLines={1} ellipsizeMode="middle">{value}</Text>
    </View>
  );
}

const styles = StyleSheet.create({
  androidPageHeader: {
    height: 56,
    paddingHorizontal: 20,
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
  },
  androidPageTitle: {
    fontSize: 20,
    fontWeight: '700',
  },
  headerActions: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 4,
    paddingRight: Spacing.two,
  },
  headerIconBtn: {
    width: 36,
    height: 36,
    alignItems: 'center',
    justifyContent: 'center',
  },
  content: {
    padding: Spacing.three,
    gap: Spacing.three,
  },
  card: {
    borderRadius: 18,
    padding: Spacing.three,
    gap: Spacing.two,
  },
  cardHeader: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    minHeight: 48,
  },
  sectionTitleWithIcon: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: Spacing.two,
  },
  summaryTitle: {
    flex: 1,
  },
  headerText: {
    flexShrink: 1,
    gap: 2,
  },
  sectionIconWrap: {
    width: 28,
    height: 28,
    alignItems: 'center',
    justifyContent: 'center',
  },
  cardHeaderActions: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 2,
  },
  cardEyeBtn: {
    width: 32,
    height: 32,
    alignItems: 'center',
    justifyContent: 'center',
  },
  queueSummary: { flexDirection: 'row', alignItems: 'stretch', gap: 6 },
  queueDetailsButton: { width: 28, alignItems: 'center', justifyContent: 'center' },
  queueCell: { flex: 1, minWidth: 0, borderRadius: 10, paddingHorizontal: 8, paddingVertical: 7, gap: 3 },
  queueLabelRow: { flexDirection: 'row', alignItems: 'center', gap: 4 },
  queueLabel: { fontSize: 10, fontWeight: '700', letterSpacing: 0.4 },
  queueValue: { fontSize: 11, fontFamily: Fonts.mono },
  brand: {
    fontSize: 18,
    fontWeight: '800',
  },
  section: {
    fontSize: 17,
    fontWeight: '700',
  },
  fieldLabel: {
    fontSize: 12,
    fontWeight: '600',
    marginTop: Spacing.one,
  },
  hint: {
    fontSize: 11,
    lineHeight: 15,
  },
  nickname: {
    fontSize: 28,
    fontWeight: '700',
  },
  avatarHint: {
    fontSize: 12,
    marginTop: 6,
  },
  profileRow: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: Spacing.three,
  },
  details: {
    flex: 1,
    gap: 2,
  },
  modalBackdrop: {
    flex: 1,
    backgroundColor: 'rgba(0,0,0,0.45)',
    justifyContent: 'center',
    padding: Spacing.four,
  },
  modalCard: {
    borderRadius: 18,
    padding: Spacing.three,
    gap: Spacing.two,
  },
  modalTitle: {
    fontSize: 18,
    fontWeight: '700',
  },
  modalActions: {
    flexDirection: 'row',
    gap: Spacing.two,
    marginTop: Spacing.one,
  },
  row: {
    flexDirection: 'row',
    flexWrap: 'wrap',
    gap: Spacing.two,
    marginTop: Spacing.two,
  },
  fpBlock: {
    borderRadius: 12,
    padding: Spacing.two,
    gap: 4,
  },
  cohortSlotRow: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: Spacing.one,
  },
  fpRow: {
    fontSize: 12,
    fontFamily: Fonts.mono,
  },
  fpRowCurrent: {
    fontSize: 13,
    fontWeight: '700',
    fontFamily: Fonts.mono,
  },
  actions: {
    gap: Spacing.two,
  },
  footnote: {
    fontSize: 12,
    lineHeight: 17,
  },
});
