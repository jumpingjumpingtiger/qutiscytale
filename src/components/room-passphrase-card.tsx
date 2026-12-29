import ChatThreadModule, { NativeRoomCard, NativeRoomSetup } from 'chat-thread';
import { AppAlert as Alert } from '@/components/app-alert';
import * as Clipboard from 'expo-clipboard';
import {Directory, File, Paths } from 'expo-file-system';
import * as FileSystemLegacy from 'expo-file-system/legacy';
import { router, type Href } from 'expo-router';
import { type ReactNode, type RefObject, useCallback, useEffect, useRef, useState } from 'react';
import {
  Platform, ScrollView, StyleSheet, Text, TextInput, View} from 'react-native';
import { MotionModal as Modal, MotionCard } from '@/components/motion-modal';
import { InteractionPressable as Pressable } from '@/components/interaction-pressable';
import QRCode from 'react-native-qrcode-svg';

import {
  ChevronDownIcon,
  ChevronLeftIcon,
  ChevronRightIcon,
  CheckIcon,
  CloseIcon,
  CopyIcon,
  KeyIcon,
  PowerOffIcon,
  RefreshIcon,
  ScanIcon,
  ShareIcon,
} from '@/components/qr-icons';
import { AppButton } from '@/components/ui';
import { Fonts, Spacing } from '@/constants/theme';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import {
  applyRoomPassphraseToNative,
  buildRoomPassphraseQrJson,
  createLocalRoomPassphrase,
  DEFAULT_EXPIRY_AMOUNT,
  DEFAULT_EXPIRY_UNIT,
  disableRoomPassphrase,
  defaultExpiryAmountForUnit,
  durationToExpiresAt,
  formatExpiry,
  getUiState,
  isValidPhrase,
  isValidPin6,
  loadRoomPassphrase,
  loadRoomPassphraseSummary,
  randomPhrase,
  randomPin6,
  subscribeRoomPassphrase,
  validateExpiryDuration,
  PIN_CHARSET,
  type ExpiryUnit,
  type RoomPassphraseMode,
  type RoomPassphraseRecord,
} from '@/services/room-passphrase';

type SharePane = 'qr' | 'secret';

/** Match QR pad visual height so QR ↔ phrase toggle does not resize the stage. */
const SECRET_BOX_HEIGHT = 184;
/** “random words…” placeholder + typed words. */
const PHRASE_FIELD_FONT_SIZE = 18;
const PHRASE_FIELD_LINE_HEIGHT = 26;
/** Phrase tab / Random. */
const MODAL_FIELD_FONT_SIZE = 16;
const MODAL_FIELD_LINE_HEIGHT = 24;
const PHRASE_VISIBLE_LINES = 4;
const PHRASE_INPUT_PAD_V = Spacing.two;
const PHRASE_INPUT_PAD_H = Spacing.three;
const PHRASE_INNER_HEIGHT = PHRASE_FIELD_LINE_HEIGHT * PHRASE_VISIBLE_LINES;
const PHRASE_BOX_HEIGHT = PHRASE_INNER_HEIGHT + PHRASE_INPUT_PAD_V * 2;
const PHRASE_CLEAR_SLOT = 36;
const EXPIRY_UNITS = [
  { id: 'min' as const, label: 'min' },
  { id: 'hour' as const, label: 'hr' },
  { id: 'day' as const, label: 'day' },
];

function sanitizePin6Input(text: string): string {
  const upper = text.toUpperCase();
  let out = '';
  for (const ch of upper) {
    if (PIN_CHARSET.includes(ch)) out += ch;
  }
  return out.slice(0, 6);
}

function Pin6Input({
  value,
  onChangeText,
  textColor,
  mutedColor,
  borderColor,
  accentColor,
}: {
  value: string;
  onChangeText: (next: string) => void;
  textColor: string;
  mutedColor: string;
  borderColor: string;
  accentColor: string;
}) {
  const inputRef = useRef<TextInput>(null);
  const [focused, setFocused] = useState(false);

  return (
    <Pressable
      accessibilityRole="button"
      accessibilityLabel="Quick PIN, 6 characters"
      onPress={() => inputRef.current?.focus()}
      style={styles.pinTapArea}>
      <View style={styles.pinRow}>
        {Array.from({ length: 6 }).map((_, i) => {
          const ch = value[i];
          const active = focused && i === value.length;
          const filled = Boolean(ch);
          return (
            <View
              key={i}
              style={[
                styles.pinCell,
                {
                  borderColor: active ? accentColor : borderColor,
                  backgroundColor: filled ? 'transparent' : 'transparent',
                },
              ]}>
              <Text
                style={[
                  styles.pinChar,
                  {
                    color: filled ? textColor : mutedColor,
                    fontFamily: Fonts.rounded,
                  },
                ]}>
                {ch ?? '_'}
              </Text>
            </View>
          );
        })}
      </View>
      <TextInput
        ref={inputRef}
        value={value}
        onChangeText={(text) => onChangeText(sanitizePin6Input(text))}
        maxLength={6}
        autoCapitalize="characters"
        autoCorrect={false}
        caretHidden
        onFocus={() => setFocused(true)}
        onBlur={() => setFocused(false)}
        style={styles.pinHiddenInput}
      />
    </Pressable>
  );
}

