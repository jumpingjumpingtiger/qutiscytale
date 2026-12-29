import { Platform } from 'react-native';
import { presentNativeChat } from '@/utils/native-chat-host';
import type { Href } from 'expo-router';
import { router } from 'expo-router';
import type { SQLiteDatabase } from 'expo-sqlite';

import { CHAT_COLD_PREPARE_TIMEOUT_MS } from '@/constants/chat-navigation';
import type { Contact, DiscoveredPeer, Group } from '@/types/models';
import {
  isChatSessionSnapshotFresh,
  chatCacheKeyForConversation,
  chatCacheKeyForGroup,
  isChatSessionSnapshotReady,
  readChatSessionSnapshot,
} from '@/utils/chat-session-cache';
import {
  prefetchGroupSessionDeduped,
  prefetchP2pSessionDeduped,
  cancelWarmVisibleChatSessions,
  touchWarmGroupSession,
  touchWarmP2pSession,
} from '@/utils/chat-session-prefetch';
import { markChatOpenPerf } from '@/utils/chat-open-perf';
import { diag, shortId } from '@/utils/diag';

export { touchWarmGroupSession, touchWarmP2pSession };

type P2pChatOptions = {
  title?: string;
  targetMessageId?: string;
  from?: 'chats' | 'contacts' | 'chat-search';
  replace?: boolean;
};

type GroupChatOptions = {
  group: Group | undefined;
  selfId: string | undefined;
  lanPresenceActive: boolean;
  discoveredPeers: DiscoveredPeer[];
  contacts: Contact[];
  targetMessageId?: string;
  returnTo?: string;
};

const pendingNativeChatPreloadKeys = new Set<string>();

function p2pChatHref(conversationId: string, opts?: P2pChatOptions): string {
  const q = new URLSearchParams();
  if (opts?.title) q.set('title', opts.title);
  if (opts?.targetMessageId) q.set('targetMessageId', opts.targetMessageId);
  if (opts?.from) q.set('from', opts.from);
  const qs = q.toString();
  return `/chat/${conversationId}${qs ? `?${qs}` : ''}`;
}

function groupChatHref(groupId: string, opts: GroupChatOptions, from?: 'chats' | 'groups' | 'discover' | 'contacts' | 'chat-search'): string {
  const key = chatCacheKeyForGroup(groupId);
  const snap = readChatSessionSnapshot(key);
  const q = new URLSearchParams();
  if (from) q.set('from', from);
  if (opts.group?.groupName) q.set('title', opts.group.groupName);
  if (opts.targetMessageId) q.set('targetMessageId', opts.targetMessageId);
  if (opts.returnTo) q.set('returnTo', opts.returnTo);
  if (snap?.memberOnlineCount != null) q.set('online', String(snap.memberOnlineCount));
  if (snap?.memberTotal != null) q.set('total', String(snap.memberTotal));
  const qs = q.toString();
  return `/chat/group:${groupId}${qs ? `?${qs}` : ''}`;
}

/** Preload the concrete native Chat route on touch-down, before the push. */
function preloadChatRoute(href: string, id: string, kind: 'p2p' | 'group', force = false): void {
  if (Platform.OS === 'android') return;
  const preloadKey = `${kind}:${id}`;
  try {
    if (force || !pendingNativeChatPreloadKeys.has(preloadKey)) {
      pendingNativeChatPreloadKeys.add(preloadKey);
      router.prefetch(href as Href);
      markChatOpenPerf('native-route-preload-request');
      diag('chat/open', 'native-route-preload-request', { id: shortId(id), kind });
    } else {
      markChatOpenPerf('native-route-preload-reused');
      diag('chat/open', 'native-route-preload-reused', { id: shortId(id), kind });
    }
  } catch (error) {
    diag('chat/open', 'native-route-preload-failed', {
      id: shortId(id),
      kind,
      error: error instanceof Error ? error.message : String(error),
    });
  }
}

/**
 * Prepare the opening data before mounting the preloaded route. If the route is
 * prefetched first, its one-time opening snapshot can be captured while the
 * cache is still empty; the screen then has to repair itself after navigation.
 */
