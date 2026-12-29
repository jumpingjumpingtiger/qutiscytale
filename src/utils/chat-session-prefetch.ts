import type { SQLiteDatabase } from 'expo-sqlite';
import { requireNativeModule } from 'expo';
import { Platform } from 'react-native';

import {
  CHAT_WARM_BATCH_MAX,
  CHAT_WARM_DEFER_MS,
  CHAT_WARM_STEP_MS,
} from '@/constants/chat-prefetch';
import { repo } from '@/db/repository';
import { chatFileKind, ensureVideoPoster } from '@/services/chat-file-preview';
import {
  getChatFileProgress,
  hydrateChatFileProgress,
  parseChatFileDescriptor,
} from '@/services/chat-files';
import type { Contact, DiscoveredPeer, Group, Message } from '@/types/models';
import {
  isGroupChannelOnline,
  isGroupMemberOnlineForGroup,
} from '@/services/channel-online';
import {
  chatCacheKeyForConversation,
  chatCacheKeyForGroup,
  isChatSessionSnapshotFresh,
  readChatSessionSnapshot,
  writeChatSessionSnapshot,
} from '@/utils/chat-session-cache';
import { deferAfterPaint } from '@/utils/defer-after-paint';
import { diag, shortId } from '@/utils/diag';
import { markChatOpenPerfIfActive } from '@/utils/chat-open-perf';
import { mergeChatWindowReload, resolveChatOpenWindowSize } from '@/utils/chat-list';
import { seedChatRowHeightsFromMessages } from '@/utils/chat-row-height-cache';

const inflightPrefetch = new Map<string, Promise<number>>();
const inflightRosterRefresh = new Map<string, Promise<number>>();
const mediaWarmAt = new Map<string, number>();

export type ChatWarmProgress = { completed: number; total: number; ready: boolean };

/** Prepare first-window image/video pixels before the user enters the thread. */
export async function warmInlineMedia(db: SQLiteDatabase, messages: Message[]): Promise<void> {
  const media = messages.flatMap((message) => {
    if (message.messageType !== 'file') return [];
    const descriptor = parseChatFileDescriptor(message.plaintext);
    if (!descriptor) return [];
    const kind = chatFileKind(descriptor.mime, descriptor.fileName);
    if (kind !== 'image' && kind !== 'video') return [];
    return [{ messageId: message.messageId, fileId: descriptor.fileId, kind }];
  }).slice(-8);
  if (media.length === 0) return;
  try {
    await hydrateChatFileProgress(db, media.map((item) => item.messageId));
    if (Platform.OS !== 'android') return;
    const uris: string[] = [];
    const cacheIds: string[] = [];
    await Promise.all(media.map(async (item) => {
      const progress = getChatFileProgress(item.fileId);
      if (item.kind === 'video') {
        const localUri = progress?.previewUri ?? progress?.localUri;
        if (!localUri) return;
        const poster = await ensureVideoPoster({ fileId: item.fileId, videoUri: localUri }).catch(() => null);
        if (poster) {
          uris.push(poster);
          cacheIds.push('');
        }
        return;
      }
      const uri = progress?.previewUri ?? progress?.localUri;
      if (uri) {
        uris.push(uri);
        cacheIds.push(item.fileId);
      }
    }));
    if (uris.length === 0) return;
    await requireNativeModule<{
      preloadImages(uris: string[], cacheIds: string[]): Promise<number>;
    }>('ChatThread').preloadImages(uris, cacheIds);
  } catch (error) {
    // A missing local attachment must never block opening its conversation.
    diag('chat/prefetch', 'media-warm-error', {
      error: error instanceof Error ? error.message : String(error),
    });
  }
}

/** Prepare recent video posters before opening the thread; never creates players. */
export async function warmVideoPosters(db: SQLiteDatabase, messages: Message[]): Promise<void> {
  const videos = messages.flatMap((message) => {
    if (message.messageType !== 'file') return [];
    const descriptor = parseChatFileDescriptor(message.plaintext);
    if (!descriptor || chatFileKind(descriptor.mime, descriptor.fileName) !== 'video') return [];
    return [{ messageId: message.messageId, fileId: descriptor.fileId }];
  }).slice(-3);
  if (videos.length === 0) return;
  try {
    await hydrateChatFileProgress(db, videos.map((item) => item.messageId));
    for (const item of videos) {
      const progress = getChatFileProgress(item.fileId);
      const localUri = progress?.previewUri ?? progress?.localUri;
      if (localUri) await ensureVideoPoster({ fileId: item.fileId, videoUri: localUri });
    }
  } catch (error) {
    diag('chat/prefetch', 'video-poster-warm-error', {
      error: error instanceof Error ? error.message : String(error),
    });
  }
}