function PhraseInputBox({
  value,
  onChangeText,
  textColor,
  mutedColor,
  borderColor,
  backgroundColor,
}: {
  value: string;
  onChangeText: (next: string) => void;
  textColor: string;
  mutedColor: string;
  borderColor: string;
  backgroundColor: string;
}) {
  return (
    <View
      style={[
        styles.phraseFieldWrap,
        { borderColor, backgroundColor, height: PHRASE_BOX_HEIGHT },
      ]}>
      <View style={styles.phraseInputViewport}>
        {value.length === 0 ? (
          <Text
            allowFontScaling={false}
            maxFontSizeMultiplier={1}
            pointerEvents="none"
            style={[styles.phraseFieldText, styles.phrasePlaceholder, { color: mutedColor }]}>
            random words…
          </Text>
        ) : null}
        <TextInput
          value={value}
          onChangeText={onChangeText}
          autoCapitalize="none"
          autoCorrect={false}
          spellCheck={false}
          autoComplete="off"
          allowFontScaling={false}
          maxFontSizeMultiplier={1}
          multiline
          scrollEnabled
          textAlignVertical="top"
          placeholder=""
          underlineColorAndroid="transparent"
          {...(Platform.OS === 'android'
            ? {
                importantForAutofill: 'no' as const,
                keyboardType: 'visible-password' as const,
                secureTextEntry: false,
                textBreakStrategy: 'simple' as const,
              }
            : null)}
          style={[
            styles.phraseFieldText,
            Platform.OS === 'android' ? styles.phraseFieldInputAndroid : null,
            styles.phraseFieldInput,
            {
              color: textColor,
              backgroundColor,
              height: PHRASE_INNER_HEIGHT,
              minHeight: PHRASE_INNER_HEIGHT,
              maxHeight: PHRASE_INNER_HEIGHT,
            },
          ]}
        />
      </View>
    </View>
  );
}