function preloadChatAfterSessionWarm(
  href: string,
  id: string,
  kind: 'p2p' | 'group',
  sessionKey: string,
  warm: () => Promise<unknown>
): void {
  const preloadKey = `${kind}:${id}`;
  if (isChatSessionSnapshotFresh(sessionKey)) {
    preloadChatRoute(href, id, kind);
    return;
  }

  // Reserve this route so navigatePrepared() does not mount it before the
  // asynchronous session warm has populated the initial Chat snapshot.
  pendingNativeChatPreloadKeys.add(preloadKey);
  markChatOpenPerf('session-preload-wait');
  diag('chat/open', 'native-route-preload-waiting-for-session', {
    id: shortId(id),
    kind,
  });
  void warm().then(
    () => {
      if (!pendingNativeChatPreloadKeys.has(preloadKey)) return;
      markChatOpenPerf('session-preload-ready');
      preloadChatRoute(href, id, kind, true);
    },
    (error) => {
      if (!pendingNativeChatPreloadKeys.has(preloadKey)) return;
      diag('chat/open', 'session-preload-failed', {
        id: shortId(id),
        kind,
        error: error instanceof Error ? error.message : String(error),
      });
      preloadChatRoute(href, id, kind, true);
    }
  );
}

export function preloadP2pChat(conversationId: string, opts?: P2pChatOptions): void {
  preloadChatRoute(p2pChatHref(conversationId, opts), conversationId, 'p2p');
}

export function preloadGroupChat(
  groupId: string,
  opts: GroupChatOptions,
  from?: 'chats' | 'groups' | 'discover' | 'contacts'
): void {
  preloadChatRoute(groupChatHref(groupId, opts, from), groupId, 'group');
}

export function preloadGroupChatAfterSessionWarm(
  db: SQLiteDatabase,
  groupId: string,
  opts: GroupChatOptions,
  from?: 'chats' | 'groups' | 'discover' | 'contacts'
): void {
  preloadChatAfterSessionWarm(
    groupChatHref(groupId, opts, from),
    groupId,
    'group',
    chatCacheKeyForGroup(groupId),
    () => prefetchGroupSessionDeduped(db, groupId, opts)
  );
}

export function preloadP2pChatAfterSessionWarm(
  db: SQLiteDatabase,
  conversationId: string,
  opts?: P2pChatOptions
): void {
  preloadChatAfterSessionWarm(
    p2pChatHref(conversationId, opts),
    conversationId,
    'p2p',
    chatCacheKeyForConversation(conversationId),
    () => prefetchP2pSessionDeduped(db, conversationId)
  );
}

/**
 * Warm snapshot: tap → push on the same frame.
 * Cold snapshot: wait for the local SQLite warm-up before pushing, bounded by
 * the prefetch timeout. The destination still waits for its final native
 * layout before revealing the page.
 */
function navigatePrepared(
  key: string,
  href: string | (() => string),
  logName: string,
  id: string,
  coldPrefetch?: () => Promise<unknown>,
  replace = false
): void {
  cancelWarmVisibleChatSessions();
  if (Platform.OS === 'android') {
    const url = typeof href === 'function' ? href() : href;
    const [path, search = ''] = url.split('?');
    const params = Object.fromEntries(new URLSearchParams(search).entries());
    let entryPath: string | undefined;
    if (replace) {
      const from = ['groups', 'contacts', 'discover', 'chats'].includes(params.from ?? '') ? params.from : 'chats';
      const returnTo = params.returnTo && /^\/(?:\(tabs\)\/)?(?:groups|contacts|discover|chats|me)$/.test(params.returnTo)
        ? params.returnTo : `/(tabs)/${from}`;
      entryPath = returnTo.replace('/(tabs)', '');
      router.replace(returnTo as Href);
    }
    presentNativeChat({ ...params, entryPath, resetStack: replace, conversationId: decodeURIComponent(path.slice('/chat/'.length)) });
    return;
  }
  const targetHref = typeof href === 'function' ? href() : href;
  const kind = logName.startsWith('group/') ? 'group' : 'p2p';
  const preloadKey = `${kind}:${id}`;
  const push = () => {
    const navigated = tryNavigate(targetHref, replace);
    if (navigated) pendingNativeChatPreloadKeys.delete(preloadKey);
    return navigated;
  };
  // Also prewarm here as a fallback for entry points without a press-in hook.
  // The list rows prefetch earlier on finger-down so the inactive native route
  // can mount before this push is dispatched.
  preloadChatRoute(targetHref, id, kind);
  const cached = isChatSessionSnapshotReady(key);
  markChatOpenPerf('open-cache-state', {
    snapshotReady: cached,
    coldPrefetchAvailable: Boolean(coldPrefetch),
    routeAlreadyPrefetched: pendingNativeChatPreloadKeys.has(preloadKey),
  });
  // A usable message snapshot is enough to start the push. Member counts and
  // media URIs are hydrated on the destination after its first frame.
  const prepared = cached;
  diag(logName, prepared ? 'open-cached' : 'open-cold', {
    id: shortId(id),
  });
  if (prepared || !coldPrefetch) {
    markChatOpenPerf('push');
    push();
    return;
  }

  let navigated = false;
  let fallback: ReturnType<typeof setTimeout> | null = null;
  const navigate = () => {
    if (navigated) return;
    navigated = true;
    if (fallback) clearTimeout(fallback);
    markChatOpenPerf('push');
    push();
  };

  // The prefetch may already be running from onPressIn; the deduped promise lets
  // us reuse it without starting a competing SQLite transaction.
  fallback = setTimeout(navigate, CHAT_COLD_PREPARE_TIMEOUT_MS);
  void coldPrefetch().then(navigate, navigate);
}

