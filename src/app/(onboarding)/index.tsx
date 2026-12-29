import { AppAlert as Alert } from '@/components/app-alert';
import {router, type Href } from 'expo-router';
import { useState } from 'react';
import {
  KeyboardAvoidingView, Platform, ScrollView, StyleSheet, Text, TextInput, View} from 'react-native';

import { AvatarPicker } from '@/components/identity-avatar';
import { AppButton } from '@/components/ui';
import { DEFAULT_AVATAR_ID, type AvatarId } from '@/constants/avatars';
import { Fonts, Spacing } from '@/constants/theme';
import { useBottomSafePadding } from '@/hooks/use-bottom-safe-padding';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';

type Mode = 'choose' | 'create' | 'import';

const DEFAULT_IMPORT_NICKNAME = 'This device';

export default function OnboardingScreen() {
  const theme = useTheme();
  const {
    activeIdentity,
    identities,
    createNewIdentity,
    switchIdentity,
    deleteIdentityById,
  } = useApp();
  const bottomInset = useBottomSafePadding(Spacing.four);
  const [mode, setMode] = useState<Mode>('choose');
  const [nickname, setNickname] = useState('');
  const [avatarId, setAvatarId] = useState<AvatarId>(DEFAULT_AVATAR_ID);
  const [importNickname, setImportNickname] = useState(DEFAULT_IMPORT_NICKNAME);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  async function onCreate() {
    setBusy(true);
    setError(null);
    try {
      await createNewIdentity(nickname, avatarId);
      router.replace('/(tabs)/chats');
    } catch (e) {
      setError(e instanceof Error ? e.message : 'Failed to create identity');
    } finally {
      setBusy(false);
    }
  }

  /**
   * Import is an alternate first-run path (not tied to Create’s nickname).
   * Handshake still needs a local identity on this phone — create one from the
   * import-only name, then open migration Scan.
   */
  async function onImportContinue() {
    setBusy(true);
    setError(null);
    try {
      if (!activeIdentity) {
        const name = importNickname.trim() || DEFAULT_IMPORT_NICKNAME;
        await createNewIdentity(name, undefined, true);
      }
      router.push('/scan?intent=migration' as Href);
    } catch (e) {
      setError(e instanceof Error ? e.message : 'Could not start import');
    } finally {
      setBusy(false);
    }
  }

  async function onSelect(identityId: string) {
    setBusy(true);
    try {
      await switchIdentity(identityId);
      router.replace('/(tabs)/chats');
    } finally {
      setBusy(false);
    }
  }

  function onDelete(identityId: string, name: string) {
    Alert.alert('Delete identity', `Delete “${name}”?`, [
      { text: 'Cancel', style: 'cancel' },
      {
        text: 'Delete',
        style: 'destructive',
        onPress: async () => {
          setBusy(true);
          try {
            await deleteIdentityById(identityId);
          } catch (e) {
            setError(e instanceof Error ? e.message : 'Delete failed');
          } finally {
            setBusy(false);
          }
        },
      },
    ]);
  }

  function goChoose() {
    setError(null);
    setMode('choose');
  }

  return (
    <KeyboardAvoidingView
      style={[styles.root, { backgroundColor: theme.background }]}
      behavior={Platform.OS === 'ios' ? 'padding' : undefined}>
      <ScrollView
        contentInsetAdjustmentBehavior="automatic"
        contentContainerStyle={[styles.content, { paddingBottom: bottomInset }]}>
        <Text style={[styles.brand, { color: theme.tint, fontFamily: Fonts.rounded }]}>
          LanLocalChat
        </Text>
        <Text style={[styles.headline, { color: theme.text, fontFamily: Fonts.rounded }]}>
          LAN chat for the same network
        </Text>
        <Text style={[styles.copy, { color: theme.textSecondary }]}>
          Choose one way to start: create a new identity on this phone, or import from another
          device on the same Wi‑Fi.
        </Text>

        {mode === 'choose' ? (
          <View style={[styles.card, { backgroundColor: theme.backgroundElement, borderColor: theme.border }]}>
            <Text style={[styles.label, { color: theme.text }]}>How do you want to start?</Text>
            <AppButton
              title="Create identity"
              onPress={() => {
                setError(null);
                setMode('create');
              }}
              disabled={busy}
            />
            <AppButton
              title="Import from device"
              variant="secondary"
              onPress={() => {
                setError(null);
                setMode('import');
              }}
              disabled={busy}
            />
          </View>
        ) : null}

        {mode === 'create' ? (
          <View style={[styles.card, { backgroundColor: theme.backgroundElement, borderColor: theme.border }]}>
            <Text style={[styles.label, { color: theme.text }]}>Create identity</Text>
            <Text style={[styles.importHint, { color: theme.textSecondary }]}>Avatar</Text>
            <AvatarPicker value={avatarId} onChange={setAvatarId} />
            <TextInput
              value={nickname}
              onChangeText={setNickname}
              placeholder="Nickname"
              placeholderTextColor={theme.textSecondary}
              style={[
                styles.input,
                {
                  color: theme.text,
                  borderColor: theme.border,
                  backgroundColor: theme.background,
                },
              ]}
            />
            <AppButton
              title={busy ? 'Working…' : 'Create & go online'}
              onPress={onCreate}
              disabled={busy}
            />
            <AppButton title="Back" variant="ghost" onPress={goChoose} disabled={busy} />
            {error ? <Text style={{ color: theme.danger }}>{error}</Text> : null}
          </View>
        ) : null}

        {mode === 'import' ? (
          <View style={[styles.card, { backgroundColor: theme.backgroundElement, borderColor: theme.border }]}>
            <Text style={[styles.label, { color: theme.text }]}>Import from another device</Text>
            <Text style={[styles.importHint, { color: theme.textSecondary }]}>
              Name the temporary identity used to secure the transfer handshake.
              After a successful takeover, the imported account becomes active and this temporary
              identity is archived.
            </Text>
            <TextInput
              value={importNickname}
              onChangeText={setImportNickname}
              placeholder={DEFAULT_IMPORT_NICKNAME}
              placeholderTextColor={theme.textSecondary}
              style={[
                styles.input,
                {
                  color: theme.text,
                  borderColor: theme.border,
                  backgroundColor: theme.background,
                },
              ]}
            />
            <AppButton
              title={busy ? 'Working…' : 'Continue to scan'}
              onPress={() => void onImportContinue()}
              disabled={busy}
            />
            <AppButton title="Back" variant="ghost" onPress={goChoose} disabled={busy} />
            {error ? <Text style={{ color: theme.danger }}>{error}</Text> : null}
          </View>
        ) : null}

        {identities.length > 0 ? (
          <View style={styles.existing}>
            <Text style={[styles.label, { color: theme.text }]}>Existing identities</Text>
            {identities.map((identity) => (
              <View key={identity.identityId} style={styles.row}>
                <View style={{ flex: 1 }}>
                  <AppButton
                    title={identity.nickname}
                    variant="secondary"
                    disabled={busy}
                    onPress={() => onSelect(identity.identityId)}
                  />
                </View>
                <AppButton
                  title="Del"
                  variant="danger"
                  disabled={busy || identities.length <= 1}
                  style={{ minHeight: 48, paddingHorizontal: 12 }}
                  onPress={() => onDelete(identity.identityId, identity.nickname)}
                />
              </View>
            ))}
          </View>
        ) : null}
      </ScrollView>
    </KeyboardAvoidingView>
  );
}

const styles = StyleSheet.create({
  root: { flex: 1 },
  content: {
    padding: Spacing.four,
    gap: Spacing.three,
    paddingTop: Spacing.six,
  },
  brand: {
    fontSize: 34,
    fontWeight: '800',
  },
  headline: {
    fontSize: 22,
    fontWeight: '700',
  },
  copy: {
    fontSize: 15,
    lineHeight: 22,
  },
  card: {
    marginTop: Spacing.three,
    borderWidth: StyleSheet.hairlineWidth,
    borderRadius: 18,
    padding: Spacing.three,
    gap: Spacing.three,
  },
  label: {
    fontSize: 15,
    fontWeight: '600',
  },
  importHint: {
    fontSize: 13,
    lineHeight: 18,
  },
  input: {
    borderWidth: StyleSheet.hairlineWidth,
    borderRadius: 12,
    paddingHorizontal: 14,
    paddingVertical: 12,
    fontSize: 16,
  },
  existing: {
    gap: Spacing.two,
    marginTop: Spacing.two,
  },
  row: {
    flexDirection: 'row',
    gap: Spacing.two,
    alignItems: 'center',
  },
});