export function RoomPassphraseCard({ cohortPrefix = '—', scanHref = '/scan', nativeActionRef, onNativeRevision }: {
  cohortPrefix?: string; scanHref?: string;
  nativeActionRef?: RefObject<((action: string) => void) | null>;
  onNativeRevision?: (revision: string) => void;
}) {
  const roomScanHref = `${scanHref}${scanHref.includes('?') ? '&' : '?'}intent=room_passphrase` as Href;
  const theme = useTheme();
  const { activeIdentity, lanAvailable, lanPresenceActive, startLanPresence, stopLanPresence } = useApp();
  const [expanded, setExpanded] = useState(false);
  const [nativeHeight, setNativeHeight] = useState(100);
  const [record, setRecord] = useState<RoomPassphraseRecord | null>(null);
  const [recordReady, setRecordReady] = useState(false);
  const [now, setNow] = useState(() => Date.now());
  const [pane, setPane] = useState<SharePane>('qr');
  const [setupVisible, setSetupVisible] = useState(false);
  const [setupMode, setSetupMode] = useState<RoomPassphraseMode>('phrase');
  const [setupPhrase, setSetupPhrase] = useState('');
  const [setupPin6, setSetupPin6] = useState('');
  const [setupExpiryAmount, setSetupExpiryAmount] = useState(String(DEFAULT_EXPIRY_AMOUNT));
  const [setupExpiryUnit, setSetupExpiryUnit] = useState<ExpiryUnit>(DEFAULT_EXPIRY_UNIT);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [copied, setCopied] = useState(false);
  const [setupCopied, setSetupCopied] = useState(false);
  const qrRef = useRef<{ toDataURL: (cb: (data: string) => void) => void } | null>(null);

  const refreshRecord = useCallback(async () => {
    try { setRecord(await loadRoomPassphraseSummary()); setNow(Date.now()); }
    finally { setRecordReady(true); }
  }, []);

  const refreshLanIfActive = useCallback(async () => {
    if (!lanAvailable || !lanPresenceActive) return;
    await stopLanPresence();
    await startLanPresence();
  }, [lanAvailable, lanPresenceActive, startLanPresence, stopLanPresence]);

  useEffect(() => {
    void refreshRecord();
    return subscribeRoomPassphrase(() => {
      void refreshRecord();
    });
  }, [refreshRecord]);

  useEffect(() => {
    if (Platform.OS === 'android') return;
    // Tick UI countdown only. Re-push secret so expiry can flip to placeholder;
    // native ignores identical secrets (no cohort tear-down). Never stop/start LAN here.
    const id = setInterval(() => {
      const t = Date.now();
      setNow(t);
      void applyRoomPassphraseToNative().then(() => refreshRecord());
    }, 30_000);
    return () => clearInterval(id);
  }, [refreshRecord]);

  const uiState = getUiState(record, now);
  const activeRecord =
    record && uiState !== 'off' && uiState !== 'expired' ? record : null;
  const qrPayload = Platform.OS === 'android' ? null : activeRecord ? buildRoomPassphraseQrJson(activeRecord) : null;
  const canRevealSecret = uiState === 'active_local';
  const sharePane: SharePane = canRevealSecret ? pane : 'qr';

  async function onDisable() {
    setBusy(true);
    setError(null);
    try {
      await disableRoomPassphrase();
      setPane('qr');
      await refreshLanIfActive();
      await refreshRecord();
    } finally {
      setBusy(false);
    }
  }

  function confirmDisable() {
    Alert.alert(
      'Turn off room passphrase',
      'This device returns to the default LAN cohort. Peers still using this passphrase will not see you.',
      [
        { text: 'Cancel', style: 'cancel' },
        { text: 'Turn off', style: 'destructive', onPress: () => void onDisable() },
      ]
    );
  }

  async function onSetupRandom() {
    setError(null);
    if (setupMode === 'pin6') {
      setSetupPin6(await randomPin6());
    } else {
      setSetupPhrase(await randomPhrase());
    }
  }

  async function onCreate(draft?: { mode: RoomPassphraseMode; secret: string; amount: string; unit: ExpiryUnit }) {
    setError(null);
    const selectedMode = draft?.mode ?? setupMode;
    const selectedUnit = draft?.unit ?? setupExpiryUnit;
    const secret = draft?.secret.trim() ?? (setupMode === 'pin6' ? setupPin6 : setupPhrase).trim();
    if (selectedMode === 'pin6' && !isValidPin6(secret)) {
      setError('Enter a 6-character quick PIN (A–Z, 0–9).');
      return;
    }
    if (selectedMode === 'phrase' && !isValidPhrase(secret)) {
      setError('Enter a phrase of at least 4 characters.');
      return;
    }
    const hours = Number(draft?.amount ?? setupExpiryAmount);
    const expiryError = validateExpiryDuration(hours, selectedUnit);
    if (expiryError) {
      setError(expiryError);
      return;
    }
    setBusy(true);
    try {
      await createLocalRoomPassphrase({
        mode: selectedMode,
        secret,
        expiresAt: durationToExpiresAt(hours, selectedUnit),
      });
      setSetupVisible(false);
      setSetupPhrase('');
      setSetupPin6('');
      setPane('qr');
      setExpanded(true);
      await refreshLanIfActive();
      await refreshRecord();
    } catch (e) {
      setError(e instanceof Error ? e.message : 'Could not create room passphrase.');
    } finally {
      setBusy(false);
    }
  }

  function openSetup(mode: RoomPassphraseMode = 'phrase') {
    setSetupMode(mode);
    setSetupPhrase('');
    setSetupPin6('');
    setSetupExpiryAmount(String(DEFAULT_EXPIRY_AMOUNT));
    setSetupExpiryUnit(DEFAULT_EXPIRY_UNIT);
    setError(null);
    setSetupCopied(false);
    setSetupVisible(true);
  }

  function confirmRegenerate() {
    Alert.alert(
      'Generate a new passphrase',
      'The current room ends immediately. Anyone still using the old QR or PIN will not find you until they scan or enter the new one.',
      [
        { text: 'Cancel', style: 'cancel' },
        {
          text: 'Generate new',
          onPress: () => openSetup(record?.mode ?? 'phrase'),
        },
      ]
    );
  }

  async function copySecret() {
    if (!activeRecord) return;
    if (Platform.OS === 'android' && ChatThreadModule.copyRoomPassphrase) {
      await ChatThreadModule.copyRoomPassphrase();
    } else {
      const full = await loadRoomPassphrase();
      if (!full) return;
      await Clipboard.setStringAsync(full.secret);
    }
    setCopied(true);
    setTimeout(() => setCopied(false), 1000);
  }

  async function copySetupPhrase() {
    const trimmed = setupPhrase.trim();
    if (!trimmed) return;
    await Clipboard.setStringAsync(trimmed);
    setSetupCopied(true);
    setTimeout(() => setSetupCopied(false), 1000);
  }

  async function shareQrImage() {
    if (Platform.OS === 'android') {
      try {
        const uri = await ChatThreadModule.exportCurrentRoomQrImage();
        const Sharing = await import('expo-sharing');
        if (await Sharing.isAvailableAsync()) await Sharing.shareAsync(uri, { mimeType: 'image/png', dialogTitle: 'Share room QR' });
      } catch (e) { Alert.alert('Share failed', e instanceof Error ? e.message : 'Could not share QR.'); }
      return;
    }
    if (!qrRef.current) return;
    try {
      const dataUrl: string = await new Promise((resolve, reject) => {
        qrRef.current?.toDataURL((data) => {
          if (data) resolve(data);
          else reject(new Error('Could not encode QR'));
        });
      });
      const dir = new Directory(Paths.cache, 'room-passphrase');
      if (!dir.exists) dir.create({ intermediates: true, idempotent: true });
      const dest = new File(dir, `room-qr-${Date.now()}.png`);
      if (dest.exists) dest.delete();
      await FileSystemLegacy.writeAsStringAsync(dest.uri, dataUrl, {
        encoding: FileSystemLegacy.EncodingType.Base64,
      });
      const Sharing = await import('expo-sharing');
      if (await Sharing.isAvailableAsync()) {
        await Sharing.shareAsync(dest.uri, {
          mimeType: 'image/png',
          dialogTitle: 'Share room QR',
        });
      }
    } catch (e) {
      Alert.alert('Share failed', e instanceof Error ? e.message : 'Could not share QR.');
    }
  }

  const collapsedHint =
    uiState === 'off'
      ? 'Off — default LAN cohort.'
      : uiState === 'expired'
        ? 'Expired — generate new or scan a QR.'
        : `Active until ${formatExpiry(record!.expiresAt)}`;

  const handleNativeAction = (action: string) => {
    if (action === 'enable') openSetup();
    else if (action === 'scan') router.push(roomScanHref);
    else if (action === 'new') { if (uiState === 'expired') openSetup(record?.mode ?? 'phrase'); else confirmRegenerate(); }
    else if (action === 'off') confirmDisable();
    else if (action === 'copy' && canRevealSecret) void copySecret();
    else if (action === 'share') void shareQrImage();
  };
  useEffect(() => {
    if (!nativeActionRef) return;
    nativeActionRef.current = handleNativeAction;
    return () => { nativeActionRef.current = null; };
  });
  useEffect(() => {
    onNativeRevision?.(JSON.stringify([uiState, record?.expiresAt, busy, recordReady, error]));
  }, [onNativeRevision, uiState, record?.expiresAt, busy, recordReady, error]);

  return (
    <>
      {nativeActionRef ? null : Platform.OS === 'android' ? <NativeRoomCard style={{ height: nativeHeight }} model={JSON.stringify({ palette: theme, ownerId: activeIdentity?.identityId ?? '', title: 'Room', state: uiState, expiresAt: record?.expiresAt ?? 0, busy: busy || !recordReady, error: error ?? '' })}
        onContentSize={({ nativeEvent }) => setNativeHeight(Math.ceil(nativeEvent.height))}
        onAction={({ nativeEvent }) => {
          handleNativeAction(nativeEvent.action);
        }} /> : (      <View
        style={[styles.card, { backgroundColor: theme.backgroundElement, borderColor: theme.border }]}>
        <Pressable
          accessibilityRole="button"
          accessibilityState={{ expanded }}
          accessibilityLabel={expanded ? 'Collapse room' : 'Expand room'}
          onPress={() => setExpanded((v) => !v)}
          hitSlop={8}
          style={({ pressed }) => [styles.headerPress, { opacity: pressed ? 0.7 : 1 }]}>
          <View style={styles.headerText}>
            <View style={styles.sectionTitleRow}>
              <KeyIcon size={22} color={theme.tint} />
              <Text style={[styles.section, { color: theme.text }]}>
                {cohortPrefix && cohortPrefix !== '—' ? `Room · ${cohortPrefix}` : 'Room'}
              </Text>
            </View>
            {!expanded ? (
              <Text style={[styles.collapsedHint, { color: theme.textSecondary }]}>
                {collapsedHint}
              </Text>
            ) : null}
          </View>
          <View style={styles.chevronHit}>
            {expanded ? (
              <ChevronDownIcon size={22} color={theme.textSecondary} />
            ) : (
              <ChevronRightIcon size={22} color={theme.textSecondary} />
            )}
          </View>
        </Pressable>

        {expanded ? (
          <View style={styles.body}>
            {uiState === 'off' ? (
              <>
                <Text style={[styles.hint, { color: theme.textSecondary }]}>
                  Room passphrase off — using default LAN cohort. Enable to create a temporary
                  private room on this Wi‑Fi, or scan another device&apos;s room QR.
                </Text>
                <View style={styles.actionRow}>
                  <IconTextButton
                    label="Enable"
                    color={theme.tint}
                    onPress={() => openSetup()}
                    icon={<KeyIcon size={18} color={theme.tint} />}
                  />
                  <IconTextButton
                    label="Scan"
                    color={theme.text}
                    onPress={() => router.push(roomScanHref)}
                    icon={<ScanIcon size={18} color={theme.text} />}
                  />
                </View>
              </>
            ) : null}

            {uiState === 'expired' ? (
              <>
                <Text style={[styles.hint, { color: theme.textSecondary }]}>
                  Expired — generate a new passphrase or scan another device&apos;s QR. There is no
                  renew; old cohort is dead.
                </Text>
                <View style={styles.actionRow}>
                  <IconTextButton
                    label="New"
                    color={theme.text}
                    onPress={() => openSetup(record?.mode ?? 'phrase')}
                    icon={<RefreshIcon size={18} color={theme.text} />}
                  />
                  <IconTextButton
                    label="Scan"
                    color={theme.text}
                    onPress={() => router.push(roomScanHref)}
                    icon={<ScanIcon size={18} color={theme.text} />}
                  />
                  <IconTextButton
                    label="Off"
                    color={theme.danger}
                    onPress={confirmDisable}
                    icon={<PowerOffIcon size={18} color={theme.danger} />}
                  />
                </View>
              </>
            ) : null}

            {activeRecord && qrPayload ? (
              <>
                <Text style={[styles.hint, { color: theme.textSecondary }]}>
                  {uiState === 'active_imported'
                    ? 'Joined via scan — ask the creator if you need the passphrase text.'
                    : 'Share this QR in person. Same Wi‑Fi + same active passphrase = same cohort.'}
                </Text>
                <Text style={[styles.fieldLabel, { color: theme.textSecondary }]}>
                  Active until {formatExpiry(activeRecord.expiresAt)}
                </Text>

                <View
                  style={[
                    styles.shareStage,
                    {
                      backgroundColor:
                        sharePane === 'secret' ? theme.backgroundSelected : theme.background,
                      borderColor: theme.border,
                    },
                  ]}>
                  {canRevealSecret ? (
                    <Pressable
                      accessibilityRole="button"
                      accessibilityLabel="Show QR code"
                      hitSlop={12}
                      onPress={() => setPane('qr')}
                      style={styles.paneArrow}>
                      <ChevronLeftIcon
                        size={22}
                        color={sharePane === 'secret' ? theme.text : theme.border}
                      />
                    </Pressable>
                  ) : (
                    <View style={styles.paneArrow} />
                  )}

                  <View style={styles.shareCenter}>
                    {sharePane === 'qr' ? (
                      <>
                        <View style={styles.qrPad}>
                          <QRCode
                            value={qrPayload}
                            size={168}
                            // react-native-qrcode-svg exposes toDataURL on the native ref.
                            ref={qrRef as never}
                          />
                        </View>
                        <Pressable
                          accessibilityRole="button"
                          accessibilityLabel="Share QR image"
                          onPress={() => void shareQrImage()}
                          style={({ pressed }) => [
                            styles.stageAction,
                            { opacity: pressed ? 0.7 : 1 },
                          ]}>
                          <ShareIcon size={16} color={theme.tint} />
                          <Text style={[styles.stageActionLabel, { color: theme.tint }]}>
                            Share QR
                          </Text>
                        </Pressable>
                      </>
                    ) : (
                      <>
                        <Text style={[styles.secretEyebrow, { color: theme.textSecondary }]}>
                          {activeRecord.mode === 'pin6' ? 'Quick PIN' : 'Phrase'}
                        </Text>
                        <View
                          style={[
                            styles.secretBox,
                            {
                              backgroundColor: theme.background,
                              borderColor: theme.border,
                            },
                          ]}>
                          <ScrollView
                            style={styles.secretScroll}
                            contentContainerStyle={styles.secretScrollContent}
                            showsVerticalScrollIndicator
                            nestedScrollEnabled>
                            <Text
                              selectable
                              style={[
                                styles.secretText,
                                activeRecord.mode === 'pin6'
                                  ? styles.secretTextPin
                                  : styles.secretTextPhrase,
                                { color: theme.text, fontFamily: Fonts.rounded },
                              ]}>
                              {activeRecord.secret}
                            </Text>
                          </ScrollView>
                        </View>
                        <Pressable
                          accessibilityRole="button"
                          accessibilityLabel="Copy passphrase"
                          onPress={() => void copySecret()}
                          style={({ pressed }) => [
                            styles.stageAction,
                            { opacity: pressed ? 0.7 : 1 },
                          ]}>
                          <CopyIcon size={16} color={theme.tint} />
                          <Text style={[styles.stageActionLabel, { color: theme.tint }]}>
                            {copied ? 'Copied' : 'Copy'}
                          </Text>
                        </Pressable>
                      </>
                    )}
                  </View>

                  {canRevealSecret ? (
                    <Pressable
                      accessibilityRole="button"
                      accessibilityLabel="Show passphrase"
                      hitSlop={12}
                      onPress={() => setPane('secret')}
                      style={styles.paneArrow}>
                      <ChevronRightIcon
                        size={22}
                        color={sharePane === 'qr' ? theme.text : theme.border}
                      />
                    </Pressable>
                  ) : (
                    <View style={styles.paneArrow} />
                  )}
                </View>

                {canRevealSecret ? (
                  <View style={styles.dots}>
                    <View
                      style={[
                        styles.dot,
                        { backgroundColor: sharePane === 'qr' ? theme.tint : theme.border },
                      ]}
                    />
                    <View
                      style={[
                        styles.dot,
                        { backgroundColor: sharePane === 'secret' ? theme.tint : theme.border },
                      ]}
                    />
                  </View>
                ) : null}

                <View style={styles.actionRow}>
                  <IconTextButton
                    label="Scan"
                    color={theme.text}
                    onPress={() => router.push(roomScanHref)}
                    icon={<ScanIcon size={18} color={theme.text} />}
                  />
                  {canRevealSecret ? (
                    <IconTextButton
                      label="New"
                      color={theme.text}
                      onPress={confirmRegenerate}
                      icon={<RefreshIcon size={18} color={theme.text} />}
                    />
                  ) : null}
                  <IconTextButton
                    label="Off"
                    color={theme.danger}
                    disabled={busy}
                    onPress={confirmDisable}
                    icon={<PowerOffIcon size={18} color={theme.danger} />}
                  />
                </View>
              </>
            ) : null}
          </View>
        ) : null}
      </View>)}


      {Platform.OS === 'android' ? <NativeRoomSetup style={{ height: 1 }} model={JSON.stringify({ palette: theme, visible: setupVisible, mode: setupMode, busy, error: error ?? '' })} onAction={({ nativeEvent }) => {
        if (nativeEvent.action === 'cancel') { if (!busy) setSetupVisible(false); }
        else if (nativeEvent.action === 'created') {
          // Android has already persisted and applied the draft. Do not save it
          // again or send the secret across the bridge.
          setSetupVisible(false);
          setSetupPhrase('');
          setSetupPin6('');
          setPane('qr');
          setExpanded(true);
          setError(null);
          void refreshRecord();
        }
        else if (nativeEvent.action === 'error') {
          setError(typeof nativeEvent.message === 'string' ? nativeEvent.message : 'Could not create room passphrase.');
        }
      }} /> : <Modal
        visible={setupVisible}
        transparent
        animationType="fade"
        onRequestClose={() => setSetupVisible(false)}>
        <View style={styles.modalBackdrop}>
          <MotionCard
            style={[
              styles.modalCard,
              { backgroundColor: theme.backgroundElement, borderColor: theme.border },
            ]}>
            <View style={styles.modeRow}>
              {(['phrase', 'pin6'] as const).map((mode) => (
                <Pressable
                  key={mode}
                  onPress={() => {
                    setSetupMode(mode);
                    setError(null);
                  }}
                  style={[
                    styles.modeChip,
                    {
                      backgroundColor: setupMode === mode ? theme.tint : theme.background,
                    },
                  ]}>
                  <Text
                    allowFontScaling={false}
                    maxFontSizeMultiplier={1}
                    style={[
                      styles.modalFieldText,
                      {
                        color: setupMode === mode ? theme.textOnAccent : theme.text,
                      },
                    ]}>
                    {mode === 'pin6' ? 'Quick PIN (6)' : 'Phrase'}
                  </Text>
                </Pressable>
              ))}
            </View>

            <View style={styles.modalBodyStage}>
              {setupMode === 'pin6' ? (
                <Pin6Input
                  value={setupPin6}
                  onChangeText={setSetupPin6}
                  textColor={theme.text}
                  mutedColor={theme.textSecondary}
                  borderColor={theme.border}
                  accentColor={theme.tint}
                />
              ) : (
                <View style={styles.phraseInputRow}>
                  <PhraseInputBox
                    value={setupPhrase}
                    onChangeText={setSetupPhrase}
                    textColor={theme.text}
                    mutedColor={theme.textSecondary}
                    borderColor={theme.border}
                    backgroundColor={theme.background}
                  />
                  <View style={styles.phraseSideTools}>
                    <Pressable
                      accessibilityRole="button"
                      accessibilityLabel="Clear passphrase"
                      disabled={setupPhrase.length === 0}
                      hitSlop={8}
                      onPress={() => setSetupPhrase('')}
                      style={({ pressed }) => [
                        styles.phraseSideToolBtn,
                        { opacity: setupPhrase.length === 0 ? 0.35 : pressed ? 0.65 : 1 },
                      ]}>
                      <CloseIcon size={18} color={theme.textSecondary} />
                    </Pressable>
                    <View style={styles.phraseSideToolSpacer} />
                    <View style={styles.phraseCopySlot}>
                      {setupCopied ? (
                        <View
                          style={[styles.copiedBubble, { backgroundColor: theme.tint }]}
                          pointerEvents="none">
                          <Text allowFontScaling={false} style={[styles.copiedBubbleText, { color: theme.textOnAccent }]}>
                            Copied
                          </Text>
                        </View>
                      ) : null}
                      <Pressable
                        accessibilityRole="button"
                        accessibilityLabel={setupCopied ? 'Copied' : 'Copy passphrase'}
                        disabled={setupPhrase.trim().length === 0}
                        hitSlop={8}
                        onPress={() => void copySetupPhrase()}
                        style={({ pressed }) => [
                          styles.phraseSideToolBtn,
                          {
                            opacity:
                              setupPhrase.trim().length === 0 ? 0.35 : pressed ? 0.65 : 1,
                          },
                        ]}>
                        {setupCopied ? (
                          <CheckIcon size={18} color={theme.tint} />
                        ) : (
                          <CopyIcon size={18} color={theme.textSecondary} />
                        )}
                      </Pressable>
                    </View>
                  </View>
                </View>
              )}
            </View>
            <Pressable
              accessibilityRole="button"
              accessibilityLabel={
                setupMode === 'pin6' ? 'Generate random PIN' : 'Generate random passphrase'
              }
              onPress={() => void onSetupRandom()}
              style={({ pressed }) => [
                styles.randomBtn,
                {
                  backgroundColor: pressed ? theme.tintPressed : theme.tint,
                },
              ]}>
              <RefreshIcon size={18} color={theme.textOnAccent} />
              <Text
                allowFontScaling={false}
                maxFontSizeMultiplier={1}
                style={[styles.modalFieldText, { color: theme.textOnAccent, fontWeight: '700' }]}>
                Random
              </Text>
            </Pressable>

            <View style={styles.expiryRow}>
              <Text style={[styles.expiryPrefix, { color: theme.textSecondary }]}>Expires in</Text>
              <TextInput
                value={setupExpiryAmount}
                onChangeText={(text) => setSetupExpiryAmount(text.replace(/[^0-9]/g, ''))}
                keyboardType="number-pad"
                maxLength={4}
                style={[
                  styles.expiryInput,
                  { color: theme.text, borderColor: theme.border, backgroundColor: theme.background },
                ]}
              />
              <View style={styles.expiryUnitRow}>
                {EXPIRY_UNITS.map(({ id, label }) => (
                  <Pressable
                    key={id}
                    onPress={() => {
                      setSetupExpiryUnit(id);
                      setSetupExpiryAmount(String(defaultExpiryAmountForUnit(id)));
                    }}
                    style={[
                      styles.expiryUnitChip,
                      {
                        backgroundColor: setupExpiryUnit === id ? theme.tint : theme.background,
                      },
                    ]}>
                    <Text
                      style={{
                        color: setupExpiryUnit === id ? theme.textOnAccent : theme.textSecondary,
                        fontSize: 12,
                        fontWeight: '600',
                      }}>
                      {label}
                    </Text>
                  </Pressable>
                ))}
              </View>
            </View>

            {error ? <Text style={[styles.error, { color: theme.tint }]}>{error}</Text> : null}

            <View style={styles.modalActions}>
              <AppButton
                title="Cancel"
                variant="secondary"
                style={styles.modalActionBtnCompact}
                labelStyle={styles.modalActionBtnLabel}
                onPress={() => setSetupVisible(false)}
              />
              <AppButton
                title="Create"
                disabled={busy}
                style={styles.modalActionBtnCompact}
                labelStyle={styles.modalActionBtnLabel}
                onPress={() => void onCreate()}
              />
            </View>
          </MotionCard>
        </View>
      </Modal>}
    </>
  );
}