export function openP2pChat(
  db: SQLiteDatabase,
  conversationId: string,
  opts?: P2pChatOptions
): void {
  openP2pChatInternal(conversationId, opts, () => prefetchP2pSessionDeduped(db, conversationId));
}

/** Android's native Chat entry owns its SQLite read and opening snapshot. */
export function openP2pChatNative(conversationId: string, opts?: P2pChatOptions): void {
  openP2pChatInternal(conversationId, opts);
}

function openP2pChatInternal(
  conversationId: string,
  opts?: P2pChatOptions,
  coldPrefetch?: () => Promise<unknown>
): void {
  const key = chatCacheKeyForConversation(conversationId);
  // Unified native ChatThread route (P2P + group:{id}).
  const href = p2pChatHref(conversationId, opts);
  navigatePrepared(
    key,
    href,
    'p2p/open',
    conversationId,
    coldPrefetch,
    opts?.replace ?? false
  );
}

export function openGroupChat(
  db: SQLiteDatabase,
  groupId: string,
  opts: GroupChatOptions,
  from?: 'chats' | 'groups' | 'discover' | 'contacts' | 'chat-search',
  replace = false
): void {
  const key = chatCacheKeyForGroup(groupId);
  // Read optional header metadata at push time so it reflects the latest
  // roster snapshot when one is already available.
  const href = () => groupChatHref(groupId, opts, from);
  navigatePrepared(
    key,
    href,
    'group/open',
    groupId,
    () => prefetchGroupSessionDeduped(db, groupId, opts).catch(() => undefined),
    replace
  );
}

/** Android native Chat owns its own opening snapshot; the RN route only hands off navigation. */
export function openGroupChatNative(
  groupId: string,
  opts: { title?: string; from?: 'chats' | 'groups' | 'discover' | 'contacts' | 'chat-search'; returnTo?: string; targetMessageId?: string; replace?: boolean } = {}
): void {
  const q = new URLSearchParams();
  if (opts.from) q.set('from', opts.from);
  if (opts.title) q.set('title', opts.title);
  if (opts.targetMessageId) q.set('targetMessageId', opts.targetMessageId);
  if (opts.returnTo) q.set('returnTo', opts.returnTo);
  const cached = readChatSessionSnapshot(chatCacheKeyForGroup(groupId));
  if (cached?.memberOnlineCount != null) q.set('online', String(cached.memberOnlineCount));
  if (cached?.memberTotal != null) q.set('total', String(cached.memberTotal));
  const query = q.toString();
  navigatePrepared(
    chatCacheKeyForGroup(groupId),
    `/chat/group:${groupId}${query ? `?${query}` : ''}`,
    'group/open-native',
    groupId,
    undefined,
    opts.replace ?? false
  );
}

let lastNavHref: string | null = null;
let lastNavAt = 0;

function tryNavigate(href: string, replace = false): boolean {
  const now = Date.now();
  if (lastNavHref === href && now - lastNavAt < 400) return false;
  lastNavHref = href;
  lastNavAt = now;
  if (replace) router.replace(href as Href);
  else router.push(href as Href);
  return true;
}
