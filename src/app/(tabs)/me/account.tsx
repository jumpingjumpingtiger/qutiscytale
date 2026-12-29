import { useNativeDetail } from '@/components/native-detail';
import { NativeAccountEditor } from 'chat-thread';
import { NativeHostedPage } from '@/components/native-hosted-page';
import { AppAlert as Alert } from '@/components/app-alert';
import {router, Stack } from 'expo-router';
import { useEffect, useRef, useState } from 'react';
import {
  KeyboardAvoidingView, Platform, ScrollView, StyleSheet, Text, TextInput, View} from 'react-native';
import { MotionModal as Modal, MotionPressableCard } from '@/components/motion-modal';
import { InteractionPressable as Pressable } from '@/components/interaction-pressable';

import { AvatarPicker, IdentityAvatar } from '@/components/identity-avatar';
import { AppButton } from '@/components/ui';
import { DEFAULT_AVATAR_ID, normalizeAvatarId, type AvatarId } from '@/constants/avatars';
import { Fonts, Spacing } from '@/constants/theme';
import { useBottomSafePadding } from '@/hooks/use-bottom-safe-padding';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';

export default function AccountScreen() {
  const detail = useNativeDetail();
  const theme = useTheme();
  const {
    activeIdentity,
    identities,
    switchIdentity,
    createNewIdentity,
    renameIdentityById,
    deleteIdentityById,
    setAvatarById,
  } = useApp();
  const bottomInset = useBottomSafePadding(Spacing.five);
  const nicknameInputRef = useRef<TextInput>(null);
  const [addOpen, setAddOpen] = useState(false);
  const [editTarget, setEditTarget] = useState<{
    identityId: string;
    nickname: string;
    avatarId: AvatarId;
  } | null>(null);
  const [nameDraft, setNameDraft] = useState('');
  const [avatarId, setAvatarId] = useState<AvatarId>(DEFAULT_AVATAR_ID);
  const [busy, setBusy] = useState(false);

  const modalOpen = addOpen || editTarget != null;

  useEffect(() => {
    if (!modalOpen) return;
    const t = setTimeout(() => nicknameInputRef.current?.focus(), 250);
    return () => clearTimeout(t);
  }, [modalOpen, addOpen, editTarget?.identityId]);

  function closeModals() {
    setAddOpen(false);
    setEditTarget(null);
    setNameDraft('');
    setAvatarId(DEFAULT_AVATAR_ID);
  }

  async function onCreate(name = nameDraft, avatar = avatarId) {
    if (!name.trim() || busy) return;
    setBusy(true);
    try {
      const identity = await createNewIdentity(name, avatar, false, false);
      closeModals();
      Alert.alert('Account created', `Switch to “${identity.nickname}” now?`, [
        { text: 'Stay', style: 'cancel' },
        { text: 'Switch', onPress: () => {
          setBusy(true);
          void switchIdentity(identity.identityId)
            .catch((e) => Alert.alert('Switch failed', e instanceof Error ? e.message : 'Unknown error'))
            .finally(() => setBusy(false));
        } },
      ]);
    } catch (e) {
      Alert.alert('Create failed', e instanceof Error ? e.message : 'Unknown error');
    } finally {
      setBusy(false);
    }
  }

  async function onSaveEdit(name = nameDraft, avatar = avatarId) {
    if (!editTarget || !name.trim() || busy) return;
    setBusy(true);
    try {
      await renameIdentityById(editTarget.identityId, name);
      if (avatar !== editTarget.avatarId) {
        await setAvatarById(editTarget.identityId, avatar);
      }
      closeModals();
    } catch (e) {
      Alert.alert('Rename failed', e instanceof Error ? e.message : 'Unknown error');
    } finally {
      setBusy(false);
    }
  }

  return (
    <>
      {!detail && <Stack.Screen
        options={{
          title: 'Account',
          headerShown: Platform.OS !== 'android',
          headerLeft: Platform.OS === 'android' ? undefined : () => (
            <Pressable
              accessibilityRole="button"
              accessibilityLabel="Back"
              hitSlop={10}
              onPress={() => {
                if (router.canGoBack()) {
                  router.back();
                } else {
                  router.replace('/(tabs)/me');
                }
              }}
              style={({ pressed }) => [styles.backBtn, { opacity: pressed ? 0.6 : 1 }]}>
              <Text style={[styles.backBtnLabel, { color: theme.tint, fontFamily: Fonts.rounded }]}>
                ‹ Back
              </Text>
            </Pressable>
          ),
          headerRight: Platform.OS === 'android' ? undefined : () => (
            <Pressable
              accessibilityRole="button"
              accessibilityLabel="Add account"
              hitSlop={10}
              disabled={busy}
              onPress={() => {
                setEditTarget(null);
                setNameDraft('');
                setAvatarId(DEFAULT_AVATAR_ID);
                setAddOpen(true);
              }}
              style={({ pressed }) => [styles.addBtn, { opacity: pressed ? 0.6 : 1 }]}>
              <Text style={[styles.addBtnLabel, { color: theme.tint, fontFamily: Fonts.rounded }]}>
                +
              </Text>
            </Pressable>
          ),
        }}
      />}
      {Platform.OS === 'android' ? <NativeHostedPage kind="settings" title="Account" style={{ flex: 1 }} model={JSON.stringify({
        palette: theme,
        nativeIdentityDirectory: true,
        identityAccountMode: true,
        identityActionsDisabled: busy,
        activeIdentityId: activeIdentity?.identityId ?? '',
      })} onAction={({ nativeEvent }) => {
        if (nativeEvent.id === 'add') {
          if (!busy) { setEditTarget(null); setNameDraft(''); setAvatarId(DEFAULT_AVATAR_ID); setAddOpen(true); }
          return;
        }
        const separator = nativeEvent.id.indexOf(':');
        const action = nativeEvent.id.slice(0, separator); const id = nativeEvent.id.slice(separator + 1);
        const identity = nativeEvent.identityId && nativeEvent.nickname
          ? { identityId: nativeEvent.identityId, nickname: nativeEvent.nickname, avatarId: nativeEvent.avatarId ?? DEFAULT_AVATAR_ID }
          : identities.find((identity) => identity.identityId === id);
        if (!identity || busy) return;
        if (action === 'edit') {
          setAddOpen(false); setEditTarget({ identityId: id, nickname: identity.nickname, avatarId: normalizeAvatarId(identity.avatarId) }); setNameDraft(identity.nickname); setAvatarId(normalizeAvatarId(identity.avatarId));
        } else if (action === 'switch' && id !== activeIdentity?.identityId) {
          Alert.alert('Switch account', `Switch to “${identity.nickname}”?`, [
            { text: 'Cancel', style: 'cancel' },
            { text: 'Switch', onPress: () => {
              setBusy(true);
              void switchIdentity(id).catch((e) => Alert.alert('Switch failed', e instanceof Error ? e.message : 'Unknown error')).finally(() => setBusy(false));
            } },
          ]);
        } else if (action === 'delete' && id !== activeIdentity?.identityId && identities.length > 1) {
          Alert.alert('Delete account', `Delete “${identity.nickname}”? The private key will be wiped on this device.`, [
            { text: 'Cancel', style: 'cancel' }, { text: 'Delete', style: 'destructive', onPress: () => {
              setBusy(true); void deleteIdentityById(id).catch((e) => Alert.alert('Delete failed', e instanceof Error ? e.message : 'Unknown error')).finally(() => setBusy(false));
            } },
          ]);
        }
      }} /> : <ScrollView
        style={{ backgroundColor: theme.background }}
        contentInsetAdjustmentBehavior="automatic"
        contentContainerStyle={[styles.content, { paddingBottom: bottomInset }]}>
        <Text style={[styles.section, { color: theme.text }]}>On this device</Text>
        <Text style={[styles.copy, { color: theme.textSecondary }]}>
          Tap an account to switch. Edit renames locally; delete is only available for accounts that
          are not selected.
        </Text>

        {identities.map((identity) => {
          const active = identity.identityId === activeIdentity?.identityId;
          return (
            <View
              key={identity.identityId}
              style={[
                styles.card,
                {
                  backgroundColor: active ? theme.backgroundSelected : theme.backgroundElement,
                  borderColor: active ? theme.textSecondary : theme.border,
                  borderWidth: active ? 1.5 : StyleSheet.hairlineWidth,
                },
              ]}>
              <AppButton
                title="Edit"
                variant="ghost"
                style={{ minHeight: 36, paddingHorizontal: 10 }}
                disabled={busy}
                onPress={() => {
                  setAddOpen(false);
                  setEditTarget({
                    identityId: identity.identityId,
                    nickname: identity.nickname,
                    avatarId: normalizeAvatarId(identity.avatarId),
                  });
                  setNameDraft(identity.nickname);
                  setAvatarId(normalizeAvatarId(identity.avatarId));
                }}
              />
              <Pressable
                accessibilityRole="button"
                accessibilityState={{ selected: active }}
                disabled={busy || active}
                onPress={async () => {
                  setBusy(true);
                  try {
                    await switchIdentity(identity.identityId);
                  } catch (e) {
                    Alert.alert(
                      'Switch failed',
                      e instanceof Error ? e.message : 'Unknown error'
                    );
                  } finally {
                    setBusy(false);
                  }
                }}
                style={({ pressed }) => [
                  styles.cardMain,
                  { opacity: pressed && !active ? 0.85 : 1 },
                ]}>
                <View
                  style={[
                    styles.radio,
                    {
                      borderColor: active ? theme.tint : theme.border,
                      backgroundColor: 'transparent',
                    },
                  ]}>
                  {active ? (
                    <View style={[styles.radioDot, { backgroundColor: theme.tint }]} />
                  ) : null}
                </View>
                <IdentityAvatar avatarId={identity.avatarId} size={40} />
                <View style={{ flex: 1, gap: 4 }}>
                  <Text
                    style={{
                      color: theme.text,
                      fontWeight: '700',
                      fontFamily: Fonts.rounded,
                      fontSize: 16,
                    }}>
                    {identity.nickname}
                  </Text>
                  <Text style={{ color: theme.textSecondary, fontSize: 12 }} numberOfLines={1}>
                    {identity.identityId}
                  </Text>
                  {active ? (
                    <Text style={{ color: theme.textSecondary, fontSize: 12, fontWeight: '600' }}>
                      Selected
                    </Text>
                  ) : null}
                </View>
              </Pressable>
              <AppButton
                title="Delete"
                variant="danger"
                style={{ minHeight: 36, paddingHorizontal: 12 }}
                disabled={busy || active || identities.length <= 1}
                onPress={() => {
                  Alert.alert(
                    'Delete account',
                    `Delete “${identity.nickname}”? The private key will be wiped on this device.`,
                    [
                      { text: 'Cancel', style: 'cancel' },
                      {
                        text: 'Delete',
                        style: 'destructive',
                        onPress: () => {
                          void (async () => {
                            setBusy(true);
                            try {
                              await deleteIdentityById(identity.identityId);
                            } catch (e) {
                              Alert.alert(
                                'Delete failed',
                                e instanceof Error ? e.message : 'Unknown error'
                              );
                            } finally {
                              setBusy(false);
                            }
                          })();
                        },
                      },
                    ]
                  );
                }}
              />
            </View>
          );
        })}
      </ScrollView>}

      {Platform.OS === 'android' ? <NativeAccountEditor style={{ height: 1 }} model={JSON.stringify({ visible: modalOpen, key: editTarget?.identityId ?? 'add', title: editTarget ? 'Edit account' : 'Add account', nickname: nameDraft, avatar: avatarId, busy, palette: theme })} onAction={({ nativeEvent }) => {
        if (nativeEvent.action === 'cancel') { if (!busy) closeModals(); }
        else if (nativeEvent.action === 'save' && nativeEvent.nickname?.trim()) {
          const avatar = normalizeAvatarId(nativeEvent.avatar);
          if (editTarget) void onSaveEdit(nativeEvent.nickname, avatar); else void onCreate(nativeEvent.nickname, avatar);
        }
      }} /> : <Modal
        visible={modalOpen}
        transparent
        animationType="fade"
        onRequestClose={busy ? undefined : closeModals}>
        {/* UI-46: keep the whole edit card above the soft keyboard so Save stays visible. */}
        <KeyboardAvoidingView
          style={styles.modalAvoid}
          behavior={Platform.OS === 'ios' ? 'padding' : 'padding'}
          keyboardVerticalOffset={Platform.OS === 'ios' ? 0 : 24}>
          <Pressable style={styles.modalBackdrop} onPress={busy ? undefined : closeModals}>
            <MotionPressableCard
              onPress={(e) => e.stopPropagation()}
              style={[
                styles.modalCard,
                {
                  backgroundColor: theme.backgroundElement,
                  borderColor: theme.border,
                },
              ]}>
              <ScrollView
                keyboardShouldPersistTaps="handled"
                bounces={false}
                showsVerticalScrollIndicator={false}
                contentContainerStyle={styles.modalScroll}>
                <Text style={[styles.modalTitle, { color: theme.text, fontFamily: Fonts.rounded }]}>
                  {editTarget ? 'Edit account' : 'Add account'}
                </Text>
                <AvatarPicker value={avatarId} onChange={setAvatarId} />
                <TextInput
                  ref={nicknameInputRef}
                  value={nameDraft}
                  onChangeText={setNameDraft}
                  placeholder="Nickname"
                  placeholderTextColor={theme.textSecondary}
                  editable={!busy}
                  returnKeyType="done"
                  onSubmitEditing={() => void (editTarget ? onSaveEdit() : onCreate())}
                  style={[
                    styles.input,
                    {
                      color: theme.text,
                      borderColor: theme.border,
                      backgroundColor: theme.background,
                    },
                  ]}
                />
                <View style={styles.modalActions}>
                  <AppButton
                    title="Cancel"
                    variant="ghost"
                    style={{ flex: 1, minHeight: 44 }}
                    disabled={busy}
                    onPress={closeModals}
                  />
                  <AppButton
                    title={
                      busy
                        ? editTarget
                          ? 'Saving…'
                          : 'Creating…'
                        : editTarget
                          ? 'Save'
                          : 'Add'
                    }
                    style={{ flex: 1, minHeight: 44 }}
                    disabled={busy || !nameDraft.trim()}
                    onPress={() => void (editTarget ? onSaveEdit() : onCreate())}
                  />
                </View>
              </ScrollView>
            </MotionPressableCard>
          </Pressable>
        </KeyboardAvoidingView>
      </Modal>}
    </>
  );
}