function IconTextButton({
  label,
  color,
  icon,
  onPress,
  disabled,
}: {
  label: string;
  color: string;
  icon: ReactNode;
  onPress: () => void;
  disabled?: boolean;
}) {
  return (
    <Pressable
      accessibilityRole="button"
      accessibilityLabel={label}
      disabled={disabled}
      onPress={onPress}
      style={({ pressed }) => [
        styles.iconTextBtn,
        { opacity: disabled ? 0.45 : pressed ? 0.65 : 1 },
      ]}>
      {icon}
      <Text style={[styles.iconTextLabel, { color }]}>{label}</Text>
    </Pressable>
  );
}

const styles = StyleSheet.create({
  card: {
    borderWidth: StyleSheet.hairlineWidth,
    borderRadius: 18,
    padding: Spacing.three,
    marginBottom: Spacing.four,
  },
  headerPress: {
    flexDirection: 'row',
    alignItems: 'center',
    minHeight: 48,
  },
  headerText: {
    flex: 1,
    paddingRight: Spacing.two,
  },
  chevronHit: {
    width: 44,
    height: 44,
    alignItems: 'center',
    justifyContent: 'center',
  },
  section: {
    fontSize: 17,
    fontWeight: '600',
  },
  sectionTitleRow: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 8,
  },
  collapsedHint: {
    fontSize: 13,
    lineHeight: 18,
    marginTop: 4,
  },
  body: {
    marginTop: Spacing.three,
    gap: Spacing.three,
  },
  hint: {
    fontSize: 13,
    lineHeight: 18,
  },
  fieldLabel: {
    fontSize: 12,
    marginBottom: 4,
  },
  row: {
    flexDirection: 'row',
    flexWrap: 'wrap',
    gap: Spacing.two,
  },
  modalActions: {
    flexDirection: 'row',
    gap: Spacing.two,
    marginTop: Spacing.one,
  },
  modalActionBtnCompact: {
    flex: 1,
    minHeight: 36,
    paddingHorizontal: Spacing.two,
  },
  modalActionBtnLabel: {
    fontSize: 14,
    fontWeight: '600',
  },
  shareStage: {
    flexDirection: 'row',
    alignItems: 'center',
    borderWidth: StyleSheet.hairlineWidth,
    borderRadius: 12,
    height: 268,
    paddingVertical: Spacing.three,
  },
  paneArrow: {
    width: 40,
    height: 48,
    alignItems: 'center',
    justifyContent: 'center',
  },
  shareCenter: {
    flex: 1,
    alignItems: 'center',
    justifyContent: 'center',
    gap: Spacing.two,
    height: 220,
  },
  qrPad: {
    backgroundColor: '#FFFFFF',
    padding: Spacing.two,
    borderRadius: 8,
    width: SECRET_BOX_HEIGHT,
    height: SECRET_BOX_HEIGHT,
    alignItems: 'center',
    justifyContent: 'center',
  },
  stageAction: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 6,
    paddingVertical: 6,
  },
  stageActionLabel: {
    fontSize: 13,
    fontWeight: '600',
  },
  secretEyebrow: {
    fontSize: 12,
  },
  secretBox: {
    width: SECRET_BOX_HEIGHT,
    height: SECRET_BOX_HEIGHT,
    borderWidth: StyleSheet.hairlineWidth,
    borderRadius: 8,
    overflow: 'hidden',
  },
  secretScroll: {
    flex: 1,
  },
  secretScrollContent: {
    flexGrow: 1,
    justifyContent: 'center',
    paddingHorizontal: Spacing.two,
    paddingVertical: Spacing.two,
  },
  secretText: {
    textAlign: 'center',
    fontWeight: '600',
  },
  secretTextPin: {
    fontSize: 22,
    letterSpacing: 2,
  },
  secretTextPhrase: {
    fontSize: 14,
    lineHeight: 20,
  },
  phraseInputRow: {
    flex: 1,
    flexDirection: 'row',
    alignItems: 'stretch',
    gap: Spacing.one,
    overflow: 'visible',
  },
  modalBodyStage: {
    height: PHRASE_BOX_HEIGHT,
    justifyContent: 'center',
    overflow: 'visible',
  },
  phraseSideTools: {
    width: PHRASE_CLEAR_SLOT,
    height: PHRASE_BOX_HEIGHT,
    alignItems: 'center',
    overflow: 'visible',
    zIndex: 2,
  },
  phraseSideToolBtn: {
    width: 32,
    height: 32,
    alignItems: 'center',
    justifyContent: 'center',
  },
  phraseSideToolSpacer: {
    flex: 1,
  },
  phraseCopySlot: {
    alignItems: 'center',
    position: 'relative',
    overflow: 'visible',
  },
  phraseFieldWrap: {
    flex: 1,
    borderWidth: StyleSheet.hairlineWidth,
    borderRadius: 8,
    overflow: 'hidden',
    paddingHorizontal: PHRASE_INPUT_PAD_H,
    paddingVertical: PHRASE_INPUT_PAD_V,
  },
  phraseInputViewport: {
    height: PHRASE_INNER_HEIGHT,
    position: 'relative',
  },
  phrasePlaceholder: {
    position: 'absolute',
    top: 0,
    left: 0,
    right: 0,
    zIndex: 1,
  },
  modalFieldText: {
    fontSize: MODAL_FIELD_FONT_SIZE,
    lineHeight: MODAL_FIELD_LINE_HEIGHT,
    fontFamily: Fonts.rounded,
    fontWeight: '600',
  },
  /** “random words…” + typed text. */
  phraseFieldText: {
    fontSize: PHRASE_FIELD_FONT_SIZE,
    lineHeight: PHRASE_FIELD_LINE_HEIGHT,
    fontFamily: Fonts.rounded,
    fontWeight: '400',
  },
  /** Mi11 EditText renders ~1sp smaller than Text at the same fontSize. */
  phraseFieldInputAndroid: {
    fontSize: PHRASE_FIELD_FONT_SIZE + 1,
    lineHeight: PHRASE_FIELD_LINE_HEIGHT + 1,
  },
  phraseFieldInput: {
    padding: 0,
    margin: 0,
    width: '100%',
    textDecorationLine: 'none',
    textAlignVertical: 'top',
    ...(Platform.OS === 'android'
      ? {
          borderWidth: 0,
          borderBottomWidth: 0,
          elevation: 0,
        }
      : null),
  },
  copiedBubble: {
    position: 'absolute',
    bottom: 38,
    left: -14,
    borderRadius: 6,
    paddingHorizontal: 12,
    paddingVertical: 6,
    minWidth: 64,
    alignItems: 'center',
    justifyContent: 'center',
    shadowColor: '#000',
    shadowOffset: { width: 0, height: 1 },
    shadowOpacity: 0.12,
    shadowRadius: 3,
    elevation: 3,
    zIndex: 3,
  },
  copiedBubbleText: {
    fontSize: 12,
    fontWeight: '600',
    textAlign: 'center',
    flexShrink: 0,
  },
  pinTapArea: {
    position: 'relative',
    width: '100%',
  },
  pinRow: {
    flexDirection: 'row',
    justifyContent: 'space-between',
    gap: Spacing.two,
  },
  pinCell: {
    flex: 1,
    aspectRatio: 0.82,
    maxWidth: 46,
    borderWidth: StyleSheet.hairlineWidth * 2,
    borderBottomWidth: 2,
    borderRadius: 8,
    alignItems: 'center',
    justifyContent: 'center',
  },
  pinChar: {
    fontSize: 20,
    fontWeight: '700',
    letterSpacing: 1,
  },
  pinHiddenInput: {
    position: 'absolute',
    opacity: 0,
    width: 1,
    height: 1,
  },
  dots: {
    flexDirection: 'row',
    justifyContent: 'center',
    gap: 6,
  },
  dot: {
    width: 6,
    height: 6,
    borderRadius: 3,
  },
  actionRow: {
    flexDirection: 'row',
    justifyContent: 'space-around',
    paddingTop: Spacing.one,
  },
  iconTextBtn: {
    alignItems: 'center',
    minWidth: 72,
    gap: 4,
    paddingVertical: Spacing.two,
  },
  iconTextLabel: {
    fontSize: 12,
    fontWeight: '600',
  },
  modalBackdrop: {
    flex: 1,
    backgroundColor: 'rgba(0,0,0,0.45)',
    justifyContent: 'center',
    padding: Spacing.four,
  },
  modalCard: {
    borderWidth: StyleSheet.hairlineWidth,
    borderRadius: 12,
    padding: Spacing.four,
    gap: Spacing.two,
    maxHeight: '88%',
    overflow: 'visible',
  },
  modeRow: {
    flexDirection: 'row',
    gap: Spacing.two,
  },
  modeChip: {
    borderRadius: 999,
    paddingHorizontal: Spacing.three,
    paddingVertical: Spacing.two,
  },
  expiryRow: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: Spacing.two,
    flexWrap: 'wrap',
  },
  expiryPrefix: {
    fontSize: 13,
  },
  expiryInput: {
    borderWidth: StyleSheet.hairlineWidth,
    borderRadius: 8,
    paddingHorizontal: Spacing.two,
    paddingVertical: 6,
    fontSize: 15,
    minWidth: 52,
    textAlign: 'center',
  },
  expiryUnitRow: {
    flexDirection: 'row',
    gap: 6,
    flex: 1,
  },
  expiryUnitChip: {
    borderRadius: 999,
    paddingHorizontal: 10,
    paddingVertical: 6,
  },
  randomBtn: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'center',
    alignSelf: 'flex-start',
    gap: 8,
    borderRadius: 10,
    paddingHorizontal: Spacing.three + 2,
    paddingVertical: Spacing.two,
    minHeight: 40,
  },
  error: {
    fontSize: 13,
  },
});
