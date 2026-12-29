import { router, useLocalSearchParams } from 'expo-router';
import { NativeDetailHost, useNativeDetail } from '@/components/native-detail';
import { ShareTargetsContent } from '@/app/share-targets.android';
import { useState } from 'react';
import { Text } from 'react-native';
import { AppAlert as Alert } from '@/components/app-alert';
import { NativeHostedPage } from '@/components/native-hosted-page';
import { ProfileSearchSheet } from '@/components/profile-search-sheet';
import { ProfileShareSheet } from '@/components/profile-share-sheet';
import { useTheme } from '@/hooks/use-theme';
import { useProfileSheet } from '@/hooks/use-profile-sheet';
import { useApp } from '@/providers/app-provider';
import { formatPlazaName } from '@/utils/plaza-name';
import { encodeSystemPayload, SYS } from '@/services/system-protocol';
import { openLocalFile, shareLocalFile } from '@/services/chat-media-actions';
import { stageProfileForwardBatch } from '@/services/profile-forward-batch';

export default function PlazaInfoAndroidScreen() {
  const params = useLocalSearchParams<{ plazaId?: string; name?: string; source?: string }>();
  return <PlazaInfoContent params={params} />;
}

export function PlazaInfoContent({ params, onOpenThread, onPlazaResult }: {
  params: { plazaId?: string; name?: string; source?: string; origin?: { x: number; y: number; width: number } }; onOpenThread?: () => void;
  onPlazaResult?: (messageId: string) => void;
}) {
  const detail = useNativeDetail();
  const plazaId = typeof params.plazaId === 'string' ? params.plazaId : '';
  const { activeIdentity, refreshBadges } = useApp();
  const theme = useTheme();
  const { shareVisible, searchVisible, openShare, openSearch, close } = useProfileSheet();
  const [shareContent, setShareContent] = useState('');
  const [forwardBatch, setForwardBatch] = useState<string | null>(null);
  const [name, setName] = useState(params.name ?? '');
  if (!/^[a-f0-9]{32}$/i.test(plazaId)) return <Text>Invalid plaza invitation.</Text>;
  const displayName = formatPlazaName(name);
  return <>
    <NativeHostedPage kind="plaza-info" style={{ flex: 1 }}
      model={JSON.stringify({ palette: theme, origin: params.origin, id: plazaId, ownerId: activeIdentity?.identityId ?? '',
        name: formatPlazaName(params.name ?? ''), rawName: params.name ?? '',
        discovery: params.source === 'discover', hasIdentity: !!activeIdentity })}
      onState={({ nativeEvent }) => { if (nativeEvent.name) setName(nativeEvent.name); }}
      onAction={({ nativeEvent }) => {
        if (nativeEvent.action === 'message') {
          if (onOpenThread) onOpenThread();
          else if (detail) detail.handoff({ pathname: '/plaza/[plazaId]', params: { plazaId } });
          else router.push({ pathname: '/plaza/[plazaId]', params: { plazaId } });
        }
        else if (nativeEvent.action === 'leave-complete') {
          if (detail) detail.close();
          else router.replace('/(tabs)/groups');
        }
        else if (nativeEvent.action === 'history-cleared') void refreshBadges(nativeEvent.activitySnapshot).catch(() => undefined);
        else if (nativeEvent.action === 'search') openSearch();
        else if (nativeEvent.action === 'share') {
          setShareContent(encodeSystemPayload(SYS.profileShareLink, { kind: 'plaza', plazaId, name }));
          openShare();
        }
      }}
      onAttachment={({ nativeEvent }) => {
        const action = nativeEvent.action;
        const rows = action === 'forward' ? nativeEvent.items ?? [] : [nativeEvent];
        if (action === 'unavailable') { Alert.alert('File unavailable', 'This attachment is not stored on this device yet.'); return; }
        if (action === 'forward' || action === 'forward-one') {
          const assets = rows.filter((row: { uri?: string }) => row.uri).map((row: { uri: string; name: string; mime: string; size?: number; width?: number; height?: number }) => ({
            uri: row.uri, name: row.name, mime: row.mime, size: row.size, width: row.width, height: row.height,
          }));
          if (assets.length) setForwardBatch(stageProfileForwardBatch(assets));
        } else if (nativeEvent.uri && (action === 'open' || action === 'share')) {
          const operation = action === 'open' ? openLocalFile : shareLocalFile;
          void operation(nativeEvent.uri, nativeEvent.name || 'Attachment').catch((error) => Alert.alert('File action failed', String(error)));
        }
      }}
    />
    <ProfileShareSheet visible={shareVisible} title={displayName} content={shareContent} onClose={close} />
    <ProfileSearchSheet visible={searchVisible} scope="plaza" targetId={plazaId} title={displayName} onClose={close} onPlazaResult={onPlazaResult} />
    {forwardBatch && <NativeDetailHost binding={{
      close: () => setForwardBatch(null),
      handoff: (to) => { setForwardBatch(null); if (typeof to === 'function') to(); else router.push(to); },
      open: () => undefined, migrationScan: false,
    }}>
      <ShareTargetsContent params={{ attachmentBatch: forwardBatch, title: 'Forward attachments' }} />
    </NativeDetailHost>}
  </>;
}
