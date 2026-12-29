import { AppAlert as Alert } from '@/components/app-alert';
import {useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { markNativeChatOpen } from './open-trace';
import {
  Dimensions, Platform, Share, StyleSheet, Text, View, type FlatList as FlatListType} from 'react-native';
import * as Clipboard from 'expo-clipboard';
import { router, useFocusEffect, useLocalSearchParams, useNavigation, useRootNavigation } from 'expo-router';
import { Stack } from 'expo-router';
import { useSQLiteContext } from 'expo-sqlite';
import { useSafeAreaInsets } from 'react-native-safe-area-context';
import {
  ChatThreadView,
  type ChatThreadViewHandle,
  type NativeChatMessage,
} from 'chat-thread';

import {
  ChatComposerBar,
  ChatThreadSkeleton,
  GroupShellHeader,
  HeaderMenuButton,
  P2pShellHeader,
} from '@/components/chat-thread';
import { type ChatMenuAction } from '@/components/chat-message-menu';
import { GroupOverflowMenu, type GroupMenuAction } from '@/components/group-overflow-menu';
import { openProfile, type AvatarOrigin, type ScreenRect } from '@/utils/profile-transition';
import { normalizeAvatarId } from '@/constants/avatars';
import { MessageBubble } from '@/components/message-bubble';
import { CopyIcon, DeleteIcon, ForwardIcon, ReplyIcon, ShareIcon } from '@/components/qr-icons';
import {
  CHAT_TRANSITION_FALLBACK_MS,
  chatThreadPreparedTransition,
  chatThreadScreenOptions,
} from '@/constants/chat-navigation';
import { CHAT_OPEN_WINDOW, CHAT_PAGE_SIZE } from '@/constants/chat-prefetch';
import { markChatOpenPerf } from '@/utils/chat-open-perf';
import { Spacing } from '@/constants/theme';
import { repo } from '@/db/repository';
import { useTheme } from '@/hooks/use-theme';
import { useNativeProfileActions, type NativeProfileCommand } from '@/hooks/use-native-profile-actions';
import { useApp } from '@/providers/app-provider';
import {
  isGroupMemberOnlineForGroup,
  isPeerOnline,
} from '@/services/channel-online';
import {
  chatFileKind,
  chatFileKindGlyph,
  chatFileKindLabel,
  ensureVideoPoster,
  formatChatFileBytes,
  peekVideoPoster,
} from '@/services/chat-file-preview';
import {
  getChatFileProgress,
  hydrateChatFileProgress,
  parseChatFileDescriptor,
  pickAndSendChatAttachmentsNative,
  pickChatAttachmentAssetsNative,
  pickChatDocumentAsset,
  pickChatMediaAssets,
  takeChatPhotoAsset,
  sendChatFileMessage,
  sendGroupChatFileMessage,
  subscribeChatFileUi,
  type PickedChatDocument,
} from '@/services/chat-files';
import { shareLocalFile } from '@/services/chat-media-actions';
import { stageProfileForwardBatch } from '@/services/profile-forward-batch';
import { ChatImageViewer, type ChatImageOrigin } from '@/components/chat-image-viewer';
import { DEFAULT_AVATAR_ID } from '@/constants/avatars';
import {
  buildReplyRef,
  displayTextFromPlaintext,
  encodeReplyText,
  parseReplyText,
} from '@/services/chat-reply';
import { leaveGroup, sendGroupText } from '@/services/groups';
import { sendTextMessage } from '@/services/messaging';
import { sendChatAttachmentFromNative, sendGroupTextFromNativeSession, sendP2pTextFromNativeSession } from '@/services/native-chat-commit';
import type { ChatReplyRef, Conversation, Group, GroupMember, Message } from '@/types/models';
import {
  buildChronoChatList,
  computeInitialUnreadAnchor,
  createOptimisticTextMessage,
  mergePersistedWithOptimistic,
  replacePendingOutgoing,
  resolveChatOpenWindowSize,
  upsertMessageRow,
} from '@/utils/chat-list';
import {
  armNewChatMessages,
  claimChatMessageEnter,
  markChatMessagesSeen,
  resetChatMessageEnterSession,
} from '@/utils/chat-message-enter';
import {
  dismissChatMessageMenu,
  presentChatMessageMenu,
} from '@/utils/chat-message-menu-bridge';
import {
  chatCacheKeyForConversation,
  chatCacheKeyForGroup,
  activateChatSession,
  clearChatSessionSnapshot,
  isChatSessionSnapshotFresh,
  isChatSessionSnapshotReady,
  patchChatSessionSnapshot,
  readChatSessionSnapshot,
  setChatSessionAtBottom,
  writeChatSessionSnapshot,
} from '@/utils/chat-session-cache';
import { warmInlineMedia } from '@/utils/chat-session-prefetch';
import { diag, shortId } from '@/utils/diag';
import { scheduleAfterChatTransition } from '@/utils/schedule-after-chat-transition';
import { presentNativeChat, markNativeChatHostOpen, finishNativeChatHostClose, getNativeChatHostState, subscribeNativeChatHost, type NativeChatHostTarget } from '@/utils/native-chat-host';

import { LabThreadFrame } from './lab-thread-frame';

type Props = {
  conversationId: string;
};

type ChatRouteParams = {
  from?: string;
  title?: string;
  online?: string;
  total?: string;
  targetMessageId?: string;
};

type ThreadBodyProps = Props & {
  hosted: boolean;
  routeParams: ChatRouteParams & { nativeSessionId?: number };
  navigation: any;
  onHostClose?: () => void;
  onNativeListReady?: () => void;
  transitionActive?: boolean;
  nativeWindow?: boolean;
};

type ThreadKind = 'p2p' | 'group';

/** Native RecyclerView only binds visible cells, so keep several screens ahead. */
const NATIVE_HISTORY_PAGE_SIZE = CHAT_PAGE_SIZE * 3;

function messageSyncToken(rows: readonly Message[]): string {
  return [...rows]
    .reverse()
    .map(
      (row) =>
        `${row.messageId}:${row.orderId}:${row.deliveryStatus}:${row.receivedCount ?? 0}`
    )
    .join('|');
}

/** Match production: groups warm under `group:{id}`, p2p under `conv:{id}`. */
function labSessionKey(conversationId: string): string {
  if (conversationId.startsWith('group:')) {
    return chatCacheKeyForGroup(conversationId.slice('group:'.length));
  }
  return chatCacheKeyForConversation(conversationId);
}

/** Keep the instant-open tail current as soon as an outgoing row is persisted. */
function syncOutgoingMessageToWarmSnapshot(
  conversationId: string,
  message: Message,
  pendingId?: string
): void {
  const key = labSessionKey(conversationId);
  const snapshot = readChatSessionSnapshot(key);
  if (!snapshot?.warmedAt) return;

  const messageForCache = {
    ...message,
    ...(message.uiRowKey || !pendingId ? {} : { uiRowKey: pendingId }),
  };
  const rows = upsertMessageRow(
    snapshot.messages.filter((row) => row.messageId !== pendingId),
    messageForCache
  ).sort((a, b) => a.orderId < b.orderId ? -1 : a.orderId > b.orderId ? 1 : a.createdAt - b.createdAt);
  const windowSize = resolveChatOpenWindowSize(snapshot.unreadCount ?? 0);
  writeChatSessionSnapshot(key, {
    ...snapshot,
    messages: rows.length > windowSize ? rows.slice(-windowSize) : rows,
    warmedAt: Date.now(),
    partial: true,
  });
}

function readWarmMessages(conversationId: string): Message[] {
  const snap = readChatSessionSnapshot(labSessionKey(conversationId));
  if (!snap?.warmedAt || snap.messages.length === 0) return [];
  // The first native frame is held for the whole push animation. Never let a
  // stale/mis-keyed RAM row (and especially its image URI) paint on this route.
  const groupId = conversationId.startsWith('group:')
    ? conversationId.slice('group:'.length)
    : null;
  const owned = snap.messages.filter((message) =>
    groupId ? message.groupId === groupId : message.conversationId === conversationId
  );
  const windowSize = resolveChatOpenWindowSize(snap.unreadCount ?? 0);
  return owned.length > windowSize ? owned.slice(-windowSize) : owned;
}

type NativeOpenScrollTarget = {
  id: string | null;
  align: 'top' | 'bottom' | 'end' | 'quote' | 'auto' | 'auto-unread';
  alignTop: boolean;
};

function openScrollState(
  messages: Message[],
  unreadCount: number
): {
  unreadAnchorId: string | null;
  unreadCount: number;
  scrollTarget: NativeOpenScrollTarget;
} {
  const unreadAnchorId = computeInitialUnreadAnchor(messages, unreadCount);
  return {
    unreadAnchorId,
    unreadCount,
    scrollTarget: unreadAnchorId
      ? { id: 'sys-unread-separator', align: 'auto-unread', alignTop: false }
      : { id: null, align: 'auto', alignTop: false },
  };
}

function readWarmOpenState(
  conversationId: string,
  targetMessageId?: string,
  nativeOwnsOpeningWindow = false,
) {
  if (nativeOwnsOpeningWindow) {
    return {
      messages: [] as Message[],
      hasSnapshot: false,
      ready: false,
      members: [] as GroupMember[],
      unreadAnchorId: null,
      unreadCount: 0,
      scrollTarget: targetMessageId
        ? { id: targetMessageId, align: 'quote' as const, alignTop: false }
        : { id: null, align: 'auto' as const, alignTop: false },
    };
  }
  const key = labSessionKey(conversationId);
  const fresh = isChatSessionSnapshotFresh(key);
  const hasSnapshot = isChatSessionSnapshotReady(key);
  const snapshot = hasSnapshot ? readChatSessionSnapshot(key) : null;
  // For unread threads, a warm snapshot can be behind the inbox's unread
  // counter (for example after a background receive). Showing it during the
  // push and replacing it with the DB tail at transition-end makes the user
  // see the old tail flash before the new messages. Keep the native skeleton
  // in that case; the opening DB window is committed once the transition ends.
  const warmMessages = !nativeOwnsOpeningWindow && hasSnapshot && (targetMessageId || (snapshot?.unreadCount ?? 0) === 0)
    ? readWarmMessages(conversationId)
    : [];
  const messages =
    targetMessageId && !warmMessages.some((message) => message.messageId === targetMessageId)
      ? []
      : warmMessages;
  if (targetMessageId) {
    return {
      messages,
      hasSnapshot,
      ready: Boolean(fresh && snapshot && messages.length > 0),
      members: nativeOwnsOpeningWindow ? [] : snapshot?.members ?? [],
      unreadAnchorId: null,
      unreadCount: 0,
      scrollTarget: {
        id: targetMessageId,
        align: 'quote' as const,
        alignTop: false,
      },
    };
  }
  return {
    messages,
    hasSnapshot,
    ready: Boolean(fresh && snapshot &&
      (snapshot.messages.length === 0 || messages.length > 0)),
    members: nativeOwnsOpeningWindow ? [] : snapshot?.members ?? [],
    ...openScrollState(messages, snapshot?.unreadCount ?? 0),
  };
}

function formatTime(ms: number): string {
  try {
    return new Date(ms).toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' });
  } catch {
    return '';
  }
}

/**
 * Chats ChatQuotePreview(inComposer): muted reply line.
 * Own messages show preview only (no nickname); others show "{sender}: {preview}".
 */
function replyPreviewLine(
  ref: ChatReplyRef | null | undefined,
  selfIdentityId?: string | null
): string | null {
  if (!ref) return null;
  const preview = (ref.preview || 'Message').trim() || 'Message';
  const isSelf = Boolean(selfIdentityId) && ref.senderIdentityId === selfIdentityId;
  if (isSelf) return preview;
  const sender = ref.senderLabel?.trim();
  return sender ? `${sender}: ${preview}` : preview;
}

/** Maps transport state to the compact status shown under an outgoing bubble. */
function deliveryStatusLabel(
  status: Message['deliveryStatus'],
  isGroup: boolean,
  receivedCount: number
): string {
  const received = isGroup ? ` · Received ${receivedCount}` : '';
  switch (status) {
    case 'pending':
    case 'paused':
      return 'Queued';
    case 'sent':
      return isGroup ? `Delivering${received}` : 'Sent';
    case 'delivering':
      return `Delivering${received}`;
    case 'delivered':
      return `Delivered${received}`;
    case 'failed':
    case 'rejected':
      return '⚠ Failed';
  }
}

const COLD_PLACEHOLDERS: NativeChatMessage[] = [
  { id: 'ph-a', text: '', mine: false, kind: 'placeholder' },
  { id: 'ph-b', text: '', mine: true, kind: 'placeholder' },
  { id: 'ph-c', text: '', mine: false, kind: 'placeholder' },
  { id: 'ph-d', text: '', mine: true, kind: 'placeholder' },
];

function toNativeMessages(
  rows: readonly Message[],
  isGroup: boolean,
  enableEnterAnimations: boolean,
  senderNameById: Map<string, string>,
  selfNickname: string | null | undefined,
  selfAvatarId: number,
  selfIdentityId: string | null | undefined,
  videoPosters: ReadonlyMap<string, string>
): NativeChatMessage[] {
  return rows.map((m) => {
    const mine = m.isOutgoing;
    const rowId = m.uiRowKey ?? m.messageId;
    const sender =
      isGroup
        ? mine ? selfNickname?.trim() || 'Me' : senderNameById.get(m.senderIdentityId) ?? m.senderIdentityId.slice(0, 8)
        : null;
    // Avatars in BOTH p2p and group (native shows self + peer avatars).
    const showAvatar = m.messageType !== 'system';
    // Stable author id so an avatar tap can open the right profile. Outgoing
    // rows resolve to the active identity.
    const senderIdentityId = mine ? selfIdentityId ?? m.senderIdentityId : m.senderIdentityId;
    const avatarLabel = mine
      ? selfNickname?.trim() || 'Me'
      : sender || m.senderIdentityId.slice(0, 1);
    // Self uses the active identity avatar; peers fall back to the default pack id
    // (Contact has no avatar id yet).
    const avatarId = mine ? selfAvatarId : DEFAULT_AVATAR_ID;
    // Native adapter also forces enter on append; keep claim for JS fallback path.
    const animateEnter = claimChatMessageEnter({
      messageId: rowId,
      enabled: enableEnterAnimations,
    });

    if (m.messageType === 'system') {
      const unread = m.messageId === 'sys-unread-separator';
      return {
        id: rowId,
        sourceMessageId: m.messageId,
        text: m.plaintext ?? (unread ? 'Unread messages' : ''),
        mine: false,
        kind: unread ? 'unread' : 'system',
        time: null,
        status: null,
      };
    }

    const file = parseChatFileDescriptor(m.plaintext);
    if (file || m.messageType === 'file') {
      const desc = file;
      const fKind = desc ? chatFileKind(desc.mime, desc.fileName) : ('other' as const);
      const quoted = desc?.replyTo ?? null;
      const mime = desc?.mime ?? null;
      const isImage = fKind === 'image' || (mime?.startsWith('image/') ?? false);
      const mediaKind =
        fKind === 'image'
          ? 'image'
          : fKind === 'video'
            ? 'video'
            : fKind === 'audio'
              ? 'audio'
              : 'file';
      // Only render inline once the local file exists (sent copy / completed pull).
      const progress = desc ? getChatFileProgress(desc.fileId) : null;
      const localUri = progress?.localUri ?? null;
      // Outgoing photos can use their original URI as an immediate preview.
      // Incoming URIs point at the destination file while it is being pulled;
      // don't ask the native decoder to read that partial/empty file. Switching
      // null -> completed URI also guarantees a fresh decode after verification.
      const readyLocalUri = mine || progress?.status === 'completed' ? localUri : null;
      const imageUri = isImage ? (mine ? progress?.previewUri ?? readyLocalUri : readyLocalUri) : null;
      const fileUri = !isImage
        ? mediaKind === 'video' && mine ? progress?.previewUri ?? readyLocalUri : readyLocalUri
        : null;
      const preparing = mine && progress?.status === 'descriptor_pending' && !progress.copying;
      const copying =
        mine &&
        progress &&
        progress.copying === true &&
        progress.status === 'descriptor_pending';
      const overview = progress?.status === 'failed' && !mine
        ? `Download failed · ${formatChatFileBytes(desc?.fileSize ?? 0)}`
        : preparing
        ? `Preparing ${mediaKind === 'video' ? 'video' : 'attachment'}…`
        : copying
        ? progress.total > 0
          ? `Copying ${Math.min(99, Math.round((100 * progress.bytes) / progress.total))}%`
          : 'Copying…'
        : desc
          ? `${chatFileKindLabel(fKind)} · ${formatChatFileBytes(desc.fileSize)}`
          : chatFileKindLabel(fKind);
      return {
        id: rowId,
        sourceMessageId: m.messageId,
        text: '',
        mine,
        kind: 'file',
        sender,
        senderIdentityId,
        time: formatTime(m.createdAt),
        status: mine
          ? deliveryStatusLabel(
              m.deliveryStatus,
              isGroup,
              m.receivedCount ?? 0
            )
          : null,
        quoteSender: quoted?.senderLabel ?? null,
        quotePreview: quoted?.preview ?? null,
        quoteTime: quoted?.createdAt ? formatTime(quoted.createdAt) : null,
        quoteMessageId: quoted?.messageId ?? null,
        fileName: desc?.fileName ?? chatFileKindLabel(fKind),
        fileGlyph: chatFileKindGlyph(fKind),
        fileSubtitle: overview,
        fileProgress: copying && progress.total > 0
          ? Math.min(1, progress.bytes / progress.total)
          : null,
        animateEnter,
        showAvatar,
        avatarLabel,
        avatarId,
        imageUri,
        mediaFileId: desc?.fileId ?? null,
        mediaWidth: desc?.w ?? 0,
        mediaHeight: desc?.h ?? 0,
        fileUri,
        fileMime: mime,
        mediaKind,
        videoPosterUri: desc && mediaKind === 'video'
          ? videoPosters.get(desc.fileId) ?? peekVideoPoster(desc.fileId) ?? null
          : null,
      };
    }

    const parsed = parseReplyText(m.plaintext);
    return {
      id: rowId,
      sourceMessageId: m.messageId,
      text: displayTextFromPlaintext(m.plaintext) || m.ciphertext || '',
      mine,
      kind: 'text',
      sender,
      senderIdentityId,
      time: formatTime(m.createdAt),
      status: mine
        ? deliveryStatusLabel(
            m.deliveryStatus,
            isGroup,
            m.receivedCount ?? 0
          )
        : null,
      quoteSender: parsed.replyTo?.senderLabel ?? null,
      quotePreview: parsed.replyTo?.preview ?? null,
      quoteTime: parsed.replyTo?.createdAt ? formatTime(parsed.replyTo.createdAt) : null,
      quoteMessageId: parsed.replyTo?.messageId ?? null,
      animateEnter,
      showAvatar,
      avatarLabel,
      avatarId,
    };
  });
}

/**
 * Production chat thread — Android uses native ChatThread (bubbles + composer + IME pan).
 * Other platforms keep the JS frame until iOS lands.
 */
export function LabThreadScreen({
  conversationId,
  onNativeListReady,
}: Props & { onNativeListReady?: () => void }) {
  const routeParams = useLocalSearchParams<ChatRouteParams>();
  const navigation = useNavigation();
  return (
    <LabThreadBody
      conversationId={conversationId}
      routeParams={routeParams}
      navigation={navigation}
      hosted={false}
      onNativeListReady={onNativeListReady}
    />
  );
}

export function HostedLabThreadScreen({
  target,
  onHostClose,
  onNativeListReady,
  transitionActive,
  nativeWindow = false,
}: {
  target: NativeChatHostTarget;
  onHostClose: () => void;
  onNativeListReady?: () => void;
  transitionActive: boolean;
  nativeWindow?: boolean;
}) {
  const navigation = useRootNavigation();
  return (
    <LabThreadBody
      conversationId={target.conversationId}
      routeParams={{ ...target, nativeSessionId: target.sessionId }}
      navigation={navigation}
      hosted
      onHostClose={onHostClose}
      onNativeListReady={onNativeListReady}
      transitionActive={transitionActive}
      nativeWindow={nativeWindow}
    />
  );
}

function LabThreadBody({
  conversationId,
  routeParams,
  navigation,
  hosted,
  onHostClose,
  onNativeListReady,
  transitionActive = true,
  nativeWindow = false,
}: ThreadBodyProps) {
  const theme = useTheme();
  const db = useSQLiteContext();
  const safeAreaInsets = useSafeAreaInsets();
  useEffect(() => {
    if (!transitionActive) return;
    // NativeChatRuntime marks the foreground owner directly in
    // NativeChatSessionStore. Keep this JS registry for standalone and
    // non-Android compatibility sessions only.
    if (Platform.OS === 'android' && nativeWindow) return;
    return activateChatSession(labSessionKey(conversationId));
  }, [conversationId, nativeWindow, transitionActive]);
  const {
    from,
    title: routeTitle,
    online: routeOnline,
    total: routeTotal,
    targetMessageId: routeTargetMessageId,
  } = routeParams;
  const targetMessageId =
    typeof routeTargetMessageId === 'string' && routeTargetMessageId.trim()
      ? routeTargetMessageId.trim()
      : undefined;
  // Android holds the opening snapshot until the route-owned native host settles.
  const isPreparedChatsEntry = Platform.OS === 'android';
  const finishNavigationTransitionRef = useRef<() => void>(() => undefined);
  const initialNativePositionConversationRef = useRef(conversationId);
  if (initialNativePositionConversationRef.current !== conversationId) {
    initialNativePositionConversationRef.current = conversationId;
  }
  const afterEntryTasksRef = useRef<Set<() => void>>(new Set());
  const initialMemberCount = Math.max(0, Number(routeTotal) || 0);
  const initialOnlineCount = Math.max(0, Number(routeOnline) || 0);
  const [initialOpen] = useState(() => readWarmOpenState(
    conversationId,
    targetMessageId,
    Platform.OS === 'android',
  ));
  const hydratedRef = useRef(false);
  /** Blocks inbox reload from resurrecting locally deleted rows. */
  const deletedIdsRef = useRef<Set<string>>(new Set());
  const listRef = useRef<FlatListType<Message> | null>(null);
  const nativeThreadRef = useRef<ChatThreadViewHandle | null>(null);
  const oldestOrderIdRef = useRef<string | null>(null);
  const hasMoreOlderRef = useRef(true);
  const loadingOlderRef = useRef(false);
  const olderPageCacheRef = useRef<{ before: string; rows: Message[] } | null>(null);
  const postTransitionTaskRef = useRef<(() => void) | null>(null);
  /** Hold DB open-hydrate until the route transition ends to avoid mid-transition message drag. */
  const transitionSettledRef = useRef(false);
  const pendingOpenMessagesRef = useRef<Message[] | null>(null);
  const pendingOpenScrollRef = useRef<ReturnType<typeof openScrollState> | null>(null);
  /** Resolves after open-path file localUri hydrate (agent.62 §3). */
  const openMediaReadyRef = useRef<{
    promise: Promise<void>;
    resolve: () => void;
  } | null>(null);
  const leavingRef = useRef(false);
  const lastSyncTokenRef = useRef('');
  const inboxCheckRunningRef = useRef(false);
  const inboxCheckPendingRef = useRef(false);
  const {
    activeIdentity,
    instance,
    contacts,
    groups,
    discoveredPeers,
    inboxRevision,
    refresh,
    refreshBadges,
    refreshConversations,
    lanPresenceActive,
  } = useApp();
  const groupsRef = useRef(groups);
  groupsRef.current = groups;
  const rosterContextRef = useRef({
    selfIdentityId: activeIdentity?.identityId,
    discoveredPeers,
    contacts,
  });
  rosterContextRef.current = {
    selfIdentityId: activeIdentity?.identityId,
    discoveredPeers,
    contacts,
  };

  const [messages, setMessages] = useState<Message[]>(nativeWindow ? [] : initialOpen.messages);
  const [listReady, setListReady] = useState(initialOpen.ready);
  const [kind, setKind] = useState<ThreadKind | null>(
    conversationId.startsWith('group:') ? 'group' : null
  );
  const [peerIdentityId, setPeerIdentityId] = useState<string | null>(null);
  const [group, setGroup] = useState<Group | null>(null);
  const [members, setMembers] = useState<GroupMember[]>(initialOpen.members);
  const [error, setError] = useState<string | null>(null);
  const [replyTo, setReplyTo] = useState<ChatReplyRef | null>(null);
  const [composerSeed, setComposerSeed] = useState('');
  const [composerRestoreNonce, setComposerRestoreNonce] = useState(0);
  const [loadingOlder, setLoadingOlder] = useState(false);
  const [focusNonce, setFocusNonce] = useState(0);
  const [menuOpen, setMenuOpen] = useState(false);
  const [menuAnchor, setMenuAnchor] = useState<ScreenRect | null>(null);
  // Unread separator anchor + native chip + first-paint scroll target (agent.33 §2).
  const [unreadAnchorId, setUnreadAnchorId] = useState<string | null>(
    initialOpen.unreadAnchorId
  );
  const [unreadChipCount, setUnreadChipCount] = useState(initialOpen.unreadCount);
  const [scrollTarget, setScrollTarget] = useState<NativeOpenScrollTarget>(
    initialOpen.scrollTarget
  );
  // Bumped on send so native pins the sheet to the newest row (measured shift).
  const [pinNonce, setPinNonce] = useState(0);
  const [pinMessageId, setPinMessageId] = useState<string | null>(null);
  // Mount ChatThread immediately; keep its opening snapshot fixed throughout
      // the prepared route transition, then publish live messages after it ends.
  const [nativeSurfaceReady, setNativeSurfaceReady] = useState(true);
  // Keep the native RecyclerView's first visual snapshot unchanged while its
  // parent page is translating. Data and composer state may continue to load.
  const [settledConversationId, setSettledConversationId] = useState('');
  // Full-screen image viewer target (native onImagePress / long-press Save).
  const [imageViewer, setImageViewer] = useState<{
    uri: string;
    fileName: string;
    origin: ChatImageOrigin;
  } | null>(null);
  // Bumped when chat-file progress/localUri changes so inline images hydrate.
  const [fileUiRevision, setFileUiRevision] = useState(0);
  const [nativeSessionFailedConversation, setNativeSessionFailedConversation] = useState<string | null>(null);
  const fileUiRefreshTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const lastFileUiRefreshAtRef = useRef(0);
  /** Posters are decoded asynchronously off the native RecyclerView bind path. */
  const [videoPosters, setVideoPosters] = useState<Map<string, string>>(() => new Map());
  const useNative = Platform.OS === 'android';
  // Android owns both tail and target-centred SQLite windows.
  const nativeSessionAllowed =
    useNative && nativeSessionFailedConversation !== conversationId;
  const nativeWindowOwnsSession = nativeSessionAllowed && nativeWindow && !!routeParams.nativeSessionId;

  const scheduleAfterEntry = useCallback((task: () => void): (() => void) => {
    if (!isPreparedChatsEntry) return scheduleAfterChatTransition(navigation!, task);
    if (transitionSettledRef.current) {
      task();
      return () => undefined;
    }
    afterEntryTasksRef.current.add(task);
    return () => { afterEntryTasksRef.current.delete(task); };
  }, [isPreparedChatsEntry, navigation]);

  const requestFileUiRefresh = useCallback(() => {
    if (fileUiRefreshTimerRef.current) return;
    const elapsed = Date.now() - lastFileUiRefreshAtRef.current;
    const publish = () => {
      fileUiRefreshTimerRef.current = null;
      lastFileUiRefreshAtRef.current = Date.now();
      setFileUiRevision((revision) => revision + 1);
    };
    if (elapsed >= 160) {
      publish();
    } else {
      // File progress can arrive for every QUIC chunk. Keep the native message
      // prop tree stable during a Chat open and cap progress-driven remaps to
      // about six per second, while still publishing the latest transfer state.
      fileUiRefreshTimerRef.current = setTimeout(publish, 160 - elapsed);
    }
  }, []);

  useEffect(() => () => {
    if (fileUiRefreshTimerRef.current) clearTimeout(fileUiRefreshTimerRef.current);
  }, []);

  useEffect(() => {
    if (nativeSessionAllowed) return;
    const unsub = subscribeChatFileUi(requestFileUiRefresh);
    return unsub;
  }, [nativeSessionAllowed, requestFileUiRefresh]);

  useEffect(() => {
    if (nativeSessionAllowed) return;
    // Start poster work as soon as file URIs are available. The native row
    // already owns stable descriptor geometry, so publishing poster pixels
    // during the push does not remeasure the list; waiting until transitionEnd
    // made every first-open video visibly sit on a gray tile, then pop in.
    let cancelled = false;
    for (const row of messages) {
      const desc = parseChatFileDescriptor(row.plaintext);
      if (!desc || chatFileKind(desc.mime, desc.fileName) !== 'video') continue;
      const progress = getChatFileProgress(desc.fileId);
      const uri = progress?.previewUri ?? progress?.localUri;
      if (!uri || videoPosters.has(desc.fileId)) continue;
      void ensureVideoPoster({ fileId: desc.fileId, videoUri: uri }).then((poster) => {
        if (!poster || cancelled) return;
        setVideoPosters((previous) => {
          if (previous.get(desc.fileId) === poster) return previous;
          const next = new Map(previous);
          next.set(desc.fileId, poster);
          return next;
        });
      });
    }
    return () => {
      cancelled = true;
    };
  }, [fileUiRevision, messages, videoPosters, nativeWindow, nativeSessionAllowed]);

  const contact = useMemo(
    () => (peerIdentityId ? contacts.find((c) => c.identityId === peerIdentityId) : null),
    [contacts, peerIdentityId]
  );
  const contactPublicKey = contact?.publicKey;

  const friendsOk = kind !== 'p2p' || contact?.status === 'accepted';

  const groupIdFromConv = conversationId.startsWith('group:')
    ? conversationId.slice('group:'.length)
    : null;

  const resolvedGroup = useMemo(() => {
    if (group) return group;
    if (!groupIdFromConv) return null;
    return groups.find((g) => g.groupId === groupIdFromConv) ?? null;
  }, [group, groupIdFromConv, groups]);

  const title = useMemo(() => {
    if (kind === 'group' || groupIdFromConv) {
      return resolvedGroup?.groupName?.trim() || 'Group';
    }
    if (peerIdentityId) {
      return contact?.remark?.trim() || contact?.nickname?.trim() || peerIdentityId.slice(0, 10);
    }
    return routeTitle?.trim() || 'Chat';
  }, [
    contact?.nickname,
    contact?.remark,
    groupIdFromConv,
    kind,
    peerIdentityId,
    resolvedGroup?.groupName,
    routeTitle,
  ]);

  const senderNameById = useMemo(() => {
    // A native-owned Android session renders its sender labels from the
    // SQLite-backed native row model; walking the full RN contact/discovery
    // directory here only made AppProvider refreshes rerender the hidden host.
    if (nativeSessionAllowed) return new Map<string, string>();
    // Match production group-chat-body BUG-26 prefer() — roster / contact /
    // discovery nicknames beat identityId stubs.
    const labels = new Map<string, string>();
    const prefer = (id: string, candidate: string | null | undefined) => {
      const stub = id.slice(0, 8);
      const next = (candidate ?? '').trim();
      if (!next) return;
      const isStub = next === stub || next === id;
      const prev = labels.get(id);
      if (!prev) {
        labels.set(id, next);
        return;
      }
      const prevStub = prev === stub || prev === id;
      if (prevStub && !isStub) labels.set(id, next);
    };
    for (const mem of members) {
      prefer(mem.identityId, mem.nickname);
    }
    if (activeIdentity) prefer(activeIdentity.identityId, activeIdentity.nickname);
    for (const c of contacts) {
      prefer(c.identityId, c.remark || c.nickname);
    }
    for (const p of discoveredPeers) {
      prefer(p.identityId, p.nickname);
    }
    return labels;
  }, [activeIdentity, contacts, discoveredPeers, members, nativeSessionAllowed]);

  const isGroupThread = kind === 'group' || Boolean(groupIdFromConv);

  const memberCount = members.length > 0 ? members.length : initialMemberCount;
  const onlineCount = useMemo(() => {
    if (members.length === 0) return initialOnlineCount;
    const gid = resolvedGroup?.groupId ?? groupIdFromConv;
    if (!gid || members.length === 0) return 0;
    const selfId = activeIdentity?.identityId;
    let n = 0;
    for (const mem of members) {
      if (mem.identityId === selfId) {
        n += 1;
        continue;
      }
      if (isGroupMemberOnlineForGroup(gid, mem, discoveredPeers, contacts)) n += 1;
    }
    return n;
  }, [
    activeIdentity?.identityId,
    contacts,
    discoveredPeers,
    groupIdFromConv,
    members,
    resolvedGroup?.groupId,
    initialOnlineCount,
  ]);

  const publishGroupRoster = useCallback((groupId: string, roster: GroupMember[]) => {
    setMembers(roster);
    let nextOnlineCount = 0;
    const { selfIdentityId, discoveredPeers: currentPeers, contacts: currentContacts } =
      rosterContextRef.current;
    for (const member of roster) {
      if (
        member.identityId === selfIdentityId ||
        isGroupMemberOnlineForGroup(groupId, member, currentPeers, currentContacts)
      ) {
        nextOnlineCount += 1;
      }
    }
    patchChatSessionSnapshot(chatCacheKeyForGroup(groupId), {
      members: roster,
      memberTotal: roster.length,
      memberOnlineCount: nextOnlineCount,
    });
  }, []);

  // Opening a thread must be keyed only by its route. Provider refreshes and
  // navigation callback identities can change while the screen is mounted;
  // capture their latest implementations without restarting the open flow.
  const openEffectsRef = useRef({
    publishGroupRoster,
    refreshBadges,
    refreshConversations,
    requestFileUiRefresh,
    scheduleAfterEntry,
  });
  openEffectsRef.current = {
    publishGroupRoster,
    refreshBadges,
    refreshConversations,
    requestFileUiRefresh,
    scheduleAfterEntry,
  };

  const nativeMessages = useMemo(() => {
    if (nativeSessionAllowed) return [];
    if (!listReady && messages.length === 0) {
      return COLD_PLACEHOLDERS;
    }
    // Insert the unread separator so native paints a divider + parks the composer.
    const chrono = unreadAnchorId
      ? buildChronoChatList(messages, unreadAnchorId, {
          conversationId: isGroupThread ? null : conversationId,
          groupId: isGroupThread ? resolvedGroup?.groupId ?? groupIdFromConv : null,
        })
      : messages;
    const rows = toNativeMessages(
      chrono,
      isGroupThread,
      settledConversationId === conversationId,
      senderNameById,
      activeIdentity?.nickname,
      activeIdentity?.avatarId ?? DEFAULT_AVATAR_ID,
      activeIdentity?.identityId,
      videoPosters
    );
    const mediaRows = rows.filter((r) => r.kind === 'file');
    if (mediaRows.length > 0) {
      const withUri = mediaRows.filter((r) => Boolean(r.imageUri || r.fileUri || r.videoPosterUri));
      const contentScheme = mediaRows.filter((r) =>
        [r.imageUri, r.fileUri, r.videoPosterUri].some((u) => u?.startsWith('content://'))
      ).length;
      const fileScheme = mediaRows.filter((r) =>
        [r.imageUri, r.fileUri, r.videoPosterUri].some(
          (u) => Boolean(u) && (u!.startsWith('file:') || u!.startsWith('/'))
        )
      ).length;
      diag('lab/media', 'native-map', {
        n: mediaRows.length,
        withUri: withUri.length,
        missingUri: mediaRows.length - withUri.length,
        contentScheme,
        fileScheme,
        ready: nativeSurfaceReady,
        rev: fileUiRevision,
      });
    }
    if (isGroupThread) {
      const sample = rows.find((r) => !r.mine && r.kind === 'text');
      diag('lab/group', 'native-map', {
        n: rows.length,
        group: true,
        sampleSender: sample?.sender?.slice(0, 16) ?? null,
        sampleAvatar: sample?.showAvatar ?? null,
      });
    }
    return rows;
  }, [
    activeIdentity?.avatarId,
    activeIdentity?.nickname,
    conversationId,
    fileUiRevision,
    groupIdFromConv,
    isGroupThread,
    listReady,
    messages,
    nativeSurfaceReady,
    resolvedGroup?.groupId,
    senderNameById,
    settledConversationId,
    unreadAnchorId,
    videoPosters,
    nativeSessionAllowed,
  ]);

  const [openingNativeMessages] = useState(() => nativeMessages);
  const openingSettled = settledConversationId === conversationId;
  // Keep the first message snapshot immutable for the whole push. Cold opens
  // show a stable loading state while the rows are prepared, then publish them
  // after the route has settled.
  const useLiveOpeningState = openingSettled;
  const presentedNativeMessages = useLiveOpeningState ? nativeMessages : openingNativeMessages;
  const replyPreview = useMemo(
    () => replyPreviewLine(replyTo, activeIdentity?.identityId),
    [activeIdentity?.identityId, replyTo]
  );

  const nativeStatusText = useMemo(() => {
    if (error) return error;
    if (!listReady || messages.length > 0) return '';
    if (!friendsOk) return 'Not friends yet — add them to start chatting.';
    return 'Say hello';
  }, [error, friendsOk, listReady, messages.length]);
  const nativeSessionConfig = useMemo(() => {
    if (!nativeSessionAllowed) return null;
    return JSON.stringify({
      conversationId,
      targetMessageId: targetMessageId ?? null,
      // Android native sessions read persisted rows from the shared SQLite DB.
      // Text sends and attachment drafts commit there before returning, and
      // NativeChatChanges refreshes the RecyclerView after each commit. Sending
      // a second RN optimistic copy caused duplicate row reconciliation.
      // Native SQLite owns the authoritative unread count and derives its
      // initial message window from that count; RN must not seed either value
      // from a stale Chats row or warm-open cache.
    });
  }, [
    conversationId,
    nativeSessionAllowed,
    targetMessageId,
  ]);
  const reload = useCallback(
    async (reason: 'open' | 'inbox') => {
      if (nativeWindowOwnsSession) {
        // The NativeChatRuntime has already loaded the scoped conversation,
        // header, unread anchor and message window from SQLite. The hidden RN
        // host must not issue its compatibility reload or schedule duplicate
        // read/badge work for the same visible session.
        diag('chat/host', 'native-runtime-owns-open', {
          conversationId: shortId(conversationId),
          reason,
        });
        return;
      }
      const loadStartedAt = Date.now();
      diag('chat/host', 'db-load-start', {
        conversationId: shortId(conversationId),
        reason,
        hosted,
        initialMessages: messages.length,
        initialReady: listReady,
        transitionSettled: transitionSettledRef.current,
      });
      // Native Android Chat already validates identity scope and loads its
      // opening history from SQLite. Derive the routing metadata from the
      // canonical conversation ID instead of repeating a conversation-row
      // bridge read in the hidden RN controller.
      const routeGroupId = conversationId.startsWith('group:')
        ? conversationId.slice('group:'.length)
        : null;
      const routePeerId = routeGroupId ? null : conversationId.replace(/^p2p:/, '')
        .split(':').find((id) => id && id !== activeIdentity?.identityId) ?? null;
      let conv = nativeSessionAllowed
        ? {
            conversationId,
            peerIdentityId: routePeerId,
            groupId: routeGroupId,
            kind: routeGroupId ? 'group' as const : 'p2p' as const,
            updatedAt: 0,
            lastMessagePreview: null,
            unreadCount: initialOpen.unreadCount,
          }
        : await repo.getConversation(db, conversationId);
      // Deleting a group thread from Chats intentionally removes its
      // conversations row as well as the local history. The group itself still
      // exists and remains reachable from Groups, so treat that route as a
      // valid empty thread instead of "Conversation not found". Sending the
      // next message will recreate the Chats row via the normal send service.
      if (!conv && conversationId.startsWith('group:')) {
        const groupId = conversationId.slice('group:'.length);
        const group = groups.find((item) => item.groupId === groupId) ??
          (await repo.getGroup(db, groupId));
        if (group) {
          conv = {
            conversationId,
            peerIdentityId: null,
            groupId,
            kind: 'group',
            updatedAt: group.joinedAt,
            lastMessagePreview: null,
            unreadCount: 0,
          } satisfies Conversation;
        }
      }
      if (!conv) {
        diag('chat/host', 'db-conversation-missing', {
          conversationId: shortId(conversationId),
          reason,
          elapsedMs: Date.now() - loadStartedAt,
        });
        setError(conversationId.startsWith('group:') ? 'Group not found' : 'Conversation not found');
        setListReady(true);
        if (reason === 'open') {
          openMediaReadyRef.current?.resolve();
        }
        return;
      }

      if (nativeSessionAllowed) {
        // Android's native session owns the message window, media hydrate and
        // group header summary. Keep only route metadata for business actions.
        setKind(conv.kind);
        setPeerIdentityId(conv.peerIdentityId ?? null);
        const metadataGroup = conv.groupId ? groupsRef.current.find((item) => item.groupId === conv.groupId)
          ?? await repo.getGroup(db, conv.groupId) : null;
        setGroup(metadataGroup);
        setError(conv.kind === 'group' && !metadataGroup ? 'Group not found' : null);
        setListReady(true);
        hydratedRef.current = true;
        openMediaReadyRef.current?.resolve();
        if (reason === 'open') {
          setUnreadChipCount(conv.unreadCount ?? initialOpen.unreadCount);
          postTransitionTaskRef.current?.();
          postTransitionTaskRef.current = scheduleAfterEntry(() => {
            postTransitionTaskRef.current = null;
            // The native window host owns its read-state completion; regular
            // Android Chat commits read state from its native initial-layout
            // event as well. Refresh provider badges here, without a second
            // JS SQLite write to the same conversation row.
            void (async () => {
              await Promise.all([refreshBadges(), refreshConversations()]);
            })().catch(() => undefined);
          });
        }
        return;
      }

      let rows: Message[] = [];
      let openedTargetId: string | null = null;
      const openWindowSize = resolveChatOpenWindowSize(conv.unreadCount ?? 0);
      if (conv.kind === 'group' && conv.groupId) {
        const g =
          groupsRef.current.find((x) => x.groupId === conv.groupId) ??
          (await repo.getGroup(db, conv.groupId));
        if (!g) {
          setError('Group not found');
          setListReady(true);
          if (reason === 'open') {
            openMediaReadyRef.current?.resolve();
          }
          return;
        }
        setKind('group');
        setGroup(g);
        setPeerIdentityId(null);
        // Roster is not part of the message first-paint path. Fetch it after
        // the entry transition so SQLite work cannot leave the chat blank.
        scheduleAfterEntry(() => {
          void repo.listGroupMembers(db, conv!.groupId!).then((roster) => {
            publishGroupRoster(conv!.groupId!, roster);
          }).catch((e) => {
            diag('chat/open', 'roster-load-error', {
              groupId: shortId(conv!.groupId!),
              error: e instanceof Error ? e.message : String(e),
            });
          });
        });
        const target =
          reason === 'open' && targetMessageId
            ? await repo.getMessage(db, targetMessageId)
            : null;
        if (target?.groupId === conv.groupId) {
          const [before, after] = await Promise.all([
            repo.listMessagesBeforeForGroup(db, conv.groupId, target.orderId, CHAT_OPEN_WINDOW),
            repo.listMessagesAfterForGroup(db, conv.groupId, target.orderId, CHAT_OPEN_WINDOW),
          ]);
          rows = [...before, target, ...after];
          openedTargetId = target.messageId;
        } else {
          rows = await repo.listRecentMessagesForGroup(db, conv.groupId, openWindowSize);
        }
      } else if (conv.kind === 'p2p' && conv.peerIdentityId) {
        setKind('p2p');
        setPeerIdentityId(conv.peerIdentityId);
        setGroup(null);
        setMembers([]);
        const target =
          reason === 'open' && targetMessageId
            ? await repo.getMessage(db, targetMessageId)
            : null;
        if (target?.conversationId === conversationId) {
          const [before, after] = await Promise.all([
            repo.listMessagesBeforeForConversation(
              db,
              conversationId,
              target.orderId,
              CHAT_OPEN_WINDOW
            ),
            repo.listMessagesAfterForConversation(
              db,
              conversationId,
              target.orderId,
              CHAT_OPEN_WINDOW
            ),
          ]);
          rows = [...before, target, ...after];
          openedTargetId = target.messageId;
        } else {
          rows = await repo.listRecentMessagesForConversation(db, conversationId, openWindowSize);
        }
      } else {
        setError('Unsupported conversation');
        setListReady(true);
        if (reason === 'open') {
          openMediaReadyRef.current?.resolve();
        }
        return;
      }

      setError(null);
      diag('chat/host', 'db-load-result', {
        conversationId: shortId(conversationId),
        reason,
        kind: conv.kind,
        unreadCount: conv.unreadCount ?? 0,
        rows: rows.length,
        files: rows.filter((row) => row.messageType === 'file').length,
        elapsedMs: Date.now() - loadStartedAt,
        transitionSettled: transitionSettledRef.current,
      });
      if (reason === 'open') markNativeChatOpen(conversationId, 'database-ready');
      const fileMessageIds = rows
        .filter((row) => row.messageType === 'file')
        .map((row) => row.messageId);
      setMessages((prev) => {
        const tombstoned = deletedIdsRef.current;
        const persisted = rows.filter(
          (m) =>
            !tombstoned.has(m.messageId) &&
            !tombstoned.has(m.uiRowKey ?? m.messageId)
        );
        const filtered = mergePersistedWithOptimistic(prev, persisted);
        if (reason === 'open' && messageSyncToken(prev) === messageSyncToken(filtered)) {
          // The warm window already matches the database's opening window.
          // Avoid re-sending the same native prop tree during the push animation.
          return prev;
        }
        if (
          reason === 'open' &&
          !transitionSettledRef.current &&
          isPreparedChatsEntry &&
          messageSyncToken(prev) !== messageSyncToken(filtered)
        ) {
          diag('chat/host', 'db-messages-held-for-transition', {
            conversationId: shortId(conversationId),
            previousRows: prev.length,
            loadedRows: filtered.length,
            transitionSettled: transitionSettledRef.current,
            hosted,
          });
          // Keep the warm paint stable through the transition; apply DB hydrate after
          // transitionEnd (agent.59 open-jitter).
          pendingOpenMessagesRef.current = filtered;
          return prev;
        }
        diag('chat/host', 'db-messages-committed', {
          conversationId: shortId(conversationId),
          previousRows: prev.length,
          committedRows: filtered.length,
          reason,
          transitionSettled: transitionSettledRef.current,
        });
        if (reason === 'inbox') {
          armNewChatMessages(prev, filtered);
        } else {
          markChatMessagesSeen(filtered.map((m) => m.uiRowKey ?? m.messageId));
        }
        return filtered;
      });
      oldestOrderIdRef.current = rows[0]?.orderId ?? null;
      hasMoreOlderRef.current = rows.length >= openWindowSize;
      lastSyncTokenRef.current = messageSyncToken(rows);
      setListReady(true);
      hydratedRef.current = true;
      // Once the DB window is committed, the route is usable. Media URI
      // hydration and native image decode update the existing cells later;
      // neither should delay message paint or the push transition.
      if (reason === 'open') {
        openMediaReadyRef.current?.resolve();
      }
      void (async () => {
        await hydrateChatFileProgress(db, fileMessageIds);
        if (reason === 'open') await warmInlineMedia(db, rows);
        requestFileUiRefresh();
        if (reason === 'open') {
          const sample = fileMessageIds.slice(0, 8).map((id) => {
            const row = rows.find((m) => m.messageId === id);
            const desc = row ? parseChatFileDescriptor(row.plaintext) : null;
            const uri = desc ? getChatFileProgress(desc.fileId)?.localUri ?? null : null;
            return {
              id: id.slice(0, 8),
              scheme: uri?.startsWith('content:')
                ? 'content'
                : uri?.startsWith('file:') || uri?.startsWith('/')
                  ? 'file'
                  : uri
                    ? 'other'
                    : 'missing',
            };
          });
          diag('lab/media', 'open-hydrate', { n: fileMessageIds.length, sample });
        }
      })().catch((e) => {
        diag('lab/media', 'open-hydrate-error', {
          error: e instanceof Error ? e.message : String(e),
        });
      });

      // A search result is a historical window, not the normal opening tail.
      // Caching it here would flash old messages on the next Chats -> Chat push.
      if (!openedTargetId) {
        writeChatSessionSnapshot(labSessionKey(conversationId), {
          messages: rows,
          unreadCount: conv.unreadCount ?? 0,
          warmedAt: Date.now(),
          partial: true,
        });
      }

      if (reason === 'open') {
        // Capture unread + first-paint scroll target BEFORE clearing the badge,
        // so the divider / chip / anchor mirror production (agent.33 §2).
        const unread = conv.unreadCount ?? 0;
        const openState = openedTargetId
          ? {
              unreadAnchorId: null,
              unreadCount: 0,
              scrollTarget: {
                id: openedTargetId,
                align: 'quote' as const,
                alignTop: false,
              },
            }
          : openScrollState(rows, unread);
        if (!transitionSettledRef.current && isPreparedChatsEntry) {
          pendingOpenScrollRef.current = openState;
        } else {
          setUnreadAnchorId(openState.unreadAnchorId);
          setUnreadChipCount(openState.unreadCount);
          setScrollTarget(openState.scrollTarget);
        }
        // Clearing unread mutates the still-visible Chats row and its badge. On
        // Android that repaint can land in the last push-transition frame and
        // look like the outgoing page's right edge rebounds. Keep the native
        // thread data load concurrent with the slide, but defer list mutations
        // and any open hydrate that differs from the warm window.
        postTransitionTaskRef.current?.();
        postTransitionTaskRef.current = scheduleAfterEntry(() => {
          postTransitionTaskRef.current = null;
          void (async () => {
            await repo.clearUnread(db, conversationId).catch(() => undefined);
            await Promise.all([refreshBadges(), refreshConversations()]);
          })();
        });
      }
    },
    [
      activeIdentity?.identityId,
      conversationId,
      db,
      hosted,
      refreshBadges,
      refreshConversations,
      requestFileUiRefresh,
      scheduleAfterEntry,
      publishGroupRoster,
      isPreparedChatsEntry,
      targetMessageId,
      nativeWindow,
      nativeSessionAllowed,
      nativeWindowOwnsSession,
      initialOpen.unreadCount,
    ]
  );
  const reloadRef = useRef(reload);
  reloadRef.current = reload;

  useEffect(() => {
    markNativeChatOpen(conversationId, 'react-mounted');
    markChatOpenPerf('react-mounted');
    if (nativeWindowOwnsSession) {
      // NativeChatRuntime has already opened and hydrated the visible session.
      // Do not run the compatibility host's warm-cache, roster, composer,
      // unread and media setup on the normal Android path. If native opening
      // reports a recoverable failure, nativeSessionAllowed changes and this
      // effect runs the full standalone fallback below.
      diag('chat/host', 'native-runtime-session-attached', {
        conversationId: shortId(conversationId),
        targetMessage: Boolean(targetMessageId),
      });
      return () => {
        postTransitionTaskRef.current?.();
        postTransitionTaskRef.current = null;
        pendingOpenScrollRef.current = null;
      };
    }
    const warmOpen = readWarmOpenState(conversationId, targetMessageId, nativeSessionAllowed);
    diag('chat/host', 'thread-mounted', {
      conversationId: shortId(conversationId),
      hosted,
      targetMessage: Boolean(targetMessageId),
      warmRows: warmOpen.messages.length,
      warmReady: warmOpen.ready,
      warmUnread: warmOpen.unreadCount,
      warmUnreadAnchor: shortId(warmOpen.unreadAnchorId),
      warmMembers: warmOpen.members.length,
    });
    const warmGroupId = conversationId.startsWith('group:')
      ? conversationId.slice('group:'.length)
      : null;
    const warmGroup = warmGroupId
      ? groupsRef.current.find((item) => item.groupId === warmGroupId) ?? null
      : null;
    hydratedRef.current = false;
    deletedIdsRef.current.clear();
    transitionSettledRef.current = false;
    pendingOpenMessagesRef.current = null;
    pendingOpenScrollRef.current = null;
    // Keep native mounted across conversation switches — warm messages are
    // seeded below before paint. (agent.68 §1)
    setNativeSurfaceReady(true);
    resetChatMessageEnterSession();
    let resolveOpenMedia = () => {};
    const openMediaPromise = new Promise<void>((resolve) => {
      resolveOpenMedia = resolve;
    });
    openMediaReadyRef.current = { promise: openMediaPromise, resolve: resolveOpenMedia };
    // The native Android session reads and positions its SQLite opening window
    // itself. Do not copy the same cached history through this hidden RN host.
    const warm = nativeSessionAllowed ? [] : warmOpen.messages;
    markChatMessagesSeen(warm.map((m) => m.uiRowKey ?? m.messageId));
    setMessages(warm);
    setListReady(warmOpen.ready);
    setKind(conversationId.startsWith('group:') ? 'group' : null);
    setPeerIdentityId(null);
    setGroup(warmGroup);
    setMembers(warmOpen.members);
    setError(null);
    setReplyTo(null);
    setComposerSeed('');
    setMenuOpen(false);
    setUnreadAnchorId(warmOpen.unreadAnchorId);
    setUnreadChipCount(warmOpen.unreadCount);
    setScrollTarget(warmOpen.scrollTarget);
    oldestOrderIdRef.current = warm[0]?.orderId ?? null;
    hasMoreOlderRef.current = true;
    olderPageCacheRef.current = null;
    lastSyncTokenRef.current = '';

    const warmFileIds = warm
      .filter((row) => row.messageType === 'file')
      .map((row) => row.messageId);
    const warmHydrate =
      warmFileIds.length > 0
        ? hydrateChatFileProgress(db, warmFileIds).then(() => {
            openEffectsRef.current.requestFileUiRefresh();
          })
        : Promise.resolve();

    // Warm the file cache concurrently. The opening snapshot only accepts
    // image URI updates; message order and measured geometry stay unchanged.
    void warmHydrate;
    const hydrateMedia = openEffectsRef.current.scheduleAfterEntry(() => {
      void (async () => {
        await warmHydrate;
        // File:// URIs may land after first paint — bump revision, do not remount.
        await Promise.race([
          openMediaPromise,
          new Promise<void>((resolve) => setTimeout(resolve, 400)),
        ]);
        openEffectsRef.current.requestFileUiRefresh();
        diag('lab/media', 'native-hydrate', {
          warmFiles: warmFileIds.length,
        });
      })();
    });

    let cancelled = false;
    if (!nativeSessionAllowed && warmOpen.ready && warmGroup && warmGroupId && !targetMessageId) {
      // Chats already prepared the recent message window. Paint it as-is and
      // do not issue a second conversation + message query during navigation.
      hydratedRef.current = true;
      lastSyncTokenRef.current = messageSyncToken(warm);
      hasMoreOlderRef.current = warm.length >= CHAT_OPEN_WINDOW;
      openMediaReadyRef.current?.resolve();
      diag('chat/open', 'warm-snapshot-used', {
        conversationId: shortId(conversationId),
        messages: warm.length,
      });
      openEffectsRef.current.scheduleAfterEntry(() => {
        if (cancelled) return;
        void repo.listGroupMembers(db, warmGroupId).then((roster) => {
          openEffectsRef.current.publishGroupRoster(warmGroupId, roster);
        }).catch((e) => {
          diag('chat/open', 'roster-load-error', {
            groupId: shortId(warmGroupId),
            error: e instanceof Error ? e.message : String(e),
          });
        });
        void (async () => {
          await repo.clearUnread(db, conversationId).catch(() => undefined);
          await Promise.all([
            openEffectsRef.current.refreshBadges(),
            openEffectsRef.current.refreshConversations(),
          ]);
        })();
      });
    } else {
      void reloadRef.current('open').catch((e) => {
        setError(e instanceof Error ? e.message : String(e));
        setListReady(true);
        openMediaReadyRef.current?.resolve();
      });
    }
    return () => {
      cancelled = true;
      hydrateMedia();
      openMediaReadyRef.current?.resolve();
      postTransitionTaskRef.current?.();
      postTransitionTaskRef.current = null;
      pendingOpenScrollRef.current = null;
    };
  }, [conversationId, db, targetMessageId, nativeWindow, nativeSessionAllowed, nativeWindowOwnsSession]);

  useEffect(() => {
    if (nativeSessionAllowed) return;
    if (!hydratedRef.current) return;
    inboxCheckPendingRef.current = true;
    if (inboxCheckRunningRef.current) return;
    inboxCheckRunningRef.current = true;
    void (async () => {
      try {
        while (inboxCheckPendingRef.current) {
          inboxCheckPendingRef.current = false;
          const groupId = conversationId.startsWith('group:')
            ? conversationId.slice('group:'.length)
            : null;
          const token = groupId
            ? await repo.getRecentMessageSyncTokenForGroup(db, groupId, CHAT_OPEN_WINDOW)
            : await repo.getRecentMessageSyncTokenForConversation(
                db,
                conversationId,
                CHAT_OPEN_WINDOW
              );
          if (token !== lastSyncTokenRef.current) {
            await reloadRef.current('inbox');
          }
        }
      } catch {
        // A future inbox tick retries the lightweight freshness probe.
      } finally {
        inboxCheckRunningRef.current = false;
      }
    })();
  }, [conversationId, db, inboxRevision, nativeWindow, nativeSessionAllowed]);

  const fetchOlderPage = useCallback(
    async (before: string): Promise<Message[]> => {
      const resolvedGroupId =
        kind === 'group' || conversationId.startsWith('group:')
          ? (group?.groupId ?? conversationId.slice('group:'.length))
          : null;
      return resolvedGroupId
        ? repo.listMessagesBeforeForGroup(db, resolvedGroupId, before, NATIVE_HISTORY_PAGE_SIZE)
        : repo.listMessagesBeforeForConversation(
            db,
            conversationId,
            before,
            NATIVE_HISTORY_PAGE_SIZE
          );
    },
    [conversationId, db, group?.groupId, kind]
  );

  const prefetchOlderPage = useCallback(async () => {
    if (!hasMoreOlderRef.current) return;
    const before = oldestOrderIdRef.current;
    if (!before || olderPageCacheRef.current?.before === before) return;
    const startedAt = Date.now();
    const rows = await fetchOlderPage(before);
    // Do not let a late query from the previous page/conversation replace the
    // page immediately preceding the currently displayed oldest row.
    if (oldestOrderIdRef.current === before) {
      olderPageCacheRef.current = { before, rows };
      diag('lab/history', 'prefetch-ready', { n: rows.length, ms: Date.now() - startedAt });
    }
  }, [fetchOlderPage]);

  const loadOlderMessages = useCallback(async () => {
    if (loadingOlderRef.current || !hasMoreOlderRef.current) return;
    const before = oldestOrderIdRef.current;
    if (!before) return;
    loadingOlderRef.current = true;
    setLoadingOlder(true);
    const startedAt = Date.now();
    try {
      const cached = olderPageCacheRef.current;
      const older = cached?.before === before ? cached.rows : await fetchOlderPage(before);
      if (cached?.before === before) olderPageCacheRef.current = null;
      if (older.length < NATIVE_HISTORY_PAGE_SIZE) hasMoreOlderRef.current = false;
      if (older.length === 0) return;

      // Commit stable message geometry as soon as SQLite returns. File state
      // and group receipt counts are visual enrichment and must not hold the
      // user's drag at the page boundary.
      oldestOrderIdRef.current = older[0]!.orderId;
      setMessages((prev) => {
        const seen = new Set(prev.map((m) => m.messageId));
        const fresh = older.filter((m) => !seen.has(m.messageId));
        return fresh.length === 0 ? prev : [...fresh, ...prev];
      });

      const fileMessageIds = older
        .filter((row) => row.messageType === 'file')
        .map((row) => row.messageId);
      if (fileMessageIds.length > 0) {
        void hydrateChatFileProgress(db, fileMessageIds)
          .then(() => setFileUiRevision((revision) => revision + 1))
          .catch(() => undefined);
      }
      void prefetchOlderPage().catch(() => undefined);
      diag('lab/history', 'page-committed', {
        cached: cached?.before === before,
        n: older.length,
        ms: Date.now() - startedAt,
      });
    } finally {
      loadingOlderRef.current = false;
      setLoadingOlder(false);
    }
  }, [db, fetchOlderPage, kind, prefetchOlderPage]);

  useEffect(() => {
    if (nativeSessionAllowed) return;
    if (!listReady || !oldestOrderIdRef.current || !hasMoreOlderRef.current) return;
    // Warm the next page without changing the visible 12-row snapshot. The
    // previous eager prepend (12 -> 84 rows just after push) could replace the
    // image/scroll anchor the user was looking at before they touched the list.
    // A physical upward gesture consumes this cached page in onStartReached.
    return scheduleAfterEntry(() => {
      void prefetchOlderPage().catch(() => undefined);
    });
  }, [conversationId, listReady, prefetchOlderPage, scheduleAfterEntry, nativeWindow, nativeSessionAllowed]);

  useEffect(() => {
    if (!transitionActive) return;
    let finished = false;
    const finish = () => {
      if (finished) return;
      finished = true;
      transitionSettledRef.current = true;
      // The RN fallback needs a settled revision to publish media updates.
      // Android's native session reads file rows directly from SQLite, so this
      // hidden controller should not rerender for the same progress updates.
      if (!nativeSessionAllowed) setFileUiRevision((revision) => revision + 1);
      const pending = pendingOpenMessagesRef.current;
      pendingOpenMessagesRef.current = null;
      diag('chat/host', 'transition-settled', {
        conversationId: shortId(conversationId),
        hosted,
        pendingRows: pending?.length ?? 0,
        pendingScroll: Boolean(pendingOpenScrollRef.current),
        queuedTasks: afterEntryTasksRef.current.size,
      });
      if (pending) {
        markChatMessagesSeen(pending.map((m) => m.uiRowKey ?? m.messageId));
        setMessages(pending);
        setListReady(true);
      }
      const pendingScroll = pendingOpenScrollRef.current;
      pendingOpenScrollRef.current = null;
      if (pendingScroll) {
        setUnreadAnchorId(pendingScroll.unreadAnchorId);
        setUnreadChipCount(pendingScroll.unreadCount);
        setScrollTarget(pendingScroll.scrollTarget);
      }
      setSettledConversationId(conversationId);
      markNativeChatOpen(conversationId, 'transition-end');
      const queuedTasks = [...afterEntryTasksRef.current];
      afterEntryTasksRef.current.clear();
      for (const task of queuedTasks) task();
    };
    finishNavigationTransitionRef.current = finish;
    const onNativeTransitionEnd = () => {
      diag('chat/host', 'transition-finish-callback', {
        conversationId: shortId(conversationId),
        hosted,
        transitionSettled: transitionSettledRef.current,
        pendingRows: pendingOpenMessagesRef.current?.length ?? 0,
        queuedTasks: afterEntryTasksRef.current.size,
      });
      finish();
    };
    const unsubscribe = hosted
      ? subscribeNativeChatHost(() => {
          const host = getNativeChatHostState();
          if (host.target?.conversationId !== conversationId || host.phase !== 'open') return;
          markChatOpenPerf('native-host-transition-end');
          onNativeTransitionEnd();
        })
      : navigation?.addListener('transitionEnd' as never, ((event: {
          data?: { closing?: boolean };
        }) => {
          if (event.data?.closing) return;
          markChatOpenPerf('navigation-transition-end-handler');
          onNativeTransitionEnd();
        }) as never) ?? (() => undefined);
    if (hosted) {
      const host = getNativeChatHostState();
      if (host.target?.conversationId === conversationId && host.phase === 'open') finish();
    }
    const fallback = finished ? null : setTimeout(onNativeTransitionEnd, CHAT_TRANSITION_FALLBACK_MS);
    diag('chat/host', 'transition-listener-ready', {
      conversationId: shortId(conversationId),
      hosted,
      hostPhase: hosted ? getNativeChatHostState().phase : 'route',
      fallbackMs: CHAT_TRANSITION_FALLBACK_MS,
    });
    return () => {
      finished = true;
      finishNavigationTransitionRef.current = () => undefined;
      afterEntryTasksRef.current.clear();
      if (fallback) clearTimeout(fallback);
      unsubscribe();
    };
  }, [conversationId, hosted, isPreparedChatsEntry, navigation, nativeSessionAllowed, transitionActive]);

  const deleteMessage = useCallback(
    async (messageId: string) => {
      deletedIdsRef.current.add(messageId);
      // Optimistic: drop from UI immediately (match messageId or uiRowKey).
      setMessages((prev) => {
        const drop = prev.filter(
          (m) => m.messageId !== messageId && (m.uiRowKey ?? m.messageId) !== messageId
        );
        for (const m of prev) {
          if (m.messageId === messageId || (m.uiRowKey ?? m.messageId) === messageId) {
            deletedIdsRef.current.add(m.messageId);
            deletedIdsRef.current.add(m.uiRowKey ?? m.messageId);
          }
        }
        return drop;
      });
      await repo.deleteMessage(db, messageId).catch(() => undefined);
      await refreshBadges();
    },
    [db, refreshBadges]
  );

  const senderLabelFor = useCallback(
    (m: Message) => {
      if (m.isOutgoing) return activeIdentity?.nickname ?? 'You';
      if (isGroupThread) {
        return senderNameById.get(m.senderIdentityId) ?? m.senderIdentityId.slice(0, 8);
      }
      return contact?.remark || contact?.nickname || m.senderIdentityId.slice(0, 8);
    },
    [activeIdentity?.nickname, contact?.nickname, contact?.remark, isGroupThread, senderNameById]
  );

  const bumpComposerFocus = useCallback(() => {
    setFocusNonce((n) => n + 1);
  }, []);

  const onReplyMessage = useCallback(
    (m: Message) => {
      const ref = buildReplyRef(m, senderLabelFor(m), activeIdentity?.nickname);
      diag('lab/menu', 'reply', {
        id: m.messageId.slice(0, 8),
        ok: Boolean(ref),
        preview: ref?.preview?.slice(0, 24) ?? null,
      });
      if (!ref) return;
      setReplyTo(ref);
      // Keep IME state unchanged (agent.33(5)) — native reply strip via replyPreview.
    },
    [activeIdentity?.nickname, senderLabelFor]
  );

  const shareMessage = useCallback((m: Message) => {
    const text = displayTextFromPlaintext(m.plaintext);
    const desc = parseChatFileDescriptor(m.plaintext);
    if (desc) {
      const progress = getChatFileProgress(desc.fileId);
      const uri = progress?.localUri ?? progress?.previewUri ?? null;
      if (!uri) {
        Alert.alert('Not ready', 'This attachment is not stored on this device yet.');
        return;
      }
      void shareLocalFile(uri, desc.fileName).catch((error) => {
        Alert.alert('Share failed', error instanceof Error ? error.message : 'Unknown error');
      });
      return;
    }
    if (text) {
      void Share.share({ message: text }).catch((error) => {
        Alert.alert('Share failed', error instanceof Error ? error.message : 'Unknown error');
      });
    }
  }, []);

  const forwardMessage = useCallback((m: Message) => {
    const text = displayTextFromPlaintext(m.plaintext);
    const desc = parseChatFileDescriptor(m.plaintext);
    if (desc) {
      const progress = getChatFileProgress(desc.fileId);
      const uri = progress?.localUri ?? progress?.previewUri ?? null;
      if (!uri) {
        Alert.alert('Not ready', 'This attachment is not stored on this device yet.');
        return;
      }
      const token = stageProfileForwardBatch([{ uri, name: desc.fileName, mime: desc.mime }]);
      router.push({ pathname: '/share-targets', params: { attachmentBatch: token, title: `Forward ${desc.fileName}` } } as never);
      return;
    }
    if (text) {
      router.push({ pathname: '/share-targets', params: { content: text, title: 'Forward message' } } as never);
    }
  }, []);

  const openMessageActions = useCallback(
    (
      m: Message,
      anchor?: { x: number; y: number; width: number; height: number } | null
    ) => {
      if (m.messageType === 'system') return;
      const displayText = displayTextFromPlaintext(m.plaintext);
      const canForward = displayText.length > 0 || Boolean(parseChatFileDescriptor(m.plaintext));
      const actions: ChatMenuAction[] = [
        {
          key: 'reply',
          label: 'Reply',
          Icon: ReplyIcon,
          onPress: () => onReplyMessage(m),
        },
        {
          key: 'copy',
          label: 'Copy',
          Icon: CopyIcon,
          onPress: () => {
            if (displayText) void Clipboard.setStringAsync(displayText);
          },
        },
        {
          key: 'delete',
          label: 'Delete',
          Icon: DeleteIcon,
          destructive: true,
          onPress: () => {
            Alert.alert('Delete message?', 'Removes this message on this device only.', [
              { text: 'Cancel', style: 'cancel' },
              {
                text: 'Delete',
                style: 'destructive',
                onPress: () => {
                  void deleteMessage(m.messageId);
                },
              },
            ]);
          },
        },
      ];
      if (canForward) {
        actions.push({
          key: 'forward',
          label: 'Forward',
          Icon: ForwardIcon,
          onPress: () => forwardMessage(m),
        });
      }
      actions.push({
        key: 'share',
        label: 'Share',
        Icon: ShareIcon,
        onPress: () => shareMessage(m),
      });
      const { width, height } = Dimensions.get('window');
      const safeAnchor =
        anchor && anchor.width > 0 && anchor.height > 0
          ? anchor
          : {
              x: width * 0.25,
              y: height * 0.45,
              width: width * 0.5,
              height: 48,
            };
      presentChatMessageMenu({
        anchor: safeAnchor,
        actions,
        preserveIme: true,
        onClose: () => dismissChatMessageMenu(),
      });
      diag('lab/menu', 'present', {
        id: m.messageId.slice(0, 8),
        n: actions.length,
      });
    },
    [deleteMessage, forwardMessage, onReplyMessage, shareMessage]
  );

  const canSend =
    !error &&
    friendsOk &&
    ((kind === 'p2p' && Boolean(peerIdentityId)) ||
      (Boolean(groupIdFromConv) && Boolean(resolvedGroup)) ||
      (kind === 'group' && Boolean(resolvedGroup)));

  const onSendText = useCallback(
    async (text: string) => {
      if (!activeIdentity || !instance || !canSend) {
        if (!friendsOk && kind === 'p2p') {
          Alert.alert('Not friends', 'Add this contact before sending private messages.');
        }
        return;
      }
      const trimmed = text.trim();
      if (!trimmed) return;
      const quoted = replyTo;
      setReplyTo(null);
      setComposerSeed('');
      setUnreadChipCount(0);
      const encoded = quoted ? encodeReplyText(trimmed, quoted) : trimmed;
      const pendingId = `pending-${Date.now()}-${Math.random().toString(36).slice(2, 9)}`;
      // Correlate the one-shot native tail pin with this exact optimistic row;
      // otherwise cold placeholder/status updates can consume it first.
      if (!nativeSessionAllowed) {
        setPinMessageId(pendingId);
        setPinNonce((n) => n + 1);
      }

      try {
        // Keep the legacy one-time SecureStore ratchet adoption path active
        // only for the exceptional RN fallback: the normal Android open path
        // adopts it in NativeChatSessionStore before enabling native sending.
        if (nativeSessionAllowed && Platform.OS === 'android' && kind === 'p2p' && peerIdentityId) {
          const nativeMessageId = await sendP2pTextFromNativeSession({
            db,
            selfIdentityId: activeIdentity.identityId,
            conversationId,
            plaintext: trimmed,
            replyTo: quoted,
          });
          if (nativeMessageId) return;
        }
        if (nativeSessionAllowed && Platform.OS === 'android' && (kind === 'group' || conversationId.startsWith('group:')) && resolvedGroup) {
          const nativeMessageId = await sendGroupTextFromNativeSession({ conversationId, plaintext: trimmed, replyTo: quoted });
          if (nativeMessageId) return;
        }
        if ((kind === 'group' || conversationId.startsWith('group:')) && resolvedGroup) {
          if (!nativeSessionAllowed) {
            // Fallback list path paints an optimistic row. The native Chat
            // RecyclerView paints its SQLite commit through NativeChatChanges.
            const optimistic = {
              ...createOptimisticTextMessage({
                messageId: pendingId,
                conversationId: null,
                groupId: resolvedGroup.groupId,
                selfIdentityId: activeIdentity.identityId,
                selfInstallationId: instance.installationId,
                text: encoded,
              }),
              deliveryStatus: 'pending' as const,
            };
            setMessages((prev) => [...prev, optimistic]);
          }
          if (!useNative) {
            requestAnimationFrame(() => listRef.current?.scrollToEnd({ animated: true }));
          }
          const sent = await sendGroupText({
            discoveryOn: lanPresenceActive,
            db,
            group: resolvedGroup,
            selfIdentityId: activeIdentity.identityId,
            selfInstallationId: instance.installationId,
            currentIp: instance.currentIp,
            text: encoded,
            discoveredPeers,
            contacts,
          });
          if (!nativeSessionAllowed) syncOutgoingMessageToWarmSnapshot(conversationId, sent, pendingId);
          if (nativeWindowOwnsSession) {
            setPinMessageId(sent.messageId);
            setPinNonce((n) => n + 1);
          }
          // Do NOT re-arm enter on pending→sent — same uiRowKey already played.
          if (!nativeSessionAllowed) setMessages((prev) => replacePendingOutgoing(prev, sent, pendingId));
        } else if (kind === 'p2p' && peerIdentityId) {
          if (!nativeWindowOwnsSession) {
            const peerOnline = isPeerOnline(peerIdentityId, discoveredPeers, contactPublicKey);
            const optimistic = createOptimisticTextMessage({
              messageId: pendingId,
              conversationId,
              groupId: null,
              selfIdentityId: activeIdentity.identityId,
              selfInstallationId: instance.installationId,
              text: encoded,
            });
            // Preserve online state while the fallback RN row waits for its
            // persisted delivery status.
            if (peerOnline) optimistic.deliveryStatus = 'delivering';
            setMessages((prev) => [...prev, optimistic]);
          }
          if (!useNative) {
            requestAnimationFrame(() => listRef.current?.scrollToEnd({ animated: true }));
          }
          if (nativeSessionAllowed && Platform.OS === 'android') {
            await import('@/services/p2p-session').then(({ ensureP2pSession }) => ensureP2pSession({
              db,
              selfIdentityId: activeIdentity.identityId,
              peerIdentityId,
            }));
          }
          const sent = await sendTextMessage({
            db,
            selfIdentityId: activeIdentity.identityId,
            selfInstallationId: instance.installationId,
            peerIdentityId,
            text: encoded,
            discoveredPeers,
            peerPublicKey: contactPublicKey,
            onTransportStatus: nativeSessionAllowed ? undefined : (messageId, deliveryStatus) => {
              setMessages((previous) =>
                previous.map((message) =>
                  message.messageId === messageId
                    ? { ...message, deliveryStatus }
                    : message
                )
              );
            },
          });
          if (!nativeSessionAllowed) syncOutgoingMessageToWarmSnapshot(conversationId, sent, pendingId);
          if (nativeWindowOwnsSession) {
            setPinMessageId(sent.messageId);
            setPinNonce((n) => n + 1);
          }
          // The service returns Queued/Delivering and publishes Sent only after
          // the transport lane persists that result.
          if (!nativeSessionAllowed) setMessages((prev) => replacePendingOutgoing(prev, sent, pendingId));
        }
        if (!nativeSessionAllowed) void refreshConversations();
      } catch (e) {
        if (!nativeSessionAllowed) setMessages((prev) => prev.filter((m) => m.messageId !== pendingId));
        setComposerSeed(trimmed);
        setComposerRestoreNonce((nonce) => nonce + 1);
        if (quoted) setReplyTo(quoted);
        Alert.alert('Send failed', e instanceof Error ? e.message : 'Unknown error');
      }
    },
    [
      activeIdentity,
      canSend,
      contactPublicKey,
      contacts,
      conversationId,
      db,
      discoveredPeers,
      friendsOk,
      instance,
      kind,
      lanPresenceActive,
      nativeSessionAllowed,
      peerIdentityId,
      refreshConversations,
      replyTo,
      resolvedGroup,
      useNative,
    ]
  );

  const onAttach = useCallback(
    async (asset: PickedChatDocument) => {
      // The Android native session validates the active owner, peer/group
      // membership and block state from SQLite. Do not gate its picker/send
      // path on the asynchronously hydrated RN directory snapshot.
      if (!nativeSessionAllowed && (!activeIdentity || !canSend)) return;
      diag('chat/attach', 'send-start', { size: asset.size ?? null, mime: asset.mimeType ?? null });
      let earlyMessageId = '';
      try {
        if (nativeSessionAllowed && useNative) {
          void nativeThreadRef.current?.prepareMediaSend().catch(() => {});
          const accepted = await sendChatAttachmentFromNative({
            conversationId,
            sourceUri: asset.uri,
            fileName: asset.name || 'attachment',
            mime: asset.mimeType || 'application/octet-stream',
            fileSize: asset.size ?? 0,
            ...(asset.width && asset.height ? { width: asset.width, height: asset.height } : {}),
            replyTo,
          });
          if (accepted) {
            setReplyTo(null);
            return;
          }
        }
        // Fall back only after native ownership is unavailable; this branch
        // still needs RN's active-identity/contact projections.
        if (!activeIdentity || !canSend) return;
        // Do not hold message insertion behind keyboard/list preparation. The
        // selected attachment must appear first; native layout preparation can
        // settle alongside the asynchronous copy/hash/send pipeline.
        if (useNative) {
          void nativeThreadRef.current?.prepareMediaSend().catch(() => {});
        } else {
          listRef.current?.scrollToEnd({ animated: false });
        }
        let sent: Message | null = null;
        const paintEarly = (message: Message) => {
          const firstInsert = earlyMessageId !== message.messageId;
          earlyMessageId = message.messageId;
          if (!nativeSessionAllowed) setMessages((prev) => upsertMessageRow(prev, message));
          // On Android the native draft transaction pins its committed row
          // directly; legacy/RN paths use this prop for the initial insertion.
          if (firstInsert) {
            if (!nativeSessionAllowed) {
              setPinMessageId(message.messageId);
              setPinNonce((n) => n + 1);
            }
            setUnreadChipCount(0);
          }
        };
        if ((kind === 'group' || conversationId.startsWith('group:')) && resolvedGroup) {
          sent = await sendGroupChatFileMessage({
            onPersisted: paintEarly,
            discoveryOn: lanPresenceActive,
            db,
            group: resolvedGroup,
            selfIdentityId: activeIdentity.identityId,
            selfInstallationId: instance?.installationId ?? 'local',
            currentIp: instance?.currentIp ?? null,
            discoveredPeers,
            contacts,
            replyTo,
            asset,
          });
        } else if (kind === 'p2p' && peerIdentityId) {
          sent = await sendChatFileMessage({
            db,
            selfIdentityId: activeIdentity.identityId,
            selfInstallationId: instance?.installationId ?? 'local',
            peerIdentityId,
            conversationId,
            discoveredPeers,
            replyTo,
            asset,
            onEarlyShow: paintEarly,
          });
        }
        setReplyTo(null);
        if (!sent) return;
        diag('chat/attach', 'send-accepted', { fileId: sent.messageId.slice(0, 8), status: sent.deliveryStatus });
        if (!nativeSessionAllowed) syncOutgoingMessageToWarmSnapshot(conversationId, sent, earlyMessageId || undefined);
        // Same messageId as early paint — patch only (no second enter).
        if (!nativeSessionAllowed) setMessages((prev) => upsertMessageRow(prev, sent!));
        if (!useNative) {
          requestAnimationFrame(() => listRef.current?.scrollToEnd({ animated: true }));
        }
        if (!nativeSessionAllowed) void refreshConversations();
      } catch (e) {
        diag('chat/attach', 'send-error', { error: e instanceof Error ? e.message : String(e) });
        if (earlyMessageId && !nativeSessionAllowed) {
          setMessages((previous) =>
            previous.map((message) =>
              message.messageId === earlyMessageId
                ? { ...message, deliveryStatus: 'failed' as const }
                : message
            )
          );
        }
        Alert.alert('Send failed', e instanceof Error ? e.message : 'Unknown error');
      }
    },
    [
      activeIdentity,
      canSend,
      contacts,
      conversationId,
      db,
      discoveredPeers,
      instance,
      kind,
      lanPresenceActive,
      nativeSessionAllowed,
      peerIdentityId,
      refreshConversations,
      replyTo,
      resolvedGroup,
      useNative,
    ]
  );

  const onNativeAttach = useCallback((event: {
    nativeEvent: {
      action?: 'asset' | 'camera' | 'audio' | 'file' | 'gallery' | 'video_gallery';
      uri?: string;
      name?: string;
      mimeType?: string;
      size?: number;
      width?: number;
      height?: number;
      replyToJson?: string;
    };
  }) => {
    void (async () => {
      const payload = event.nativeEvent;
      diag('chat/attach', 'native-action-start', { action: payload.action ?? 'file' });
      if (nativeSessionAllowed && useNative && Platform.OS === 'android' && payload.action && payload.action !== 'asset') {
        const nativeReply = payload.replyToJson
          ? JSON.parse(payload.replyToJson) as ChatReplyRef
          : replyTo;
        const createdDraftCount = await pickAndSendChatAttachmentsNative(payload.action, conversationId, nativeReply);
        if (createdDraftCount !== null) {
          if (createdDraftCount > 0) setReplyTo(null);
          diag('chat/attach', 'native-picker-drafts-created', { action: payload.action, drafts: createdDraftCount });
          return;
        }
      }
      let assets: PickedChatDocument[] = [];
      if (payload.action === 'asset' && payload.uri && payload.name) {
        assets = [{
          uri: payload.uri,
          name: payload.name,
          mimeType: payload.mimeType,
          size: payload.size,
          width: payload.width,
          height: payload.height,
        }];
      } else if (payload.action === 'camera') {
        const nativeAssets = await pickChatAttachmentAssetsNative('camera');
        if (nativeAssets) assets = nativeAssets;
        else {
          const asset = await takeChatPhotoAsset();
          if (asset) assets = [asset];
        }
      } else if (payload.action === 'gallery') {
        assets = await pickChatAttachmentAssetsNative('gallery') ?? await pickChatMediaAssets(['images']);
      } else if (payload.action === 'video_gallery') {
        assets = await pickChatAttachmentAssetsNative('video_gallery') ?? await pickChatMediaAssets(['videos']);
      } else if (payload.action === 'audio') {
        const nativeAssets = await pickChatAttachmentAssetsNative('audio');
        if (nativeAssets) assets = nativeAssets;
        else {
          const asset = await pickChatDocumentAsset('audio/*');
          if (asset) assets = [asset];
        }
      } else {
        const nativeAssets = await pickChatAttachmentAssetsNative('file');
        if (nativeAssets) assets = nativeAssets;
        else {
          const asset = await pickChatDocumentAsset();
          if (asset) assets = [asset];
        }
      }
      // Keep the metadata/ratchet lane ordered even when the picker returns
      // many assets at once; each bulk payload still uses its independent key.
      diag('chat/attach', 'picker-complete', { action: payload.action ?? 'file', assets: assets.length });
      for (const asset of assets) await onAttach(asset);
    })().catch((error) => {
      Alert.alert('Attachment failed', error instanceof Error ? error.message : 'Unknown error');
    });
  }, [conversationId, nativeSessionAllowed, onAttach, replyTo, useNative]);

  const onClearReply = useCallback(() => setReplyTo(null), []);

  const onNativeLongPress = useCallback(
    async (ev: {
      id: string;
      action?: string;
      preview?: string;
      text?: string;
      kind?: string;
      fileUri?: string;
      fileName?: string;
      fileMime?: string;
      mediaKind?: string;
      x: number;
      y: number;
      width: number;
      height: number;
    }) => {
      const action = ev.action ?? 'open';
      // NativeChatRuntime routes hosted-session Forward directly from its
      // already-bound row; keep this controller only as the legacy fallback.
      if (nativeWindow && action === 'forward') return;
      if (action === 'forward') {
        const text = ev.text?.trim() ?? '';
        if (ev.kind === 'file' || ev.fileName || ev.mediaKind) {
          const uri = ev.fileUri?.trim();
          if (!uri) {
            Alert.alert('Not ready', 'This attachment is not stored on this device yet.');
            return;
          }
          const name = ev.fileName?.trim() || 'Attachment';
          const token = stageProfileForwardBatch([{ uri, name, mime: ev.fileMime?.trim() || 'application/octet-stream' }]);
          router.push({ pathname: '/share-targets', params: { attachmentBatch: token, title: `Forward ${name}` } } as never);
          return;
        }
        if (text) router.push({ pathname: '/share-targets', params: { content: text, title: 'Forward message' } } as never);
        return;
      }
      const m = messages.find(
        (x) => (x.uiRowKey ?? x.messageId) === ev.id || x.messageId === ev.id
      ) ?? await repo.getMessage(db, ev.id);
      if (m?.messageType === 'file') await hydrateChatFileProgress(db, [m.messageId]);
      if (!m) {
        diag('lab/menu', 'miss', { id: ev.id.slice(0, 8), action: ev.action ?? null });
        return;
      }
      diag('lab/menu', 'longpress', {
        id: m.messageId.slice(0, 8),
        action,
      });
      // Prefer native PopupWindow; if native fell back to action=open, use RN menu.
      if (action === 'open') {
        openMessageActions(m, {
          x: ev.x,
          y: ev.y,
          width: ev.width,
          height: ev.height,
        });
        return;
      }
      if (action === 'reply') {
        onReplyMessage(m);
        return;
      }
      if (action === 'copy') {
        const text = displayTextFromPlaintext(m.plaintext);
        const desc = parseChatFileDescriptor(m.plaintext);
        const fallback =
          text ||
          (desc
            ? desc.fileName
            : ev.preview?.trim() || '');
        if (fallback) void Clipboard.setStringAsync(fallback);
        return;
      }
      if (action === 'forward') {
        forwardMessage(m);
        return;
      }
      if (action === 'share') {
        shareMessage(m);
        return;
      }
    },
    [db, deleteMessage, forwardMessage, messages, nativeWindow, onReplyMessage, openMessageActions, shareMessage]
  );

  const onNativeImagePress = useCallback(
    (ev: {
      id: string;
      uri: string;
      x: number;
      y: number;
      width: number;
      height: number;
      nativeHandled?: boolean;
    }) => {
      // Native Dialog already owns immersive chrome (agent.61 §2).
      if (ev.nativeHandled) return;
      const m = messages.find(
        (x) => (x.uiRowKey ?? x.messageId) === ev.id || x.messageId === ev.id
      );
      const desc = m ? parseChatFileDescriptor(m.plaintext) : null;
      const fileName = desc?.fileName ?? 'image';
      if (ev.uri) {
        setImageViewer({
          uri: ev.uri,
          fileName,
          origin: {
            x: ev.x,
            y: ev.y,
            width: ev.width,
            height: ev.height,
          },
        });
      }
    },
    [messages]
  );

  const onNativeQuotePress = useCallback(
    async (ev: { messageId: string }) => {
      const targetId = ev.messageId?.trim();
      if (!targetId) return;
      const source = await repo.getMessage(db, targetId);
      if (!source) {
        diag('lab/reply', 'quote-source-missing', { id: targetId.slice(0, 8) });
        return;
      }
      const rowId = source.uiRowKey ?? source.messageId;
      setMessages((previous) => {
        if (previous.some((message) => message.messageId === source.messageId)) return previous;
        const next = [...previous];
        const index = next.findIndex((message) => message.orderId > source.orderId);
        next.splice(index < 0 ? next.length : index, 0, source);
        return next;
      });
      setScrollTarget({ id: rowId, align: 'quote', alignTop: false });
    },
    [db]
  );

  const onNativeAvatarPress = useCallback(
    (ev: { identityId: string; messageId?: string; avatarId?: number; x?: number; y?: number; width?: number; height?: number }) => {
      const id = (ev.identityId || '').trim();
      if (!id) return;
      diag('lab/avatar', 'press', { id: id.slice(0, 8) });
      const { x, y, width, height } = ev;
      const origin = typeof x === 'number' && typeof y === 'number' && width && height ? {
        x, y, width, height, avatarId: normalizeAvatarId(ev.avatarId),
        resolveSource: () => ev.messageId ? nativeThreadRef.current?.resolveAvatarSource(ev.messageId) ?? Promise.resolve(null) : Promise.resolve(null),
      } : undefined;
      openProfile('peer', id, origin);
    },
    []
  );

  const handleStartReached = useCallback(() => {
    void loadOlderMessages();
  }, [loadOlderMessages]);

  const groupId = resolvedGroup?.groupId ?? groupIdFromConv;

  const openGroupProfile = useCallback((origin?: AvatarOrigin) => {
    if (!groupId) return;
    openProfile('group', groupId, origin);
  }, [groupId]);

  const openPeerProfile = useCallback((origin?: AvatarOrigin) => {
    if (!peerIdentityId) return;
    openProfile('peer', peerIdentityId, origin);
  }, [peerIdentityId]);

  const onShareInvite = useCallback(async () => {
    if (!resolvedGroup || !activeIdentity) return;
    const { createGroupDiscoverPayload } = await import('@/services/groups');
    const discover = await createGroupDiscoverPayload({
      group: resolvedGroup,
      hostIdentityId: activeIdentity.identityId,
    });
    await Share.share({ message: JSON.stringify(discover) });
  }, [activeIdentity, resolvedGroup]);

  const onClearChatHistory = useCallback(() => {
    Alert.alert('Clear chat history?', 'All messages in this chat will be removed from this device. Other participants’ copies are not affected.', [
      { text: 'Cancel', style: 'cancel' },
      { text: 'Clear', style: 'destructive', onPress: () => void (async () => {
        try {
          if (nativeWindowOwnsSession) {
            const clearNativeHistory = nativeThreadRef.current?.clearHistory;
            if (!clearNativeHistory) throw new Error('Native chat history action is unavailable. Update the app and try again.');
            await clearNativeHistory();
          } else {
            await repo.clearConversationHistory(db, conversationId, { groupId: isGroupThread ? groupId : null });
          }
          clearChatSessionSnapshot(labSessionKey(conversationId));
          deletedIdsRef.current.clear();
          oldestOrderIdRef.current = null;
          hasMoreOlderRef.current = false;
          olderPageCacheRef.current = null;
          pendingOpenMessagesRef.current = null;
          setReplyTo(null);
          setUnreadAnchorId(null);
          setUnreadChipCount(0);
          setScrollTarget({ id: null, align: 'auto', alignTop: false });
          // The visible Android RecyclerView reloads its now-empty native
          // history from NativeChatChanges; RN owns only the confirmation UI.
          if (!nativeWindowOwnsSession) {
            setMessages([]);
            setListReady(true);
          }
          await Promise.all([refreshBadges(), refreshConversations()]);
        } catch (error) {
          Alert.alert('Could not clear chat', error instanceof Error ? error.message : String(error));
        }
      })() },
    ]);
  }, [conversationId, db, groupId, isGroupThread, nativeWindowOwnsSession, refreshBadges, refreshConversations]);

  const onInvite = useCallback(() => {
    if (!groupId) return;
    Alert.alert('Invite', 'Send a join-link message to a contact or into another group chat.', [
      {
        text: 'Contacts',
        onPress: () => {
          router.push({
            pathname: '/invite-send',
            params: { groupId, mode: 'contact' },
          } as never);
        },
      },
      {
        text: 'Group',
        onPress: () => {
          router.push({
            pathname: '/invite-send',
            params: { groupId, mode: 'group' },
          } as never);
        },
      },
      { text: 'Cancel', style: 'cancel' },
    ]);
  }, [groupId]);

  const leaveDestination = useCallback((): '/(tabs)/groups' | '/(tabs)/discover' | '/(tabs)/contacts' | '/(tabs)/chats' => {
    const fromTab = Array.isArray(from) ? from[0] : from;
    if (fromTab === 'groups') return '/(tabs)/groups';
    if (fromTab === 'discover') return '/(tabs)/discover';
    if (fromTab === 'contacts') return '/(tabs)/contacts';
    return '/(tabs)/chats';
  }, [from]);

  const onLeave = useCallback(() => {
    if (!resolvedGroup || !activeIdentity || !groupId || leavingRef.current) return;
    Alert.alert('Leave group', `Leave “${resolvedGroup.groupName}”?`, [
      { text: 'Cancel', style: 'cancel' },
      {
        text: 'Leave Group',
        style: 'destructive',
        onPress: () => {
          void (async () => {
            leavingRef.current = true;
            try {
              await leaveGroup({
                db,
                groupId,
                selfIdentityId: activeIdentity.identityId,
                selfInstallationId: instance?.installationId,
                discoveredPeers,
              });
              await refresh();
            } catch {
              leavingRef.current = false;
              Alert.alert('Leave failed', 'Could not leave this group. Try again.');
              return;
            }
            router.replace(leaveDestination());
          })();
        },
      },
    ]);
  }, [
    activeIdentity,
    db,
    discoveredPeers,
    groupId,
    instance?.installationId,
    leaveDestination,
    refresh,
    resolvedGroup,
  ]);

  const menuActions: GroupMenuAction[] = useMemo(
    () => [
      {
        key: 'search',
        icon: '🔍',
        label: 'Search messages',
        onPress: () => router.push({
          pathname: '/chat-search',
          params: { conversationId, title },
        }),
      },
      {
        key: 'clear',
        icon: '⌫',
        label: 'Clear chat history',
        destructive: true,
        onPress: onClearChatHistory,
      },
      ...(isGroupThread ? [
        {
          key: 'members',
          icon: '👥',
          label: 'Members',
          onPress: () => {
            if (!groupId) return;
            router.push(`/group-members?groupId=${groupId}`);
          },
        },
        {
          key: 'qr',
          icon: 'QR',
          label: 'QR',
          onPress: () => {
            if (!groupId) return;
            router.push(`/group-invite-qr?groupId=${groupId}`);
          },
        },
        {
          key: 'invite',
          icon: '+',
          label: 'Invite',
          onPress: onInvite,
        },
        {
          key: 'share',
          icon: '↗',
          label: 'Share',
          onPress: () => {
            void onShareInvite();
          },
        },
        {
          key: 'leave',
          icon: '×',
          label: 'Leave group',
          destructive: true,
          onPress: onLeave,
        },
      ] : []),
    ],
    [conversationId, title, isGroupThread, groupId, onInvite, onLeave, onShareInvite, onClearChatHistory]
  );

  const handleNativeProfileCommand = useNativeProfileActions(db);
  const onNativeProfileAction = useCallback((event: { nativeEvent: NativeProfileCommand }) =>
    handleNativeProfileCommand(event.nativeEvent), [handleNativeProfileCommand]);

  const surface = theme.background;

  const jsFallback = useMemo(() => {
    if (useNative) return null;
    const keyExtractor = (m: Message) => m.uiRowKey ?? m.messageId;
    const renderItem = ({ item }: { item: Message }) => (
      <MessageBubble
        message={item}
        selfIdentityId={activeIdentity?.identityId}
        senderLabel={senderLabelFor(item)}
        selfLabel={activeIdentity?.nickname}
        showSender={isGroupThread}
        receivedCount={item.receivedCount ?? 0}
        avatarId={undefined}
        onReply={setReplyTo}
        onDelete={deleteMessage}
      />
    );
    return (
      <LabThreadFrame
        listRef={listRef}
        data={messages}
        keyExtractor={keyExtractor}
        renderItem={renderItem}
        backgroundColor={theme.background}
        onStartReached={handleStartReached}
        composer={
          <ChatComposerBar
            value={composerSeed}
            onChangeText={() => undefined}
            onSend={(body) => {
              void onSendText(body);
            }}
            onAttach={onAttach}
            attachDisabled={!canSend}
            sendBlocked={!canSend}
            placeholder={kind === 'group' ? 'Group message' : 'Message'}
            replyTo={replyTo}
            onClearReply={onClearReply}
            keyboardLift="none"
          />
        }
        listEmpty={
          <Text style={[styles.empty, { color: theme.textSecondary }]}>
            {error ??
              (!friendsOk
                ? 'Not friends yet — add them to start chatting.'
                : loadingOlder
                  ? 'Loading…'
                  : 'Say hello')}
          </Text>
        }
      />
    );
  }, [
    activeIdentity?.identityId,
    activeIdentity?.nickname,
    canSend,
    composerSeed,
    deleteMessage,
    error,
    friendsOk,
    handleStartReached,
    kind,
    loadingOlder,
    messages,
    onAttach,
    onClearReply,
    onSendText,
    replyTo,
    senderLabelFor,
    theme.background,
    theme.textSecondary,
    useNative,
  ]);

  return (
    <>
      {!hosted ? <Stack.Screen
        options={{
          ...chatThreadScreenOptions,
          ...(Platform.OS === 'android' ? chatThreadPreparedTransition : {}),
          headerShown: Platform.OS !== 'android',
          headerBackTitle: '',
          headerTitleAlign: 'left',
          headerShadowVisible: false,
          headerStyle: { backgroundColor: surface },
          contentStyle: { backgroundColor: surface },
          headerTitle: () =>
            isGroupThread ? (
              <GroupShellHeader
                name={title}
                memberCount={memberCount}
                onlineCount={onlineCount}
                textColor={theme.text}
                metaColor={theme.textSecondary}
                onPress={groupId ? openGroupProfile : undefined}
              />
            ) : (
              <P2pShellHeader
                name={title}
                avatarId={activeIdentity?.identityId === peerIdentityId ? activeIdentity.avatarId : DEFAULT_AVATAR_ID}
                textColor={theme.text}
                onPress={peerIdentityId ? openPeerProfile : undefined}
              />
            ),
          headerRight: () => (
            <HeaderMenuButton color={theme.text} onPress={(anchor) => { setMenuAnchor(anchor ?? null); setMenuOpen(true); }} />
          ),
        }}
      /> : null}
      <View
        style={[
          styles.screen,
          {
            backgroundColor: surface,
            paddingTop: Platform.OS === 'android' ? safeAreaInsets.top : 0,
          },
        ]}
      >
      {Platform.OS !== 'android' && !friendsOk && kind === 'p2p' ? (
        <Text style={[styles.banner, { color: theme.textSecondary, backgroundColor: theme.background }]}>
          Not friends — send will fail until you add them
        </Text>
      ) : null}
      {useNative ? (
        <ChatThreadView
          ref={nativeThreadRef}
          nativeWindow={nativeWindow}
          nativeSessionId={routeParams.nativeSessionId}
          onNativeProfileAction={nativeWindow ? undefined : onNativeProfileAction}
          onNativeOpenChat={nativeWindow ? undefined : (event) => presentNativeChat({ ...event.nativeEvent, from: 'chat' })}
          onNativeWindowOpened={nativeWindow ? undefined : () => markNativeChatHostOpen(conversationId, routeParams.nativeSessionId)}
          onNativeWindowClosed={nativeWindow ? undefined : () => finishNativeChatHostClose(conversationId, routeParams.nativeSessionId)}
          key={conversationId}
          collapsable={false}
          onLayout={() => {
            diag('chat/host', 'native-thread-layout', {
              conversationId: shortId(conversationId),
              hosted,
              listReady,
              messageRows: presentedNativeMessages.length,
              transitionSettled: transitionSettledRef.current,
            });
            markNativeChatOpen(conversationId, 'native-host-layout');
            markChatOpenPerf('native-host-layout');
          }}
          style={styles.native}
          nativeSessionConfig={nativeSessionConfig}
          replyToJson={replyTo ? JSON.stringify(replyTo) : null}
          headerTitle={nativeSessionAllowed ? undefined : title}
          headerSubtitle={nativeSessionAllowed ? '' : isGroupThread ? `total ${memberCount} · online ${onlineCount}` : ''}
          headerAvatarId={nativeSessionAllowed ? undefined : activeIdentity?.identityId === peerIdentityId ? activeIdentity.avatarId : DEFAULT_AVATAR_ID}
          headerBackground={surface}
          headerWarning={!nativeSessionAllowed && !friendsOk && kind === 'p2p'}
          messages={nativeSessionAllowed ? [] : presentedNativeMessages}
          onNativeSessionError={nativeWindow ? undefined : (event) => {
            if (event.nativeEvent.code === 'E_NATIVE_CHAT_ACCESS') {
              setError('Chat is not available to this identity');
              setListReady(true);
              return;
            }
            setNativeSessionFailedConversation(event.nativeEvent.conversationId || conversationId);
            diag('chat/native-session', 'fallback-to-js', {
              conversationId: shortId(conversationId),
              message: event.nativeEvent.message,
            });
          }}
          onNativeSendCommitted={nativeWindow ? undefined : () => {
            setReplyTo(null);
            setUnreadChipCount(0);
          }}
          onNativeSendError={nativeWindow ? undefined : (event) => {
            Alert.alert('Send failed', event.nativeEvent.message || 'Message could not be sent');
          }}
          transitionReady={isPreparedChatsEntry}
          onInitialLayoutReady={nativeWindow ? undefined : () => {
            diag('chat/host', 'native-list-initial-layout-ready', {
              conversationId: shortId(conversationId),
              hosted,
              listReady,
              messageRows: presentedNativeMessages.length,
              transitionSettled: transitionSettledRef.current,
            });
            markChatOpenPerf('native-initial-layout-ready');
            onNativeListReady?.();
          }}
          placeholder={isGroupThread ? 'Group message' : 'Message'}
          statusText={nativeStatusText}
          disabled={!nativeSessionAllowed && !canSend}
          attachEnabled={nativeSessionAllowed || canSend}
          replyPreview={replyPreview ?? ''}
          restoreDraftText={composerSeed}
          restoreDraftNonce={composerRestoreNonce}
          focusNonce={focusNonce}
          groupMode={isGroupThread || groupIdFromConv !== null}
          unreadCount={useLiveOpeningState ? unreadChipCount : initialOpen.unreadCount}
          scrollToMessageId={useLiveOpeningState ? scrollTarget.id : initialOpen.scrollTarget.id}
          scrollAlign={useLiveOpeningState ? scrollTarget.align : initialOpen.scrollTarget.align}
          alignTop={useLiveOpeningState ? scrollTarget.alignTop : initialOpen.scrollTarget.alignTop}
          pinToEndMessageId={pinMessageId}
          pinToEndNonce={pinNonce}
          backgroundColor={theme.background}
          bubbleMine={theme.bubbleMine}
          bubbleTheirs={theme.bubbleTheirs}
          bubbleMineText={theme.bubbleMineText}
          bubbleTheirsText={theme.bubbleTheirsText}
          composerBackground={theme.background}
          composerField={theme.backgroundElement}
          tint={theme.tint}
          textOnAccent={theme.textOnAccent}
          textColor={theme.text}
          textSecondary={theme.textSecondary}
          senderColor={theme.tint}
          borderColor={theme.border}
          onSend={nativeWindow ? undefined : (e) => {
            void onSendText(e.nativeEvent.text);
          }}
          onHeaderBack={nativeWindow ? undefined : () => {
            if (hosted) onHostClose?.();
            else navigation?.goBack();
          }}
          onHeaderProfile={nativeWindow ? undefined : (e) => {
            const origin = {
              x: e.nativeEvent.x, y: e.nativeEvent.y,
              width: e.nativeEvent.width, height: e.nativeEvent.height,
              avatarId: normalizeAvatarId(e.nativeEvent.avatarId),
            };
            if (isGroupThread) openGroupProfile(origin);
            else openPeerProfile(origin);
          }}
          onHeaderMenu={nativeWindow ? undefined : (e) => {
            const { x, y, width, height } = e.nativeEvent;
            setMenuAnchor({ x, y, width, height });
            setMenuOpen(true);
          }}
          onAttach={nativeWindow ? undefined : onNativeAttach}
          onLongPress={(e) => onNativeLongPress(e.nativeEvent)}
          onImagePress={nativeWindow ? undefined : (e) => onNativeImagePress(e.nativeEvent)}
          // NativeChatRuntime owns quote lookup/positioning for hosted Android
          // sessions. Keep the RN hydration path only for the standalone
          // compatibility view where no native runtime owns the surface.
          onQuotePress={nativeWindow ? undefined : (e) => void onNativeQuotePress(e.nativeEvent)}
          onAvatarPress={nativeWindow ? undefined : (e) => onNativeAvatarPress(e.nativeEvent)}
          onClearReply={nativeWindow ? undefined : onClearReply}
          onStartReached={nativeWindow ? undefined : handleStartReached}
          onUnreadJump={nativeWindow ? undefined : () => setUnreadChipCount(0)}
          onAtBottomChange={nativeWindow ? undefined : (e) => {
            setChatSessionAtBottom(labSessionKey(conversationId), e.nativeEvent.atBottom);
            if (
              e.nativeEvent.initialPositionResolved &&
              transitionSettledRef.current &&
              e.nativeEvent.atBottom
            ) {
              setUnreadChipCount(0);
            }
          }}
        />
      ) : listReady ? (
        jsFallback
      ) : (
        <View style={[styles.boot, { backgroundColor: theme.background }]}>
          <ChatThreadSkeleton />
        </View>
      )}
        <GroupOverflowMenu
          anchor={menuAnchor}
          visible={menuOpen}
          actions={menuActions}
          onClose={() => setMenuOpen(false)}
        />
      {imageViewer ? (
        <ChatImageViewer
          uri={imageViewer.uri}
          fileName={imageViewer.fileName}
          origin={imageViewer.origin}
          onClose={() => setImageViewer(null)}
        />
      ) : null}
      </View>
    </>
  );
}

const styles = StyleSheet.create({
  screen: {
    flex: 1,
    overflow: 'hidden',
  },
  native: {
    flex: 1,
  },
  empty: {
    fontSize: 14,
    textAlign: 'center',
    padding: Spacing.four,
  },
  boot: {
    flex: 1,
  },
  banner: {
    paddingHorizontal: Spacing.three,
    paddingVertical: Spacing.two,
    fontSize: 12,
  },
});