/** Warm file state plus the native image cache for the current message window. */
async function warmChatSessionPreviews(db: SQLiteDatabase, key: string): Promise<boolean> {
  const snapshot = readChatSessionSnapshot(key);
  if (!snapshot || mediaWarmAt.get(key) === snapshot.warmedAt) return false;
  if (Platform.OS === 'android') await warmInlineMedia(db, snapshot.messages);
  else await warmVideoPosters(db, snapshot.messages);
  mediaWarmAt.set(key, snapshot.warmedAt);
  return true;
}

/** Prefer DB tip freshness over a longer-but-stale RAM window. */
function mergePrefetchMessages(prev: Message[] | undefined, rows: Message[]): Message[] {
  if (!rows.length) return prev ?? [];
  if (!prev?.length) return rows;
  return mergeChatWindowReload(prev, rows);
}

function trackPrefetch(
  key: string,
  store: Map<string, Promise<number>>,
  run: () => Promise<number>
): Promise<number> {
  const existing = store.get(key);
  const actual = existing ?? Promise.resolve().then(run).catch(() => 0).finally(() => {
    if (store.get(key) === actual) store.delete(key);
  });
  if (!existing) store.set(key, actual);
  // Bound the caller's wait, but keep the real promise in the map until it
  // settles. Dropping the key at timeout used to launch duplicate SQLite
  // reads while the original native query was still running.
  const PREFETCH_CAP_MS = 1_200;
  return Promise.race([
    actual,
    new Promise<number>((resolve) => {
      setTimeout(() => resolve(0), PREFETCH_CAP_MS);
    }),
  ]);
}

/** Await an in-flight open prefetch started from the list or router.push. */
export function awaitInflightChatPrefetch(key: string): Promise<number> | null {
  return inflightPrefetch.get(key) ?? null;
}

export function countGroupOnline(
  groupId: string,
  members: Awaited<ReturnType<typeof repo.listGroupMembers>>,
  selfId: string | undefined,
  discoveredPeers: DiscoveredPeer[],
  contacts: Contact[]
): number {
  if (!selfId || members.length === 0) return 0;
  let n = 0;
  for (const m of members) {
    if (m.identityId === selfId) {
      n += 1;
      continue;
    }
    if (isGroupMemberOnlineForGroup(groupId, m, discoveredPeers, contacts)) n += 1;
  }
  return n;
}

/**
 * Warm P2P thread snapshot — ALWAYS a recent window (Telegram-style). We
 * never eagerly pull the full message history in the background: doing so
 * used to cause a second, invisible-until-it-wasn't setMessages() pass right
 * after every chat open (see chat/open-perf notes), and it does not scale
 * with thread length. Older history is fetched only on demand — see
 * `loadOlderMessages` in the chat screens, triggered by `onStartReached`.
 */
export async function prefetchP2pSession(
  db: SQLiteDatabase,
  conversationId: string,
  options: { warmMedia?: boolean } = {}
): Promise<number> {
  const now = () => globalThis.performance?.now?.() ?? Date.now();
  const t0 = now();
  const key = chatCacheKeyForConversation(conversationId);
  try {
    // Serial SQLite reads — Promise.all races Android expo-sqlite prepareAsync.
    const conv = await repo.getConversation(db, conversationId);
    const conversationReadMs = now() - t0;
    markChatOpenPerfIfActive(conversationId, 'db-conversation-read', { ms: Math.round(conversationReadMs) });
    const windowSize = resolveChatOpenWindowSize(conv?.unreadCount ?? 0);
    const rows = await repo.listRecentMessagesForConversation(db, conversationId, windowSize);
    const messageQueryMs = now() - t0 - conversationReadMs;
    markChatOpenPerfIfActive(conversationId, 'db-message-window-read', {
      ms: Math.round(messageQueryMs),
      rows: rows.length,
      window: windowSize,
    });
    const prev = readChatSessionSnapshot(key);
    const messages = mergePrefetchMessages(prev?.messages, rows).slice(-windowSize);
    writeChatSessionSnapshot(key, {
      messages,
      draft: prev?.draft ?? '',
      unreadCount: conv?.unreadCount ?? prev?.unreadCount ?? 0,
      warmedAt: Date.now(),
      partial: true,
    });
    seedChatRowHeightsFromMessages(messages);
    markChatOpenPerfIfActive(conversationId, 'snapshot-published', { rows: messages.length });
    // File URI hydration and native image decode are visual enhancements; do
    // not hold the chat snapshot hostage while they run.
    if (options.warmMedia !== false) deferAfterPaint(() => { void warmInlineMedia(db, messages); }, 'p2p-media-warm');
    const ms = now() - t0;
    markChatOpenPerfIfActive(conversationId, 'prefetch-done', {
      msgs: messages.length,
      ms,
      window: true,
    });
    diag('chat/prefetch', 'p2p-window', {
      conv: shortId(conversationId),
      msgs: messages.length,
      ms,
    });
    return ms;
  } catch (e) {
    const prev = readChatSessionSnapshot(key);
    writeChatSessionSnapshot(key, {
      messages: prev?.messages ?? [],
      draft: prev?.draft ?? '',
      unreadCount: prev?.unreadCount ?? 0,
      warmedAt: Date.now(),
      partial: true,
    });
    diag('chat/prefetch', 'p2p-error', {
      conv: shortId(conversationId),
      err: e instanceof Error ? e.message : String(e),
    });
    return now() - t0;
  }
}

