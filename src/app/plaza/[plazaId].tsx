import { AppAlert as Alert } from '@/components/app-alert';
import {router, Stack, useFocusEffect, useLocalSearchParams } from 'expo-router';
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { BackHandler, FlatList, Platform, Pressable, Share, Text, View, type NativeScrollEvent, type NativeSyntheticEvent} from 'react-native';
import * as Clipboard from 'expo-clipboard';
import * as FileSystem from 'expo-file-system/legacy';
import { useSafeAreaInsets } from 'react-native-safe-area-context';
import { useSQLiteContext } from 'expo-sqlite';
import { ChatComposerBar } from '@/components/chat-thread';
import { ChatShellHeaderBar, HeaderMenuButton } from '@/components/chat-thread/chat-shell-header';
import { ChatImageViewer, type ChatImageOrigin } from '@/components/chat-image-viewer';
import { GroupNameAvatar } from '@/components/group-name-avatar';
import { PlazaPostCard } from '@/components/plaza-post-card';
import { useTheme } from '@/hooks/use-theme';
import { usePlazas } from '@/providers/plaza-provider';
import { useApp } from '@/providers/app-provider';
import { useApp as usePlazaOwner } from '@/providers/app-provider';
import { plazaRepo, type PlazaMessage } from '@/services/plazas';
import type { PlazaQuote } from '@/services/plaza-protocol';
import { pickChatDocumentAsset, pickChatMediaAssets, takeChatPhotoAsset, type PickedChatDocument } from '@/services/chat-files';
import { openLocalFile, shareLocalFile } from '@/services/chat-media-actions';
import { stageProfileForwardBatch, type ProfileForwardAsset } from '@/services/profile-forward-batch';
import { warmPlazaMessages } from '@/services/plaza-media';
import type { ChatReplyRef } from '@/types/models';
import { formatPlazaName } from '@/utils/plaza-name';
import { NativePlazaPage, type NativePlazaPageHandle, ChatTransitionHost, type ChatTransitionHostMode } from 'chat-thread';
import { useAvatarOrigin } from '@/hooks/use-avatar-origin';
import { openPlazaInfo } from '@/utils/profile-transition';

type FeedPost = { post: PlazaMessage; replies: PlazaMessage[] };

function messageQuote(message: PlazaMessage): PlazaQuote {
  const packet = message.packet;
  const preview = packet.type === 'message' ? packet.text || packet.file?.name || '' : '';
  return { messageId: packet.messageId, nickname: packet.nickname, preview: preview.slice(0, 240) };
}

function rootMessageId(message: PlazaMessage, byId: Map<string, PlazaMessage>): string | null {
  let current = message;
  const seen = new Set<string>([current.packet.messageId]);
  while (current.packet.type === 'message' && current.packet.quote) {
    const parentId = current.packet.quote.messageId;
    if (seen.has(parentId)) return null;
    seen.add(parentId);
    const parent = byId.get(parentId);
    if (!parent) return current.packet.messageId;
    current = parent;
  }
  return current.packet.messageId;
}

export default function PlazaThreadRoute() {
  const { plazaId } = useLocalSearchParams<{ plazaId: string }>();
  const [mode, setMode] = useState<ChatTransitionHostMode>(Platform.OS === 'android' ? 'prepared' : 'open');
  const closing = useRef(false);

  const close = useCallback(() => {
    if (closing.current) return;
    closing.current = true;
    if (Platform.OS === 'android' && mode !== 'hidden') setMode('closing');
    else router.back();
  }, [mode]);

  useEffect(() => {
    if (Platform.OS !== 'android') return;
    const subscription = BackHandler.addEventListener('hardwareBackPress', () => {
      close();
      return true;
    });
    return () => subscription.remove();
  }, [close]);

  if (Platform.OS !== 'android') return <PlazaThreadContent />;

  return (
    <View style={{ flex: 1, backgroundColor: 'transparent' }}>
      <ChatTransitionHost
        mode={mode}
        onCloseRequested={close}
        onTransitionEnd={(event) => {
          if (event.nativeEvent.closing) router.back();
          else setMode('open');
        }}>
        <PlazaThreadContent key={plazaId} onHostClose={close} onHostReady={() => setMode((current) => current === 'prepared' ? 'opening' : current)} />
      </ChatTransitionHost>
    </View>
  );
}