const styles = StyleSheet.create({
  backBtn: {
    paddingLeft: Spacing.two,
    paddingRight: Spacing.one,
    minHeight: 36,
    justifyContent: 'center',
  },
  backBtnLabel: {
    fontSize: 17,
    fontWeight: '600',
  },
  addBtn: {
    width: 36,
    height: 36,
    alignItems: 'center',
    justifyContent: 'center',
    marginRight: Spacing.two,
  },
  addBtnLabel: {
    fontSize: 28,
    fontWeight: '500',
    lineHeight: 30,
  },
  content: {
    padding: Spacing.three,
    gap: Spacing.three,
  },
  section: {
    fontSize: 15,
    fontWeight: '700',
  },
  copy: {
    fontSize: 14,
    lineHeight: 20,
    marginTop: -Spacing.two,
  },
  card: {
    borderRadius: 16,
    padding: Spacing.two,
    gap: Spacing.two,
    flexDirection: 'row',
    alignItems: 'center',
  },
  cardMain: {
    flex: 1,
    flexDirection: 'row',
    alignItems: 'center',
    gap: Spacing.two,
    minWidth: 0,
  },
  radio: {
    width: 22,
    height: 22,
    borderRadius: 11,
    borderWidth: 2,
    alignItems: 'center',
    justifyContent: 'center',
  },
  radioDot: {
    width: 10,
    height: 10,
    borderRadius: 5,
  },
  input: {
    borderWidth: StyleSheet.hairlineWidth,
    borderRadius: 12,
    paddingHorizontal: 14,
    paddingVertical: 12,
    fontSize: 16,
    alignSelf: 'stretch',
  },
  modalAvoid: {
    flex: 1,
  },
  modalBackdrop: {
    flex: 1,
    backgroundColor: 'rgba(15, 23, 42, 0.45)',
    justifyContent: 'flex-end',
    paddingHorizontal: Spacing.four,
    paddingBottom: Spacing.four,
  },
  modalCard: {
    borderRadius: 18,
    borderWidth: StyleSheet.hairlineWidth,
    padding: Spacing.four,
    maxHeight: '88%',
  },
  modalScroll: {
    gap: Spacing.three,
  },
  modalTitle: {
    fontSize: 18,
    fontWeight: '700',
  },
  modalActions: {
    flexDirection: 'row',
    gap: Spacing.two,
  },
});