type GroupPrefetchOpts = {
  group: Group | undefined;
  selfId: string | undefined;
  lanPresenceActive: boolean;
  discoveredPeers: DiscoveredPeer[];
  contacts: Contact[];
  skipOnline?: boolean;
};

/** Warm the message window first; roster and media are independent follow-up work. */
export async function prefetchGroupSession(
  db: SQLiteDatabase,
  groupId: string,
  opts: GroupPrefetchOpts & { warmMedia?: boolean }
): Promise<number> {
  const now = () => globalThis.performance?.now?.() ?? Date.now();
  const t0 = now();
  const draftKey = `group:${groupId}`;
  // Serial SQLite reads — same Android prepareAsync race as P2P / deliveries.
  const conv = await repo.getConversation(db, draftKey);
  const conversationReadMs = now() - t0;
  markChatOpenPerfIfActive(groupId, 'db-conversation-read', { ms: Math.round(conversationReadMs) });
  const windowSize = resolveChatOpenWindowSize(conv?.unreadCount ?? 0);
  const rows = await repo.listRecentMessagesForGroup(db, groupId, windowSize);
  const messageQueryMs = now() - t0 - conversationReadMs;
  markChatOpenPerfIfActive(groupId, 'db-message-window-read', {
    ms: Math.round(messageQueryMs),
    rows: rows.length,
    window: windowSize,
  });
  const key = chatCacheKeyForGroup(groupId);
  const prev = readChatSessionSnapshot(key);
  const messages = mergePrefetchMessages(prev?.messages, rows).slice(-windowSize);
  writeChatSessionSnapshot(key, {
    messages,
    members: prev?.members,
    draft: prev?.draft ?? '',
    unreadCount: conv?.unreadCount ?? prev?.unreadCount ?? 0,
    channelOnline: prev?.channelOnline,
    memberOnlineCount: prev?.memberOnlineCount,
    memberTotal: prev?.memberTotal,
    warmedAt: Date.now(),
    partial: true,
  });
  seedChatRowHeightsFromMessages(messages);
  markChatOpenPerfIfActive(groupId, 'snapshot-published', { rows: messages.length });
  if (opts.warmMedia !== false) deferAfterPaint(() => { void warmInlineMedia(db, messages); }, 'group-media-warm');
  const ms = now() - t0;
  markChatOpenPerfIfActive(groupId, 'prefetch-done', {
    msgs: messages.length,
    ms,
    window: true,
  });
  diag('chat/prefetch', 'group-window', {
    g: shortId(groupId),
    msgs: messages.length,
    ms,
  });
  return ms;
}

export function prefetchP2pSessionDeduped(
  db: SQLiteDatabase,
  conversationId: string,
  options: { warmMedia?: boolean } = {}
): Promise<number> {
  const key = chatCacheKeyForConversation(conversationId);
  return trackPrefetch(key, inflightPrefetch, () => prefetchP2pSession(db, conversationId, options));
}

export function prefetchGroupSessionDeduped(
  db: SQLiteDatabase,
  groupId: string,
  opts: GroupPrefetchOpts & { warmMedia?: boolean }
): Promise<number> {
  const key = chatCacheKeyForGroup(groupId);
  return trackPrefetch(key, inflightPrefetch, () =>
    prefetchGroupSession(db, groupId, opts)
  );
}

