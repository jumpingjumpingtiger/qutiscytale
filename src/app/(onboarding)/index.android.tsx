import { AppAlert as Alert } from '@/components/app-alert';
import { router } from 'expo-router';
import { useState } from 'react';
import { NativeAccountEditor } from 'chat-thread';
import { NativeHostedPage } from '@/components/native-hosted-page';
import { SafeAreaView } from 'react-native-safe-area-context';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { DEFAULT_AVATAR_ID, normalizeAvatarId } from '@/constants/avatars';

type EditorMode = 'create' | 'import' | null;

export default function AndroidOnboardingScreen() {
  const theme = useTheme();
  const { createNewIdentity, switchIdentity, deleteIdentityById } = useApp();
  const [editor, setEditor] = useState<EditorMode>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');

  const model = JSON.stringify({
    palette: theme,
    nativeIdentityDirectory: true,
    centerContent: true,
    onboardingCards: true,
    identityActionsDisabled: busy,
    sections: [],
    hint: error,
  });

  const handleAction = ({ nativeEvent }: { nativeEvent: { id: string; identityId?: string; nickname?: string } }) => {
    const { id, identityId: nativeIdentityId, nickname: nativeNickname } = nativeEvent;
    if (id === 'create' || id === 'import') {
      setError('');
      setEditor(id);
      return;
    }
    if (id.startsWith('switch:')) {
      const identityId = nativeIdentityId ?? id.slice('switch:'.length);
      setBusy(true);
      void switchIdentity(identityId).then(() => router.replace('/(tabs)/chats'))
        .catch((cause) => setError(cause instanceof Error ? cause.message : 'Could not switch identity'))
        .finally(() => setBusy(false));
      return;
    }
    if (id.startsWith('delete:')) {
      const identityId = nativeIdentityId ?? id.slice('delete:'.length);
      const nickname = nativeNickname?.trim();
      if (!identityId || !nickname) return;
      Alert.alert('Delete identity', `Delete “${nickname}”?`, [
        { text: 'Cancel', style: 'cancel' },
        { text: 'Delete', style: 'destructive', onPress: () => {
          setBusy(true);
          void deleteIdentityById(identityId)
            .catch((cause) => setError(cause instanceof Error ? cause.message : 'Delete failed'))
            .finally(() => setBusy(false));
        } },
      ]);
    }
  };

  const handleEditorAction = ({ nativeEvent }: { nativeEvent: { action: 'save' | 'cancel'; nickname?: string; avatar?: number } }) => {
    if (nativeEvent.action === 'cancel') {
      if (!busy) setEditor(null);
      return;
    }
    const nickname = nativeEvent.nickname?.trim();
    if (!nickname || !editor || busy) return;
    const mode = editor;
    setBusy(true);
    setError('');
    const operation = mode === 'create'
      ? createNewIdentity(nickname, normalizeAvatarId(nativeEvent.avatar))
      : createNewIdentity(nickname, DEFAULT_AVATAR_ID, true);
    void operation.then(() => {
      setEditor(null);
      if (mode === 'create') router.replace('/(tabs)/chats');
      else router.push('/scan?intent=migration');
    }).catch((cause) => {
      setError(cause instanceof Error ? cause.message : mode === 'create' ? 'Failed to create identity' : 'Could not start import');
      setEditor(null);
      Alert.alert(mode === 'create' ? 'Could not create identity' : 'Could not start import', cause instanceof Error ? cause.message : 'Unknown error');
    }).finally(() => setBusy(false));
  };

  return <>
    <SafeAreaView style={{ flex: 1 }} edges={['top', 'bottom']}>
      <NativeHostedPage kind="onboarding" style={{ flex: 1 }} model={model} onAction={handleAction} />
    </SafeAreaView>
    <NativeAccountEditor
      style={{ height: 1 }}
      model={JSON.stringify({
        palette: theme,
        visible: editor !== null,
        key: `onboarding:${editor ?? 'closed'}`,
        title: editor === 'import' ? 'Temporary transfer identity' : 'Create identity',
        nickname: editor === 'import' ? 'This device' : '',
        avatar: DEFAULT_AVATAR_ID,
        avatarOnly: false,
        busy,
      })}
      onAction={handleEditorAction}
    />
  </>;
}
