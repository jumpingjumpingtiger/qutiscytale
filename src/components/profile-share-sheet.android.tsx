import { AppAlert as Alert } from '@/components/app-alert';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { NativeProfileSheet } from 'chat-thread';

export function ProfileShareSheet({ visible, title, content, onClose }: {
  visible: boolean;
  title: string;
  content: string;
  onClose: () => void;
}) {
  const theme = useTheme();
  const { activeIdentity, instance, refresh } = useApp();

  return <NativeProfileSheet
    style={{ width: 0, height: 0 }}
    model={JSON.stringify({
      visible,
      scope: `${activeIdentity?.identityId ?? ''}:${content}`,
      title: `Share · ${title}`,
      palette: theme,
      ownerId: activeIdentity?.identityId ?? '',
      nativeRecipients: true,
      nativeTextSend: true,
      content,
      enabled: !!activeIdentity && !!instance && !!content,
    })}
    onAction={({ nativeEvent }) => {
      if (nativeEvent.action === 'close') {
        onClose();
        return;
      }
      if (nativeEvent.action !== 'sent') return;
      const recipientTitle = nativeEvent.title || 'the selected recipient';
      void refresh().then(() => {
        Alert.alert('Shared', `Sent “${title}” to ${recipientTitle}.`);
        onClose();
      }).catch((error) => Alert.alert('Could not refresh chats', error instanceof Error ? error.message : String(error)));
    }}
  />;
}