/** Deferred, low-priority roster + online refresh — independent of message history. */
export function refreshGroupRosterDeduped(
  db: SQLiteDatabase,
  groupId: string,
  opts: GroupPrefetchOpts
): Promise<number> {
  const key = chatCacheKeyForGroup(groupId);
  return trackPrefetch(`${key}:roster`, inflightRosterRefresh, () =>
    refreshGroupRoster(db, groupId, opts)
  );
}

async function refreshGroupRoster(
  db: SQLiteDatabase,
  groupId: string,
  opts: GroupPrefetchOpts
): Promise<number> {
  const t0 = Date.now();
  const key = chatCacheKeyForGroup(groupId);
  const prev = readChatSessionSnapshot(key);
  const members = await repo.listGroupMembers(db, groupId);
  let channelOnline = prev?.channelOnline;
  if (!opts.skipOnline && opts.group) {
    channelOnline = await isGroupChannelOnline(opts.group, {
      discoveryOn: opts.lanPresenceActive,
    });
  }
  writeChatSessionSnapshot(key, {
    messages: prev?.messages ?? [],
    members,
    draft: prev?.draft ?? '',
    unreadCount: prev?.unreadCount ?? 0,
    channelOnline,
    memberOnlineCount: countGroupOnline(
      groupId,
      members,
      opts.selfId,
      opts.discoveredPeers,
      opts.contacts
    ),
    memberTotal: members.length,
    warmedAt: Date.now(),
    partial: true,
  });
  return Date.now() - t0;
}

/** Finger-down warm — recent window only, never blocks navigation. */
export function touchWarmP2pSession(db: SQLiteDatabase, conversationId: string): void {
  const key = chatCacheKeyForConversation(conversationId);
  if (isChatSessionSnapshotFresh(key)) {
    void warmChatSessionPreviews(db, key);
    return;
  }
  void prefetchP2pSessionDeduped(db, conversationId, { warmMedia: false }).then(() => warmChatSessionPreviews(db, key));
}

export function touchWarmGroupSession(
  db: SQLiteDatabase,
  groupId: string,
  opts: GroupPrefetchOpts
): void {
  const key = chatCacheKeyForGroup(groupId);
  if (isChatSessionSnapshotFresh(key)) {
    void warmChatSessionPreviews(db, key);
    return;
  }
  void prefetchGroupSessionDeduped(db, groupId, { ...opts, warmMedia: false }).catch(() => undefined).then(() => warmChatSessionPreviews(db, key));
}

let warmBatchTimer: ReturnType<typeof setTimeout> | null = null;
let warmBatchGen = 0;

/** Pause the background queue as soon as the user opens a conversation. */
export function cancelWarmVisibleChatSessions(): void {
  warmBatchGen += 1;
  if (warmBatchTimer) clearTimeout(warmBatchTimer);
  warmBatchTimer = null;
}

/**
 * Deferred, serial background warm for every Chats conversation. The
 * roster is intentionally loaded by the destination screen after its entry.
 */
export function scheduleWarmVisibleChatSessions(
  db: SQLiteDatabase,
  items: Array<{ kind: string; conversationId: string; groupId?: string | null }>,
  opts: {
    groups: Group[];
    selfId: string | undefined;
    lanPresenceActive: boolean;
    discoveredPeers: DiscoveredPeer[];
    contacts: Contact[];
  },
  onProgress?: (progress: ChatWarmProgress) => void
): void {
  if (warmBatchTimer) clearTimeout(warmBatchTimer);
  const gen = ++warmBatchGen;
  onProgress?.({ completed: 0, total: items.length, ready: items.length === 0 });
  warmBatchTimer = setTimeout(() => {
    warmBatchTimer = null;
    if (gen !== warmBatchGen) return;
    // Do not wait for idle forever — LAN heartbeats can keep Chats busy.
    void runWarmVisibleChatSessions(db, items, opts, gen, onProgress).catch((error) => {
      diag('chat/prefetch', 'warm-batch-error', {
        error: error instanceof Error ? error.message : String(error),
      });
      onProgress?.({ completed: items.length, total: items.length, ready: true });
    });
  }, CHAT_WARM_DEFER_MS);
}

