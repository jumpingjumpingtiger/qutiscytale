import { AppAlert as Alert } from '@/components/app-alert';
import { router, useLocalSearchParams } from 'expo-router';
import { useNativeDetail } from '@/components/native-detail';
import { useEffect, useState } from 'react';
import { NativeHostedPage } from '@/components/native-hosted-page';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { clearProfileForwardBatch, getProfileForwardBatch, type ProfileForwardAsset } from '@/services/profile-forward-batch';

export default function ShareTargetsAndroidScreen() {
  const params = useLocalSearchParams<{ content?: string; title?: string; attachmentBatch?: string }>();
  return <ShareTargetsContent params={params} />;
}

export function ShareTargetsContent({ params }: { params: { content?: string; title?: string; attachmentBatch?: string } }) {
  const theme = useTheme();
  const detail = useNativeDetail();
  const close = () => { if (detail) detail.close(); else router.back(); };
  const content = typeof params.content === 'string' ? params.content : '';
  const attachmentBatch = typeof params.attachmentBatch === 'string' ? params.attachmentBatch : '';
  const shareTitle = typeof params.title === 'string' ? params.title : 'Shared item';
  const { activeIdentity, instance, refresh } = useApp();
  const [forwardAssets] = useState<ProfileForwardAsset[]>(() =>
    attachmentBatch ? getProfileForwardBatch(attachmentBatch) ?? [] : []
  );

  useEffect(() => () => { if (attachmentBatch) clearProfileForwardBatch(attachmentBatch); }, [attachmentBatch]);

  return (
    <>
        <NativeHostedPage kind="share"
        style={{ width: 0, height: 0 }}
        model={JSON.stringify({
          visible: true,
          fullScreen: true,
          tabs: false,
          scope: `${activeIdentity?.identityId ?? ''}:${attachmentBatch}:${content}`,
          ownerId: activeIdentity?.identityId ?? '',
          nativeRecipients: true,
          title: shareTitle,
          content,
          nativeTextSend: !forwardAssets.length && !!content,
          nativeAttachmentSend: forwardAssets.length > 0,
          attachments: forwardAssets.map((asset) => ({ uri: asset.uri, name: asset.name, mime: asset.mime, size: asset.size, width: asset.width, height: asset.height })),
          palette: theme,
          enabled: !!activeIdentity && !!instance && (!!content || !!forwardAssets.length),
        })}
        onAction={({ nativeEvent }) => {
          if (nativeEvent.action === 'close') { close(); return; }
          if (nativeEvent.action !== 'sent' && nativeEvent.action !== 'queued') return;
          if (nativeEvent.action === 'sent') {
            close();
            void refresh().catch(error => Alert.alert('Could not refresh chats', String(error)));
            return;
          }
          const recipientTitle = nativeEvent.title || 'the selected recipient';
          void refresh().then(() => {
            const count = typeof nativeEvent.count === 'number' ? nativeEvent.count : forwardAssets.length;
            Alert.alert('Forwarding', `${count} ${count === 1 ? 'file' : 'files'} queued for ${recipientTitle}. The transfer continues in the background.`);
            close();
          }).catch((error) => Alert.alert('Could not refresh chats', error instanceof Error ? error.message : String(error)));
        }}
      />
    </>
  );
}