function PlazaThreadContent({ onHostClose, onHostReady }: { onHostClose?: () => void; onHostReady?: () => void } = {}) {
  const { plazaId, targetId } = useLocalSearchParams<{ plazaId: string; targetId?: string }>();
  const { plazas, messages, likes, historyVersions, online, error, send, like, reading, loadRoom } = usePlazas();
  const { refreshBadges } = useApp();
  const cachedMessages = messages[plazaId];
  const historyCached = Object.prototype.hasOwnProperty.call(messages, plazaId);
  const plaza = plazas.find((p) => p.plazaId === plazaId);
  const plazaDisplayName = formatPlazaName(plaza?.name ?? 'Public plaza');
  const plazaAvatarContent = useCallback((size: number) => <GroupNameAvatar name={plazaDisplayName} size={size} />, [plazaDisplayName]);
  const { ref: plazaAvatarRef, press: pressPlazaAvatar } = useAvatarOrigin(
    undefined,
    (origin) => openPlazaInfo(plazaId, plazaDisplayName, origin),
    plazaAvatarContent
  );
  const db = useSQLiteContext();
  const theme = useTheme();
  const insets = useSafeAreaInsets();
  const list = useRef<FlatList<FeedPost>>(null);
  const nativeList = useRef<NativePlazaPageHandle>(null);
  const [nativeFeedReady, setNativeFeedReady] = useState(false);
  const scrollOffset = useRef(0);
  const knownIds = useRef(new Set<string>());
  const didSeedKnownIds = useRef(false);
  const loadingOlder = useRef(false);
  const hasMoreOlder = useRef(true);
  const targetScrollDone = useRef(false);
  const [initialRows, setInitialRows] = useState<{ version: number; rows: PlazaMessage[] }>(() => ({ version: historyVersions[plazaId] ?? 0, rows: Platform.OS === 'android' ? [] : cachedMessages ?? [] }));
  const [initialLoaded, setInitialLoaded] = useState(Platform.OS === 'android' || historyCached);
  const [older, setOlder] = useState<{ version: number; rows: PlazaMessage[] }>({ version: historyVersions[plazaId] ?? 0, rows: [] });
  const [linkedRows, setLinkedRows] = useState<{ version: number; rows: PlazaMessage[] }>({ version: historyVersions[plazaId] ?? 0, rows: [] });
  const [targetRows, setTargetRows] = useState<{ version: number; rows: PlazaMessage[] } | null>(null);
  const [targetReady, setTargetReady] = useState(Platform.OS === 'android' || !targetId);
  const [targetNotice, setTargetNotice] = useState('');
  const [expandedReplies, setExpandedReplies] = useState<Record<string, boolean>>({});
  const [threadReplies, setThreadReplies] = useState<Record<string, PlazaMessage[]>>({});
  const [quote, setQuote] = useState<PlazaQuote | undefined>();
  const [busy, setBusy] = useState(false);
  const sending = useRef(false);
  const [newPostCount, setNewPostCount] = useState(0);
  const [composerValue, setComposerValue] = useState('');
  const composerDraft = useRef('');
  const [composerCommand, setComposerCommand] = useState('{"sequence":0}');
  const composerCommandSequence = useRef(0);
  const [imageViewer, setImageViewer] = useState<{ uri: string; name: string; origin: ChatImageOrigin } | null>(null);
  const pendingImageForward = useRef<ProfileForwardAsset | null>(null);
  const { activeIdentity } = usePlazaOwner();
  const historyVersion = historyVersions[plazaId] ?? 0;

  // Match ChatTransitionHost's chat route: begin motion only after the feed's
  // initial data is ready, so Plaza does not animate while replacing a blank
  // list with the hydrated feed.
  useEffect(() => {
    if (initialLoaded && targetReady && (Platform.OS !== 'android' || nativeFeedReady)) onHostReady?.();
  }, [initialLoaded, nativeFeedReady, onHostReady, targetReady]);

  useFocusEffect(useCallback(() => { reading(plazaId); return () => reading(null); }, [plazaId, reading]));

  useEffect(() => {
    let disposed = false;
    targetScrollDone.current = false;
    didSeedKnownIds.current = false;
    knownIds.current.clear();
    hasMoreOlder.current = true;
    setOlder({ version: historyVersion, rows: [] });
    setLinkedRows({ version: historyVersion, rows: [] });
    setThreadReplies({});
    setExpandedReplies({});
    setNewPostCount(0);
    // Android's NativePlazaFeedView reads its first-page snapshot directly
    // from the native SQLite owner. Do not hydrate the same tail through the
    // RN provider as well; the native ready event is the route's paint gate.
    if (Platform.OS === 'android') {
      setInitialRows({ version: historyVersion, rows: [] });
      setInitialLoaded(true);
      return () => { disposed = true; };
    }
    // When PlazaProvider already hydrated this room, use that in-memory tail
    // for first paint and skip a redundant SQLite round trip on navigation.
    if (historyCached) {
      const rows = cachedMessages ?? [];
      hasMoreOlder.current = rows.length === 60;
      setInitialRows({ version: historyVersion, rows });
      setInitialLoaded(true);
      void warmPlazaMessages(rows).catch(() => undefined);
      return () => { disposed = true; };
    }
    setInitialLoaded(false);
    // Do not make the first feed paint wait for attachment hydration or image
    // warming. Those are visual enhancements; the persisted post rows are the
    // source of truth and should appear immediately.
    if (!activeIdentity?.identityId || !plazaId) return () => { disposed = true; };
    void loadRoom(plazaId).then((snapshot) => {
      if (disposed) return;
      const rows = snapshot?.messages ?? [];
      hasMoreOlder.current = rows.length === 60;
      setInitialRows({ version: historyVersion, rows });
      setInitialLoaded(true);
      void warmPlazaMessages(rows).catch(() => undefined);
    }).catch((e) => {
      if (!disposed) { setInitialRows({ version: historyVersion, rows: [] }); setInitialLoaded(true); Alert.alert('Could not load plaza posts', String(e)); }
    });
    return () => { disposed = true; };
  }, [activeIdentity?.identityId, cachedMessages, db, historyCached, historyVersion, loadRoom, plazaId]);

  useEffect(() => {
    let disposed = false;
    targetScrollDone.current = false;
    setTargetNotice('');
    if (!targetId) setTargetRows(null);
    if (!targetId || !activeIdentity) { setTargetReady(true); return; }
    // Android's native feed loads a bounded window around the target ID and
    // performs the scroll itself. Avoid a second RN/SQLite history query.
    if (Platform.OS === 'android') { setTargetRows(null); setTargetReady(true); return; }
    setTargetReady(false);
    void plazaRepo.around(db, activeIdentity.identityId, plazaId, targetId).then(async (rows) => {
      if (!rows) {
        if (!disposed) {
          setTargetRows(null); setTargetReady(true);
          setTargetNotice('The original message is not stored on this phone. Public plazas do not download missing history.');
        }
        return;
      }
      await warmPlazaMessages(rows);
      if (!disposed) { setTargetRows({ version: historyVersion, rows }); setTargetReady(true); setTargetNotice(''); }
    }).catch(() => { if (!disposed) { setTargetReady(true); setTargetNotice('Could not locate the original post.'); } });
    return () => { disposed = true; };
  }, [activeIdentity, db, historyVersion, plazaId, targetId]);

  const allRows = useMemo(() => {
    if (Platform.OS === 'android') return [];
    const merged = new Map<string, PlazaMessage>();
    const candidates = [
      ...(initialRows.version === historyVersion ? initialRows.rows : []),
      ...(older.version === historyVersion ? older.rows : []),
      ...(linkedRows.version === historyVersion ? linkedRows.rows : []),
      ...(targetRows?.version === historyVersion ? targetRows.rows : []),
      ...(messages[plazaId] ?? []),
    ];
    for (const message of candidates) merged.set(message.packet.messageId, message);
    return [...merged.values()].sort((a, b) => a.receivedAt - b.receivedAt || a.packet.messageId.localeCompare(b.packet.messageId));
  }, [historyVersion, initialRows, linkedRows, messages, older, plazaId, targetRows]);

  // Pull in locally stored parents when a recent reply points outside the current page.
  useEffect(() => {
    if (Platform.OS === 'android' || !activeIdentity || !allRows.length) return;
    const present = new Set(allRows.map((row) => row.packet.messageId));
    const parentIds = allRows.flatMap((row) => row.packet.type === 'message' && row.packet.quote && !present.has(row.packet.quote.messageId) ? [row.packet.quote.messageId] : []);
    if (!parentIds.length) return;
    let disposed = false;
    void plazaRepo.byIds(db, activeIdentity.identityId, plazaId, parentIds).then(async (rows) => {
      await warmPlazaMessages(rows);
      if (!disposed && rows.length) setLinkedRows((previous) => ({ version: historyVersion, rows: [...(previous.version === historyVersion ? previous.rows : []), ...rows] }));
    }).catch(() => undefined);
    return () => { disposed = true; };
  }, [activeIdentity, allRows, db, historyVersion, plazaId]);

  const posts = useMemo<FeedPost[]>(() => {
    const byId = new Map(allRows.map((row) => [row.packet.messageId, row]));
    const grouped = new Map<string, PlazaMessage[]>();
    const orphans: PlazaMessage[] = [];
    for (const message of allRows) {
      const rootId = rootMessageId(message, byId);
      if (!rootId) { orphans.push(message); continue; }
      const group = grouped.get(rootId) ?? [];
      group.push(message);
      grouped.set(rootId, group);
    }
    const result: FeedPost[] = [];
    for (const [rootId, group] of grouped) {
      const post = byId.get(rootId);
      if (!post) continue;
      result.push({ post, replies: group.filter((message) => message.packet.messageId !== rootId).sort((a, b) => a.receivedAt - b.receivedAt) });
    }
    for (const orphan of orphans) result.push({ post: orphan, replies: [] });
    return result.sort((a, b) => b.post.receivedAt - a.post.receivedAt || b.post.packet.messageId.localeCompare(a.post.packet.messageId));
  }, [allRows]);

  useEffect(() => {
    if (Platform.OS === 'android' || !initialLoaded) return;
    const ids = new Set(allRows.map((row) => row.packet.messageId));
    if (!didSeedKnownIds.current) {
      ids.forEach((id) => knownIds.current.add(id));
      didSeedKnownIds.current = true;
      return;
    }
    const freshPosts = posts.filter(({ post }) => !knownIds.current.has(post.packet.messageId) && !post.mine && !(post.packet.type === 'message' && post.packet.quote));
    ids.forEach((id) => knownIds.current.add(id));
    if (!freshPosts.length || loadingOlder.current) return;
    if (scrollOffset.current <= 72) {
      setNewPostCount(0);
      list.current?.scrollToOffset({ offset: 0, animated: false });
    } else {
      setNewPostCount((count) => count + freshPosts.length);
    }
  }, [allRows, initialLoaded, posts]);

  const sendMessage = async (text: string, asset?: PickedChatDocument) => {
    if (sending.current) return;
    sending.current = true;
    setBusy(true);
    const savedQuote = quote;
    setQuote(undefined);
    try {
      await send(plazaId, text, savedQuote, asset ? { ...asset, mimeType: asset.mimeType ?? undefined, width: asset.width ?? undefined, height: asset.height ?? undefined } : undefined);
      (Platform.OS === 'android' ? nativeList.current : list.current)?.scrollToOffset({ offset: 0, animated: true });
    } catch (e) {
      setQuote(savedQuote);
      if (!asset && Platform.OS === 'android') {
        const restored = composerDraft.current ? `${text}\n${composerDraft.current}` : text;
        composerDraft.current = restored;
        setComposerCommand(JSON.stringify({ sequence: ++composerCommandSequence.current, text: restored, focus: true }));
      } else if (!asset) setComposerValue(text);
      Alert.alert(asset ? 'Attachment failed' : 'Post failed', e instanceof Error ? e.message : String(e));
    } finally { sending.current = false; setBusy(false); }
  };

  const sendAttachment = async (asset: PickedChatDocument) => sendMessage('', asset);
  const sendAttachments = async (assets: PickedChatDocument[]) => {
    for (const asset of assets) await sendAttachment(asset);
  };
  const openAttachmentMenu = () => {
    if (!plaza?.joined || !online || busy) return;
    Alert.alert('Add to post', 'Choose an attachment source', [
      { text: 'Photos', onPress: () => void pickChatMediaAssets(['images']).then(sendAttachments).catch((e) => Alert.alert('Attachment failed', String(e))) },
      { text: 'Videos', onPress: () => void pickChatMediaAssets(['videos']).then(sendAttachments).catch((e) => Alert.alert('Attachment failed', String(e))) },
      { text: 'Camera', onPress: () => void takeChatPhotoAsset().then((asset) => asset && sendAttachment(asset)).catch((e) => Alert.alert('Attachment failed', String(e))) },
      { text: 'Files', onPress: () => void pickChatDocumentAsset().then((asset) => asset && sendAttachment(asset)).catch((e) => Alert.alert('Attachment failed', String(e))) },
      { text: 'Cancel', style: 'cancel' },
    ]);
  };

  const loadOlder = useCallback(async () => {
    if (!activeIdentity || loadingOlder.current || !hasMoreOlder.current || allRows.length < 60) return;
    const first = allRows[0];
    if (!first) return;
    loadingOlder.current = true;
    try {
      const more = await plazaRepo.messages(db, activeIdentity.identityId, plazaId, { time: first.receivedAt, id: first.packet.messageId });
      hasMoreOlder.current = more.length === 60;
      more.forEach((message) => knownIds.current.add(message.packet.messageId));
      if (more.length) {
        await warmPlazaMessages(more);
        setOlder((previous) => {
          const merged = new Map((previous.version === historyVersion ? previous.rows : []).map((row) => [row.packet.messageId, row]));
          more.forEach((row) => merged.set(row.packet.messageId, row));
          return { version: historyVersion, rows: [...merged.values()] };
        });
      }
    } catch (e) { Alert.alert('Could not load older posts', String(e)); }
    finally { loadingOlder.current = false; }
  }, [activeIdentity, allRows, db, historyVersion, plazaId]);

  const toggleReplies = async (post: PlazaMessage, currentReplies: PlazaMessage[]) => {
    const id = post.packet.messageId;
    const expanding = !expandedReplies[id];
    setExpandedReplies((previous) => ({ ...previous, [id]: expanding }));
    if (!expanding || !activeIdentity || post.replyCount <= currentReplies.length) return;
    try {
      const loaded = await plazaRepo.replies(db, activeIdentity.identityId, plazaId, id);
      await warmPlazaMessages(loaded);
      setThreadReplies((previous) => ({ ...previous, [id]: loaded }));
    } catch (e) { Alert.alert('Could not load replies', String(e)); }
  };

  const quoteReplyTo = (message: PlazaMessage) => {
    setQuote(messageQuote(message));
  };
  const openForward = (asset: ProfileForwardAsset) => {
    const token = stageProfileForwardBatch([asset]);
    router.push({ pathname: '/share-targets', params: { attachmentBatch: token, title: `Forward ${asset.name}` } } as never);
  };
  const closeImageViewer = () => {
    setImageViewer(null);
    const pending = pendingImageForward.current;
    pendingImageForward.current = null;
    if (pending) requestAnimationFrame(() => openForward(pending));
  };
  const composerReply: ChatReplyRef | null = quote ? {
    messageId: quote.messageId, senderIdentityId: '', senderLabel: quote.nickname,
    preview: quote.preview || 'Attachment', kind: 'text',
  } : null;

  const openInfo = () => router.push({ pathname: '/plaza-info', params: { plazaId, name: plaza?.name ?? '' } });
  const handleScroll = (event: NativeSyntheticEvent<NativeScrollEvent>) => {
    scrollOffset.current = event.nativeEvent.contentOffset.y;
    if (scrollOffset.current <= 40 && newPostCount) setNewPostCount(0);
  };
  const onTargetLayout = () => {
    if (!targetId || !targetReady || targetScrollDone.current) return;
    if (Platform.OS === 'android') { targetScrollDone.current = true; return; }
    const row = allRows.find((item) => item.packet.messageId === targetId);
    if (!row) return;
    const rootId = rootMessageId(row, new Map(allRows.map((item) => [item.packet.messageId, item]))) ?? targetId;
    const index = posts.findIndex((item) => item.post.packet.messageId === rootId);
    if (index >= 0) {
      targetScrollDone.current = true;
      requestAnimationFrame(() => (Platform.OS === 'android' ? nativeList.current : list.current)?.scrollToIndex({ index, animated: false, viewPosition: 0.25 }));
    }
  };

  async function nativeFeedAction(event: { action: string; id?: string; target?: string; text?: string; uri?: string; nickname?: string; fileName?: string; fileMime?: string; fileSize?: number; fileWidth?: number; fileHeight?: number }) {
    const { action, id = '', target, text = '', uri, nickname = '', fileName, fileMime, fileSize, fileWidth, fileHeight } = event;
    if (action === 'older') { await loadOlder(); return; }
    const file = fileName ? { name: fileName, mime: fileMime ?? 'application/octet-stream', size: fileSize ?? 0, width: fileWidth, height: fileHeight } : undefined;
    if (action === 'reply') setQuote({ messageId: id, nickname, preview: text || file?.name || '' });
    else if (action === 'replies') setExpandedReplies((previous) => ({ ...previous, [id]: !previous[id] }));
    else if (action === 'target' && target) router.push({ pathname: '/plaza/[plazaId]', params: { plazaId, targetId: target } });
    else if (action === 'like' && plaza?.joined && online && !busy) await like(plazaId, id);
    else if (action === 'file') { if (file && uri) await openLocalFile(uri, file.name); else Alert.alert('Attachment unavailable', 'This attachment is not stored on this device.'); }
    else if (action === 'image' && file && uri) setImageViewer({ uri, name: file.name, origin: { x: 0, y: 0, width: 0, height: 0 } });
    else if (action === 'copy') {
      if (file?.mime.startsWith('image/') && uri) { if (file.size > 25 * 1024 * 1024) { Alert.alert('Image is too large to copy', 'Use Share or Forward for this image.'); return; } const data = await FileSystem.readAsStringAsync(uri, { encoding: FileSystem.EncodingType.Base64 }); await Clipboard.setImageAsync(data); }
      else await Clipboard.setStringAsync(text || file?.name || '');
    } else if (action === 'forward') {
      if (file && uri) openForward({ uri, name: file.name, mime: file.mime, size: file.size, width: file.width, height: file.height });
      else if (file) Alert.alert('Attachment unavailable', 'This attachment is not stored on this device, so it cannot be forwarded.');
      else if (text) router.push({ pathname: '/share-targets', params: { content: text, title: 'Forward post' } } as never);
      else Alert.alert('Nothing to forward', 'This post has no text or available attachment.');
    } else if (action === 'share') { if (file && uri) await shareLocalFile(uri, file.name); else await Share.share({ message: text }); }
  }

  const handleNativePageAction = ({ nativeEvent }: { nativeEvent: { source: string; action: string; id?: string; target?: string; text?: string; uri?: string; nickname?: string; fileName?: string; fileMime?: string; fileSize?: number; fileWidth?: number; fileHeight?: number } }) => {
    const { source, action, id, target, text, uri, nickname, fileName, fileMime, fileSize, fileWidth, fileHeight } = nativeEvent;
    if (source === 'toolbar') {
      if (action === 'back') { (onHostClose ?? (() => router.back()))(); return; }
      if (action === 'search') router.push({ pathname: '/plaza-search', params: { plazaId } });
      else if (action === 'info') openInfo();
      return;
    }
    if (source === 'feed') {
      if (action === 'target-missing') { setTargetNotice('The original message is not stored on this phone. Public plazas do not download missing history.'); return; }
      if (action === 'read-committed') { void refreshBadges().catch(() => undefined); return; }
      void nativeFeedAction({ action, id, target, text, uri, nickname, fileName, fileMime, fileSize, fileWidth, fileHeight }).catch((e) => Alert.alert('Post action failed', String(e)));
      return;
    }
    if (action === 'clear-reply') setQuote(undefined);
    else if (action === 'attach') openAttachmentMenu();
    else if (action === 'send' && text) void sendMessage(text);
  };

  return <>
    <Stack.Screen options={{ headerShown: false }} />
    {Platform.OS === 'android' ? <NativePlazaPage ref={nativeList} style={{ flex: 1 }}
      model={JSON.stringify({
        ownerId: activeIdentity?.identityId ?? '', plazaId,
        palette: theme,
        title: formatPlazaName(plaza?.name ?? 'Public plaza'),
        avatar: plazaDisplayName,
        subtitle: `Anonymous posts · ${online ? 'UDP on' : 'Offline'}`,
        error: error ?? '', targetNotice,
        footer: !plaza?.joined ? 'You have left this plaza. Local posts are read-only.' : '',
        feed: { palette: theme,
          targetId: targetId ?? '',
          expandedIds: Object.keys(expandedReplies).filter((id) => expandedReplies[id]),
          likeEnabled: !!plaza?.joined && online && !busy,
          empty: initialLoaded ? 'No posts received yet. New posts appear here when they arrive over UDP.' : 'Loading posts…' },
        composer: { palette: theme, busy, blocked: !plaza?.joined || !online, placeholder: plaza?.joined ? 'Write a public post…' : 'Left plaza — posts are read-only', reply: quote ? { nickname: quote.nickname, preview: quote.preview || 'Attachment' } : null },
      })}
      onReady={() => { setNativeFeedReady(true); onTargetLayout(); }}
      onScrollPosition={({ nativeEvent }) => { scrollOffset.current = nativeEvent.offset; if (Platform.OS !== 'android' && nativeEvent.offset <= 40 && newPostCount) setNewPostCount(0); }}
      onDraftChanged={({ nativeEvent }) => { composerDraft.current = nativeEvent.text; }}
      onAction={handleNativePageAction} /> : <View style={{ flex: 1, backgroundColor: theme.background, paddingTop: insets.top }}>
      <ChatShellHeaderBar backgroundColor={theme.background} textColor={theme.text} onBack={onHostClose ?? (() => router.back())}
        title={<View style={{ flexDirection: 'row', alignItems: 'center', gap: 10 }}><Pressable ref={plazaAvatarRef} accessibilityRole="button" accessibilityLabel={`${plazaDisplayName} plaza info`} onPress={pressPlazaAvatar}><GroupNameAvatar name={plazaDisplayName} size={32} /></Pressable><View style={{ flex: 1 }}>
          <Text numberOfLines={1} style={{ color: theme.text, fontSize: 19, fontWeight: '700' }}>{formatPlazaName(plaza?.name ?? 'Public plaza')}</Text>
          <Text style={{ color: theme.textSecondary, fontSize: 12 }}>Anonymous posts · {online ? 'UDP on' : 'Offline'}</Text>
        </View></View>}
        right={<HeaderMenuButton color={theme.text} onPress={() => Alert.alert('Public plaza', 'Posts are anonymous; nicknames are not verified.', [
          { text: 'Search posts', onPress: () => router.push({ pathname: '/plaza-search', params: { plazaId } }) },
          { text: 'Plaza info / invite', onPress: openInfo }, { text: 'Cancel', style: 'cancel' },
        ])} />} />
      {error ? <Text selectable style={{ color: theme.danger, paddingHorizontal: 16, paddingVertical: 8 }}>{error}</Text> : null}
      {targetNotice ? <Text selectable style={{ color: theme.textSecondary, paddingHorizontal: 16, paddingVertical: 8 }}>{targetNotice}</Text> : null}
      <View style={{ flex: 1 }}>
        <FlatList
          ref={list}
          data={posts}
          keyExtractor={(item) => item.post.packet.messageId}
          contentInsetAdjustmentBehavior="automatic"
          contentContainerStyle={{ paddingTop: 12, paddingBottom: 10, flexGrow: posts.length ? 0 : 1 }}
          maintainVisibleContentPosition={{ minIndexForVisible: 0 }}
          onScroll={handleScroll}
          scrollEventThrottle={16}
          onContentSizeChange={onTargetLayout}
          onScrollToIndexFailed={({ index }) => setTimeout(() => list.current?.scrollToIndex({ index, animated: false, viewPosition: 0.25 }), 80)}
          onEndReached={() => void loadOlder()}
          onEndReachedThreshold={0.35}
          ListEmptyComponent={<View style={{ flex: 1, alignItems: 'center', justifyContent: 'center', paddingHorizontal: 28 }}>
            <Text style={{ color: theme.textSecondary, textAlign: 'center', lineHeight: 22 }}>{initialLoaded ? 'No posts received yet. New posts appear here when they arrive over UDP.' : 'Loading posts…'}</Text>
          </View>}
          renderItem={({ item }) => {
            const id = item.post.packet.messageId;
            const expandedMap = new Map<string, PlazaMessage>();
            [...(threadReplies[id] ?? []), ...item.replies].forEach((reply) => expandedMap.set(reply.packet.messageId, reply));
            const expanded = [...expandedMap.values()].sort((a, b) => a.receivedAt - b.receivedAt);
            const stats = likes[plazaId];
            const packet = item.post.packet;
            const file = packet.type === 'message' ? packet.file : undefined;
            const postText = packet.type === 'message' ? packet.text : '';
            const forwardAsset = file && item.post.uri ? {
              uri: item.post.uri, name: file.name, mime: file.mime, size: file.size,
              width: file.width, height: file.height,
            } satisfies ProfileForwardAsset : null;
            return <PlazaPostCard post={item.post} replies={expanded} likeCount={stats?.counts[id] ?? 0} liked={stats?.mine.includes(id) ?? false}
              likeEnabled={!!plaza?.joined && online && !busy} repliesExpanded={!!expandedReplies[id]}
              onToggleReplies={() => void toggleReplies(item.post, expanded)} onReply={() => quoteReplyTo(item.post)}
              onCopy={(value, imageUri, imageName) => {
                if (imageUri) {
                  const imageFile = file && file.mime.startsWith('image/') ? file : null;
                  if (imageFile && imageFile.size > 25 * 1024 * 1024) {
                    Alert.alert('Image is too large to copy', 'Use Share or Forward for this image.');
                    return;
                  }
                  void FileSystem.readAsStringAsync(imageUri, { encoding: FileSystem.EncodingType.Base64 })
                    .then((base64) => Clipboard.setImageAsync(base64))
                    .catch((e) => Alert.alert('Copy failed', String(e)));
                } else if (value) {
                  void Clipboard.setStringAsync(value).catch((e) => Alert.alert('Copy failed', String(e)));
                } else if (imageName) {
                  void Clipboard.setStringAsync(imageName).catch((e) => Alert.alert('Copy failed', String(e)));
                }
              }}
              onForward={() => {
                if (forwardAsset) {
                  openForward(forwardAsset);
                } else if (file) {
                  Alert.alert('Attachment unavailable', 'This attachment is not stored on this device, so it cannot be forwarded.');
                } else if (postText) {
                  router.push({ pathname: '/share-targets', params: { content: postText, title: 'Forward post' } } as never);
                } else {
                  Alert.alert('Nothing to forward', 'This post has no text or available attachment.');
                }
              }}
              onShare={() => {
                if (file && item.post.uri) void shareLocalFile(item.post.uri, file.name).catch((e) => Alert.alert('Share failed', String(e)));
                else void Share.share({ message: postText }).catch((e) => Alert.alert('Share failed', String(e)));
              }}
              onImagePress={(uri, name, origin) => setImageViewer({ uri, name, origin })}
              onLike={() => void like(plazaId, id).catch((e) => Alert.alert('Like not sent', String(e)))}
              onFilePress={(uri, name) => void openLocalFile(uri, name).catch((e) => Alert.alert('Could not open file', String(e)))}
              onReplyTarget={(messageId) => router.push({ pathname: '/plaza/[plazaId]', params: { plazaId, targetId: messageId } })} />;
          }}
        />
        {newPostCount > 0 ? <Pressable accessibilityRole="button" onPress={() => { setNewPostCount(0); list.current?.scrollToOffset({ offset: 0, animated: true }); }}
          style={{ position: 'absolute', top: 8, alignSelf: 'center', paddingHorizontal: 14, paddingVertical: 8, borderRadius: 20, backgroundColor: theme.tint, zIndex: 2 }}>
          <Text style={{ color: theme.textOnAccent, fontSize: 13, fontWeight: '700' }}>{newPostCount} new {newPostCount === 1 ? 'post' : 'posts'} · View ↑</Text>
        </Pressable> : null}
      </View>
      <View style={{ paddingBottom: insets.bottom, backgroundColor: theme.background }}>
        {!plaza?.joined ? <Text style={{ color: theme.textSecondary, textAlign: 'center', paddingVertical: 8 }}>You have left this plaza. Local posts are read-only.</Text> : null}
        <ChatComposerBar value={composerValue} onChangeText={(value) => { composerDraft.current = value; setComposerValue(value); }}
          onSend={(text) => { setComposerValue(''); void sendMessage(text); }}
          onAttach={() => undefined} onAttachPress={openAttachmentMenu}
          attachDisabled={!plaza?.joined || !online || busy} sendBlocked={!plaza?.joined || !online || busy}
          placeholder={plaza?.joined ? 'Write a public post…' : 'Left plaza — posts are read-only'}
          replyTo={composerReply} onClearReply={() => setQuote(undefined)} keyboardLift="spacer" />
      </View>
    </View>}
    {imageViewer ? <ChatImageViewer uri={imageViewer.uri} fileName={imageViewer.name} origin={imageViewer.origin}
      onClose={closeImageViewer}
      onForward={() => {
        const packet = posts.flatMap((post) => [post.post, ...post.replies]).find((message) => message.uri === imageViewer.uri)?.packet;
        const file = packet?.type === 'message' ? packet.file : undefined;
        pendingImageForward.current = { uri: imageViewer.uri, name: file?.name ?? imageViewer.name,
          mime: file?.mime ?? 'image/*', size: file?.size, width: file?.width, height: file?.height };
      }} /> : null}
  </>;
}