async function runWarmVisibleChatSessions(
  db: SQLiteDatabase,
  items: Array<{ kind: string; conversationId: string; groupId?: string | null }>,
  opts: {
    groups: Group[];
    selfId: string | undefined;
    lanPresenceActive: boolean;
    discoveredPeers: DiscoveredPeer[];
    contacts: Contact[];
  },
  gen: number,
  onProgress?: (progress: ChatWarmProgress) => void
): Promise<void> {
  const t0 = Date.now();
  let n = 0;
  let completed = 0;
  for (const item of items) {
    if (gen !== warmBatchGen) break;
    if (item.kind === 'p2p') {
      const key = chatCacheKeyForConversation(item.conversationId);
      let didWork = false;
      if (!isChatSessionSnapshotFresh(key)) {
        n += 1;
        didWork = true;
        await prefetchP2pSessionDeduped(db, item.conversationId, { warmMedia: false });
        await inflightPrefetch.get(key);
      }
      if (gen !== warmBatchGen) break;
      didWork = await warmChatSessionPreviews(db, key) || didWork;
      completed += 1;
      onProgress?.({ completed, total: items.length, ready: completed >= items.length });
      if (didWork) await new Promise((resolve) => setTimeout(resolve, CHAT_WARM_STEP_MS));
      continue;
    }
    if (item.kind === 'group' && item.groupId) {
      const key = chatCacheKeyForGroup(item.groupId);
      let didWork = false;
      if (!isChatSessionSnapshotFresh(key)) {
        n += 1;
        didWork = true;
        const group = opts.groups.find((g) => g.groupId === item.groupId);
        await prefetchGroupSessionDeduped(db, item.groupId, {
          group,
          selfId: opts.selfId,
          lanPresenceActive: opts.lanPresenceActive,
          discoveredPeers: opts.discoveredPeers,
          contacts: opts.contacts,
          skipOnline: true,
          warmMedia: false,
        });
        await inflightPrefetch.get(key);
      }
      if (gen !== warmBatchGen) break;
      didWork = await warmChatSessionPreviews(db, key) || didWork;
      completed += 1;
      onProgress?.({ completed, total: items.length, ready: completed >= items.length });
      if (didWork) await new Promise((resolve) => setTimeout(resolve, CHAT_WARM_STEP_MS));
      continue;
    }
    completed += 1;
    onProgress?.({ completed, total: items.length, ready: completed >= items.length });
  }
  diag('chat/prefetch', 'warm-batch', { rows: n, total: items.length, ms: Date.now() - t0 });
}

/** @deprecated Use scheduleWarmVisibleChatSessions */
export function warmVisibleChatSessions(
  db: SQLiteDatabase,
  items: Parameters<typeof scheduleWarmVisibleChatSessions>[1],
  opts: Parameters<typeof scheduleWarmVisibleChatSessions>[2]
): void {
  scheduleWarmVisibleChatSessions(db, items, opts);
}

export function warmP2pSessionIfStale(db: SQLiteDatabase, conversationId: string): void {
  touchWarmP2pSession(db, conversationId);
}

export function warmGroupSessionIfStale(
  db: SQLiteDatabase,
  groupId: string,
  opts: GroupPrefetchOpts
): void {
  touchWarmGroupSession(db, groupId, opts);
}

/** Warm one-screen message windows for top threads (app idle / after list load). */
export function warmConversationWindows(
  db: SQLiteDatabase,
  items: Array<{ kind: string; conversationId: string; groupId?: string | null }>,
  opts: {
    groups: Group[];
    selfId: string | undefined;
    lanPresenceActive: boolean;
    discoveredPeers: DiscoveredPeer[];
    contacts: Contact[];
  },
  max = CHAT_WARM_BATCH_MAX
): void {
  let n = 0;
  for (const item of items) {
    if (n >= max) break;
    if (item.kind === 'p2p') {
      const key = chatCacheKeyForConversation(item.conversationId);
      if (isChatSessionSnapshotFresh(key)) continue;
      n += 1;
      touchWarmP2pSession(db, item.conversationId);
      continue;
    }
    if (item.kind === 'group' && item.groupId) {
      const key = chatCacheKeyForGroup(item.groupId);
      if (isChatSessionSnapshotFresh(key)) continue;
      n += 1;
      const group = opts.groups.find((g) => g.groupId === item.groupId);
      touchWarmGroupSession(db, item.groupId, {
        group,
        selfId: opts.selfId,
        lanPresenceActive: opts.lanPresenceActive,
        discoveredPeers: opts.discoveredPeers,
        contacts: opts.contacts,
      });
    }
  }
  if (n > 0) {
    diag('chat/prefetch', 'app-warm', { rows: n });
  }
}
