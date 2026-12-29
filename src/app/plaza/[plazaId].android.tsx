import { AppAlert as Alert } from '@/components/app-alert';
import { router, Stack, useLocalSearchParams } from 'expo-router';
import { useCallback, useRef, useState } from 'react';
import { Share, ToastAndroid } from 'react-native';
import * as Clipboard from 'expo-clipboard';
import * as FileSystem from 'expo-file-system/legacy';
import { type NativePlazaPageHandle } from 'chat-thread';
import { NativeHostedPage } from '@/components/native-hosted-page';
import { NativeDetailHost, useNativeDetail } from '@/components/native-detail';
import { PlazaInfoContent } from '@/app/plaza-info.android';
import { ShareTargetsContent } from '@/app/share-targets.android';
import { useTheme } from '@/hooks/use-theme';
import { usePlazas } from '@/providers/plaza-provider';
import { useApp } from '@/providers/app-provider';
import { pickChatAttachmentAssetsNative, type PickedChatDocument } from '@/services/chat-files';
import { openLocalFile, shareLocalFile } from '@/services/chat-media-actions';
import { stageProfileForwardBatch, type ProfileForwardAsset } from '@/services/profile-forward-batch';
import type { PlazaQuote } from '@/services/plaza-protocol';

type FeedAction = {
  originX?: number; originY?: number; originWidth?: number;
  source: string; action: string; pickerAction?: string; id?: string; target?: string; text?: string; uri?: string;
  nickname?: string; fileName?: string; fileMime?: string; fileSize?: number; fileWidth?: number; fileHeight?: number;
  activitySnapshot?: string; message?: string; name?: string;
  assets?: PickedChatDocument[];
};

export default function PlazaThreadAndroidRoute() {
  const { plazaId = '' } = useLocalSearchParams<{ plazaId: string }>();
  const close = useCallback(() => {
    router.back();
  }, []);
  return (
    <>
      <Stack.Screen options={{ headerShown: false }} />
      <PlazaThreadAndroidContent key={plazaId} plazaId={plazaId} onClose={close} />
    </>
  );
}

export function PlazaThreadAndroidContent({ plazaId, onClose, initialTargetId }: {
  plazaId: string; onClose(): void; initialTargetId?: string;
}) {
  const nativeDetail = useNativeDetail();
  const { send } = usePlazas();
  const { activeIdentity, refreshBadges } = useApp();
  const theme = useTheme();
  const nativePage = useRef<NativePlazaPageHandle>(null);
  const [detail, setDetail] = useState<{ kind: 'search' | 'info'; name?: string; origin?: { x: number; y: number; width: number } } | null>(null);
  const [forward, setForward] = useState<{ title: string; content?: string; attachmentBatch?: string } | null>(null);
  const sending = useRef(false);
  const [quote, setQuote] = useState<PlazaQuote>();
  const [detailQuote, setDetailQuote] = useState<PlazaQuote>();
  const [attachments, setAttachments] = useState<PickedChatDocument[]>([]);
  const draftState = useRef({
    current: [] as PickedChatDocument[],
    feed: [] as PickedChatDocument[],
    posts: new Map<string, PickedChatDocument[]>(),
    postId: '',
  });
  draftState.current.current = attachments;
  const [clearDraftToken, setClearDraftToken] = useState(0);
  const [busy, setBusy] = useState(false);
  const [targetNotice, setTargetNotice] = useState('');
  const { targetId: routeTargetId } = useLocalSearchParams<{ targetId?: string }>();
  const [localTargetId, setLocalTargetId] = useState<string>();
  const pendingTarget = useRef<string | undefined>(undefined);
  const targetId = localTargetId ?? initialTargetId ?? routeTargetId;

  const sendAttachments = useCallback(async (text: string) => {
    if (sending.current || !attachments.length) return;
    sending.current = true;
    setBusy(true);
    let sent = 0;
    try {
      for (const asset of attachments) {
        await send(plazaId, sent === 0 ? text : '', quote ?? detailQuote, {
          ...asset,
          mimeType: asset.mimeType ?? undefined,
          width: asset.width ?? undefined,
          height: asset.height ?? undefined,
        });
        sent++;
      }
      setQuote(undefined);
      setClearDraftToken(value => value + 1);
    } catch (cause) {
      Alert.alert('Attachment failed', cause instanceof Error ? cause.message : String(cause));
    } finally {
      setAttachments(current => current.slice(sent));
      if (sent > 0 && sent < attachments.length) { setQuote(undefined); setClearDraftToken(value => value + 1); }
      if (sent > 0) nativePage.current?.scrollToOffset({ offset: 0, animated: true });
      sending.current = false;
      setBusy(false);
    }
  }, [attachments, plazaId, quote, detailQuote, send]);

  const openAttachment = useCallback((source: unknown) => {
    if (source !== 'gallery' && source !== 'video_gallery' && source !== 'camera' && source !== 'file') return;
    void pickChatAttachmentAssetsNative(source).then(assets => {
      if (assets) setAttachments(assets);
    }).catch(cause => Alert.alert('Attachment failed', String(cause)));
  }, []);

  const openForward = useCallback((asset: ProfileForwardAsset) => {
    const token = stageProfileForwardBatch([asset]);
    setForward({ attachmentBatch: token, title: `Forward ${asset.name}` });
  }, []);

  const handleFeedAction = useCallback(({ nativeEvent }: { nativeEvent: FeedAction }) => {
    const { source, action, id = '', target, text = '', uri, nickname = '', fileName, fileMime, fileSize, fileWidth, fileHeight } = nativeEvent;
    if (source === 'toolbar') {
      if (action === 'back') { if (nativeDetail) nativeDetail.close(); else onClose(); }
      else if (action === 'search') setDetail({ kind: 'search' });
      else if (action === 'info') setDetail({ kind: 'info', name: nativeEvent.name,
        origin: nativeEvent.originWidth ? { x: nativeEvent.originX ?? 0, y: nativeEvent.originY ?? 0, width: nativeEvent.originWidth } : undefined });
      return;
    }
    if (source === 'composer') {
      if (action === 'clear-reply') setQuote(undefined);
      else if (action === 'attach') openAttachment(nativeEvent.pickerAction);
      else if (action === 'attach-assets') setAttachments(nativeEvent.assets ?? []);
      else if (action === 'clear-attachments') setAttachments([]);
      else if (action === 'send-attachments') void sendAttachments(text);
      else if (action === 'native-send-started') { setBusy(true); }
      else if (action === 'native-send-committed') { setBusy(false); setQuote(undefined); nativePage.current?.scrollToOffset({ offset: 0, animated: true }); }
      else if (action === 'native-send-failed') { setBusy(false); Alert.alert('Post failed', nativeEvent.message ?? 'Unknown error'); }
      return;
    }
    if (source !== 'feed') return;
    if (action === 'detail-open') {
      const drafts = draftState.current;
      if (drafts.postId) drafts.posts.set(drafts.postId, drafts.current);
      else drafts.feed = drafts.current;
      drafts.postId = id;
      setAttachments(drafts.posts.get(id) ?? []);
      drafts.posts.delete(id);
      setQuote(undefined);
      setDetailQuote({ messageId: id, nickname, preview: text.slice(0, 240) || fileName || 'Attachment' });
      return;
    }
    if (action === 'detail-closed') {
      const drafts = draftState.current;
      if (drafts.postId) drafts.posts.set(drafts.postId, drafts.current);
      drafts.postId = id;
      setAttachments(id ? drafts.posts.get(id) ?? [] : drafts.feed);
      if (id) drafts.posts.delete(id);
      setQuote(undefined);
      setDetailQuote(id ? { messageId: id, nickname, preview: text.slice(0, 240) || 'Attachment' } : undefined);
      return;
    }
    if (action === 'native-like-failed') { Alert.alert('Reaction failed', nativeEvent.message ?? 'Unknown error'); return; }
    if (action === 'target-missing') { setTargetNotice('The original message is not stored on this phone. Public plazas do not download missing history.'); return; }
    if (action === 'read-committed') { void refreshBadges(nativeEvent.activitySnapshot).catch(() => undefined); return; }
    const file = fileName ? { name: fileName, mime: fileMime ?? 'application/octet-stream', size: fileSize ?? 0, width: fileWidth, height: fileHeight } : undefined;
    const run = async () => {
      if (action === 'reply') setQuote({ messageId: id, nickname, preview: (text || file?.name || '').slice(0, 240) });
      else if (action === 'target' && target) setLocalTargetId(target);
      else if (action === 'file') { if (file && uri) await openLocalFile(uri, file.name); else Alert.alert('Attachment unavailable', 'This attachment is not stored on this device.'); }
      else if (action === 'copy') {
        if (file?.mime.startsWith('image/') && uri) {
          if (file.size > 25 * 1024 * 1024) { Alert.alert('Image is too large to copy', 'Use Share or Forward for this image.'); return; }
          const data = await FileSystem.readAsStringAsync(uri, { encoding: FileSystem.EncodingType.Base64 });
          await Clipboard.setImageAsync(data);
        } else await Clipboard.setStringAsync(text || file?.name || '');
        ToastAndroid.show('Copied', ToastAndroid.SHORT);
      } else if (action === 'forward') {
        if (file && uri) openForward({ uri, name: file.name, mime: file.mime, size: file.size, width: file.width, height: file.height });
        else if (file) Alert.alert('Attachment unavailable', 'This attachment is not stored on this device, so it cannot be forwarded.');
        else if (text) setForward({ content: text, title: 'Forward post' });
        else Alert.alert('Nothing to forward', 'This post has no text or available attachment.');
      } else if (action === 'share') {
        if (file && uri) await shareLocalFile(uri, file.name);
        else await Share.share({ message: text });
      }
    };
    void run().catch((cause) => Alert.alert('Post action failed', String(cause)));
  }, [nativeDetail, onClose, openAttachment, openForward, refreshBadges, sendAttachments]);

  return (
    <>
    <NativeHostedPage
      kind="plaza"
      ref={nativePage}
      style={{ flex: 1 }}
      model={JSON.stringify({
        ownerId: activeIdentity?.identityId ?? '',
        plazaId,
        palette: theme,
        title: 'Public plaza',
        fallbackName: 'Public plaza',
        avatar: 'Public plaza',
        targetNotice,
        feed: {
          palette: theme,
          targetId: targetId ?? '',
          empty: 'No posts received yet. New posts appear here when they arrive over UDP.',
        },
        composer: {
          palette: theme,
          busy,
          hasAttachments: attachments.length > 0,
          attachmentLabel: attachments.length > 1 ? `${attachments[0]?.name ?? 'Attachment'} +${attachments.length - 1}` : attachments[0]?.name ?? '',
          clearDraftToken,
          reply: quote ? { messageId: quote.messageId, nickname: quote.nickname, preview: quote.preview || 'Attachment' } : null,
        },
      })}
      onAction={handleFeedAction}
    />
    {detail && <NativeDetailHost binding={{
      close: () => {
        if (pendingTarget.current) {
          setLocalTargetId(pendingTarget.current);
          pendingTarget.current = undefined;
        }
        setDetail(null);
      },
      handoff: (to) => {
        setDetail(null);
        if (typeof to === 'function') to();
        else if (!(typeof to === 'object' && to.pathname === '/plaza/[plazaId]')) router.push(to);
      },
      open: () => undefined,
      migrationScan: false,
    }}>
      {detail.kind === 'info' ? <HostedPlazaInfo plazaId={plazaId} name={detail.name} origin={detail.origin}
        onPlazaResult={(id) => { pendingTarget.current = id; }} /> :
        <HostedPlazaSearch model={JSON.stringify({
          palette: theme, ownerId: activeIdentity?.identityId ?? '', plazaId,
          rows: [], error: '', loading: false, hasMore: false,
          empty: 'Search messages received on this phone.',
        })} onAction={({ nativeEvent }) => {
          if (typeof nativeEvent.id === 'string') {
            pendingTarget.current = nativeEvent.id;
          }
        }} />}
    </NativeDetailHost>}
    {forward && <NativeDetailHost binding={{
      close: () => setForward(null),
      handoff: (to) => { setForward(null); if (typeof to === 'function') to(); else router.push(to); },
      open: () => undefined,
      migrationScan: false,
    }}>
      <ShareTargetsContent params={forward} />
    </NativeDetailHost>}
    </>
  );
}

function HostedPlazaInfo({ plazaId, name, origin, onPlazaResult }: {
  plazaId: string; name?: string; origin?: { x: number; y: number; width: number }; onPlazaResult(id: string): void;
}) {
  const detail = useNativeDetail();
  return <PlazaInfoContent params={{ plazaId, name, origin }} onOpenThread={() => detail?.close()} onPlazaResult={(id) => {
    onPlazaResult(id);
    detail?.close();
  }} />;
}

function HostedPlazaSearch(props: { model: string; onAction(event: { nativeEvent: any }): void }) {
  const detail = useNativeDetail();
  return <NativeHostedPage kind="plaza-search" model={props.model} onAction={(event) => {
    props.onAction(event);
    detail?.close();
  }} />;
}
