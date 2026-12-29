import type { Message } from '@/types/models';
import type { RefObject } from 'react';
import type { NativeScrollEvent, NativeSyntheticEvent } from 'react-native';
import type { LegendListRef } from '@legendapp/list/react-native';
import {
  CHAT_OPEN_WINDOW,
  CHAT_UNREAD_WINDOW_BUFFER,
  CHAT_VIEWPORT_ROWS,
} from '@/constants/chat-prefetch';

/** True when the user has scrolled near the newest messages (chrono / bottom). */
export function isNearChatListEnd(
  e: NativeSyntheticEvent<NativeScrollEvent>,
  threshold = 120
): boolean {
  const { contentOffset, contentSize, layoutMeasurement } = e.nativeEvent;
  return contentSize.height - layoutMeasurement.height - contentOffset.y < threshold;
}

/** Retry scroll-to-end — LegendList may not be fully measured on first paint. */
export function scrollChatToEndReliable(
  listRef: RefObject<LegendListRef | null>,
  animated = false,
  attempts = 3
): void {
  let n = 0;
  const tick = () => {
    void listRef.current?.scrollToEnd({ animated });
    if (++n < attempts) requestAnimationFrame(tick);
  };
  tick();
}

function rowSame(a: Message, b: Message): boolean {
  return (
    a.messageId === b.messageId &&
    a.deliveryStatus === b.deliveryStatus &&
    a.receivedCount === b.receivedCount &&
    a.plaintext === b.plaintext &&
    a.isOutgoing === b.isOutgoing
  );
}

/** Same bubble body — delivery status may differ. */
function rowBodySame(a: Message, b: Message): boolean {
  return (
    a.messageId === b.messageId &&
    a.plaintext === b.plaintext &&
    a.ciphertext === b.ciphertext &&
    a.messageType === b.messageType &&
    a.createdAt === b.createdAt &&
    a.isOutgoing === b.isOutgoing &&
    a.senderIdentityId === b.senderIdentityId &&
    a.conversationId === b.conversationId &&
    a.groupId === b.groupId &&
    a.orderId === b.orderId
  );
}

/** True when list rows are identical for FlatList stability (UI-71). */
export function messageRowsEqual(a: Message[], b: Message[]): boolean {
  return a.length === b.length && a.every((m, i) => rowSame(m, b[i]!));
}

/**
 * Merge DB rows into state while preserving unchanged Message object refs
 * so memoized bubbles do not repaint (UI-72).
 */
export function mergeMessageRows(prev: Message[], next: Message[]): Message[] {
  if (prev.length === 0) return next;
  if (next.length === 0) {
    // Deleted chat / empty DB reload — do not resurrect stale in-memory cache.
    const inFlight = prev.filter(
      (m) => m.isOutgoing && m.deliveryStatus === 'pending'
    );
    return inFlight.length > 0 ? inFlight : [];
  }
  if (messageRowsEqual(prev, next)) return prev;

  const prevById = new Map(prev.map((m) => [m.messageId, m]));
  const merged: Message[] = new Array(next.length);
  let changed = prev.length !== next.length;

  for (let i = 0; i < next.length; i++) {
    const nm = next[i]!;
    const om = prevById.get(nm.messageId);
    if (om && rowSame(om, nm)) {
      merged[i] = om;
      if (prev[i]?.messageId !== nm.messageId) changed = true;
    } else if (om && rowBodySame(om, nm)) {
      merged[i] = om.deliveryStatus === nm.deliveryStatus && om.receivedCount === nm.receivedCount
        ? om
        : {
            ...om,
            deliveryStatus: nm.deliveryStatus,
            receivedCount: nm.receivedCount,
            uiRowKey: om.uiRowKey,
          };
      changed = true;
    } else if (om) {
      merged[i] = om.uiRowKey ? { ...nm, uiRowKey: om.uiRowKey } : nm;
      changed = true;
    } else {
      merged[i] = nm;
      changed = true;
    }
  }

  // Keep optimistic / in-flight rows until DB catches up (reload must not erase sends).
  const nextIds = new Set(next.map((m) => m.messageId));
  const pending = prev.filter(
    (m) =>
      !nextIds.has(m.messageId) && m.isOutgoing && m.deliveryStatus === 'pending'
  );
  if (pending.length > 0) {
    changed = true;
    return dedupeMessagesById(
      [...merged, ...pending].sort((a, b) => a.createdAt - b.createdAt)
    );
  }

  if (!changed) {
    for (let i = 0; i < prev.length; i++) {
      if (prev[i]!.messageId !== next[i]!.messageId) {
        changed = true;
        break;
      }
    }
  }

  return changed ? dedupeMessagesById(merged) : prev;
}

/** Latest row in chronological chat lists (index length-1 is newest). */
export function latestChronoMessageId(rows: Message[]): string | null {
  return rows.length > 0 ? rows[rows.length - 1]!.messageId : null;
}

/** Index of the newest unread incoming row in a chrono list (agent.33 §2). */
export function findLastUnreadChronoIndex(rows: Message[], unreadCount: number): number {
  if (unreadCount <= 0 || rows.length === 0) return -1;
  const chat = rows.filter(
    (m) => m.messageType !== 'system' && m.messageId !== 'sys-unread-separator'
  );
  const incoming = chat.filter((m) => !m.isOutgoing);
  if (incoming.length === 0) return -1;
  const firstIdx = Math.max(0, incoming.length - unreadCount);
  const lastUnread = incoming[Math.min(incoming.length - 1, firstIdx + unreadCount - 1)]!;
  return rows.findIndex((m) => m.messageId === lastUnread.messageId);
}

/** messageId of the first unread incoming row — used for the unread separator + initial scroll target. */
export function computeInitialUnreadAnchor(rows: Message[], unreadCount: number): string | null {
  if (unreadCount <= 0 || rows.length === 0) return null;
  const incoming = rows.filter((m) => !m.isOutgoing && m.messageType !== 'system');
  const firstUnread = incoming[Math.max(0, incoming.length - unreadCount)];
  return firstUnread ? firstUnread.messageId : null;
}

export type InitialChatScrollTarget = {
  unreadAnchorId: string | null;
  index: { index: number; viewPosition?: number } | undefined;
  atEnd: boolean;
};

/**
 * First-paint scroll target when opening a thread (agent.67 §4):
 *
 * Unread:
 * - history + unread fit ≤1 screen → top-align whole thread (no chip needed).
 * - history <1 screen but total >1 screen → start at top so one pane of
 *   old+unread fills the view; chip jumps to latest.
 * - history already ≥1 screen → park unread separator at the composer edge;
 *   chip jumps to latest.
 *
 * No unread:
 * - short thread → top-align (via alignTop / applyAlignment).
 * - long thread → land at the tail (composer at latest).
 */
export function computeInitialChatScrollTarget(
  rows: Message[],
  unreadCount: number,
  opts?: { conversationId?: string | null; groupId?: string | null }
): InitialChatScrollTarget {
  const unreadAnchorId = computeInitialUnreadAnchor(rows, unreadCount);
  if (!unreadAnchorId) {
    return { unreadAnchorId: null, index: undefined, atEnd: true };
  }
  const built = buildChronoChatList(rows, unreadAnchorId, opts);
  const sepIdx = built.findIndex((m) => m.messageId === 'sys-unread-separator');
  if (sepIdx < 0) {
    return { unreadAnchorId, index: undefined, atEnd: true };
  }
  const readRows = sepIdx;
  const totalRows = built.length;

  if (readRows >= CHAT_VIEWPORT_ROWS) {
    // Old messages already fill a screen — composer sits on the unread divider.
    return {
      unreadAnchorId,
      index: { index: sepIdx, viewPosition: 1 },
      atEnd: false,
    };
  }

  // Old history shorter than one screen: fill with old + new.
  if (totalRows <= CHAT_VIEWPORT_ROWS) {
    return { unreadAnchorId, index: undefined, atEnd: false };
  }

  return {
    unreadAnchorId,
    index: { index: 0, viewPosition: 0 },
    atEnd: false,
  };
}

/** Index of the oldest unread incoming row in a chrono message array (no separator). */
export function findFirstUnreadChronoIndex(rows: Message[], unreadCount: number): number {
  if (unreadCount <= 0 || rows.length === 0) return -1;
  const chat = rows.filter(
    (m) => m.messageType !== 'system' && m.messageId !== 'sys-unread-separator'
  );
  const incoming = chat.filter((m) => !m.isOutgoing);
  if (incoming.length === 0) return -1;
  const firstIdx = Math.max(0, incoming.length - unreadCount);
  const firstUnread = incoming[firstIdx]!;
  return rows.findIndex((m) => m.messageId === firstUnread.messageId);
}

/**
 * Preserve list array identity when only the tail row changed (append or in-place patch).
 * Keeps unchanged Message refs off the render path so bubbles are not repainted (agent.33 §6).
 */
export function stableChronoChatList(
  prevList: readonly Message[],
  chrono: Message[],
  unreadAnchorId: string | null,
  opts?: { conversationId?: string | null; groupId?: string | null }
): Message[] {
  const next = buildChronoChatList(chrono, unreadAnchorId, opts);
  if (
    next.length === prevList.length + 1 &&
    prevList.length > 0 &&
    prevList.every((m, i) => m === next[i])
  ) {
    return [...prevList, next[next.length - 1]!];
  }
  if (next.length === prevList.length) {
    let diffIdx = -1;
    for (let i = 0; i < next.length; i++) {
      if (next[i] !== prevList[i]) {
        if (diffIdx >= 0) return next;
        diffIdx = i;
      }
    }
    if (diffIdx < 0) return prevList as Message[];
    const patched = prevList.slice();
    patched[diffIdx] = next[diffIdx]!;
    return patched;
  }
  return next;
}

/** LegendList row key — stable across optimistic pending → persisted id swap. */
export function chatListRowKey(item: Message): string {
  return item.uiRowKey ?? item.messageId;
}

/** Chronological rows with optional unread separator (LegendList / non-inverted). */
export function buildChronoChatList(
  chrono: Message[],
  unreadAnchorId: string | null,
  opts?: { conversationId?: string | null; groupId?: string | null }
): Message[] {
  const unique = dedupeMessagesById(chrono);
  if (!unreadAnchorId) return unique;
  const idx = unique.findIndex((m) => m.messageId === unreadAnchorId);
  if (idx < 0) return unique;
  const sep: Message = {
    messageId: 'sys-unread-separator',
    conversationId: opts?.conversationId ?? null,
    groupId: opts?.groupId ?? null,
    groupEpoch: null,
    orderId: '',
    messageType: 'system',
    messageFrom: '',
    messageTo: null,
    senderIdentityId: '',
    senderInstallationId: '',
    plaintext: 'Unread messages',
    ciphertext: null,
    createdAt: unique[idx]!.createdAt - 1,
    deliveryStatus: 'delivered',
    isOutgoing: false,
  };
  return [...unique.slice(0, idx), sep, ...unique.slice(idx)];
}

/** @deprecated Inverted FlatList only — use latestChronoMessageId with LegendList. */
export function latestMessageId(rows: Message[]): string | null {
  return rows.length > 0 ? rows[0]!.messageId : null;
}

/**
 * Newest-first for inverted FlatList — index 0 sits next to the composer.
 * Reuses `prevInverted` when only a single newest row was appended so FlatList
 * can insert one cell and push older bubbles up (UI-75) instead of rebuilding.
 */
export function invertChatList(
  chrono: Message[],
  prevInverted?: Message[] | null
): Message[] {
  if (chrono.length === 0) return chrono;
  if (chrono.length === 1) return chrono;

  const newest = chrono[chrono.length - 1]!;
  if (
    prevInverted &&
    prevInverted.length === chrono.length - 1 &&
    prevInverted.every((m, i) => m === chrono[chrono.length - 2 - i])
  ) {
    return [newest, ...prevInverted];
  }

  if (
    prevInverted &&
    prevInverted.length === chrono.length &&
    prevInverted.every((m, i) => m === chrono[chrono.length - 1 - i])
  ) {
    return prevInverted;
  }

  const out = new Array<Message>(chrono.length);
  for (let i = 0; i < chrono.length; i++) {
    out[i] = chrono[chrono.length - 1 - i]!;
  }
  return out;
}

/** Client-side row shown immediately while encrypt/send runs. */
export function createOptimisticTextMessage(params: {
  messageId: string;
  conversationId: string | null;
  groupId: string | null;
  selfIdentityId: string;
  selfInstallationId: string;
  text: string;
  createdAt?: number;
}): Message {
  const now = params.createdAt ?? Date.now();
  return {
    messageId: params.messageId,
    conversationId: params.conversationId,
    groupId: params.groupId,
    groupEpoch: null,
    orderId: `pending-${now}`,
    messageType: 'text',
    messageFrom: params.selfIdentityId,
    messageTo: null,
    senderIdentityId: params.selfIdentityId,
    senderInstallationId: params.selfInstallationId,
    plaintext: params.text,
    ciphertext: null,
    createdAt: now,
    deliveryStatus: 'pending',
    isOutgoing: true,
    uiRowKey: params.messageId,
  };
}

/** Drop duplicate messageId rows (keeps last occurrence, preserves chrono order). */
export function dedupeMessagesById(rows: Message[]): Message[] {
  if (rows.length < 2) return rows;
  const seen = new Set<string>();
  const out: Message[] = [];
  for (let i = rows.length - 1; i >= 0; i--) {
    const m = rows[i]!;
    if (seen.has(m.messageId)) continue;
    seen.add(m.messageId);
    out.unshift(m);
  }
  return out.length === rows.length ? rows : out;
}

/** Swap optimistic pending row for the persisted send result (same list index + uiRowKey). */
export function replacePendingOutgoing(
  prev: Message[],
  sent: Message,
  pendingId: string
): Message[] {
  const idx = prev.findIndex((m) => m.messageId === pendingId);
  if (idx < 0) return upsertMessageRow(prev, sent);
  const uiRowKey = prev[idx]!.uiRowKey ?? pendingId;
  return prev.flatMap((row, index) => {
    if (index === idx) return [{ ...sent, uiRowKey }];
    return row.messageId === sent.messageId ? [] : [row];
  });
}

/**
 * A DB refresh can observe the persisted row before send() resolves and swaps
 * the optimistic row. Match that short race by payload/time and retain the UI
 * key, so one logical send never renders or animates as two bubbles.
 */
export function mergePersistedWithOptimistic(
  prev: Message[],
  persisted: Message[]
): Message[] {
  const previousById = new Map(prev.map((message) => [message.messageId, message]));
  const optimistic = prev.filter(
    (message) => message.messageId.startsWith('pending-') && message.ciphertext == null
  );
  const claimed = new Set<string>();
  const rows = persisted.map((message) => {
    const exact = previousById.get(message.messageId);
    if (exact?.uiRowKey) return { ...message, uiRowKey: exact.uiRowKey };
    if (!message.isOutgoing) return message;
    const match = optimistic.find(
      (candidate) =>
        !claimed.has(candidate.messageId) &&
        candidate.messageType === message.messageType &&
        candidate.groupId === message.groupId &&
        (candidate.groupId != null || candidate.conversationId === message.conversationId) &&
        candidate.plaintext === message.plaintext &&
        Math.abs(candidate.createdAt - message.createdAt) < 30_000
    );
    if (!match) return message;
    claimed.add(match.messageId);
    return { ...message, uiRowKey: match.uiRowKey ?? match.messageId };
  });
  // `persisted` is a recent fixed-size DB window. After a send, replacing the
  // painted list with that window made 12 -> 13 optimistic rows snap back to
  // 12 and cancelled the native tail transition. Preserve already-painted
  // history older than the refreshed window; only live-merge the overlapping
  // tail plus any optimistic row that the DB has not observed yet.
  const cutoffOrderId = persisted[0]?.orderId;
  const olderKept = cutoffOrderId
    ? prev.filter(
        (message) =>
          !message.messageId.startsWith('pending-') && message.orderId < cutoffOrderId
      )
    : [];
  return dedupeMessagesById([
    ...olderKept,
    ...rows,
    ...optimistic.filter((message) => !claimed.has(message.messageId)),
  ]).sort((a, b) => a.createdAt - b.createdAt);
}

/** Insert or patch one row after send / status update (append preserves prior indices). */
export function upsertMessageRow(prev: Message[], msg: Message): Message[] {
  const idx = prev.findIndex((m) => m.messageId === msg.messageId);
  if (idx >= 0) {
    const old = prev[idx]!;
    if (rowSame(old, msg)) return prev;
    const copy = prev.slice();
    copy[idx] = msg;
    return copy;
  }
  return [...prev, msg];
}

/** Patch delivery/status fields without replacing unchanged rows. */
export function patchMessageRows(prev: Message[], patch: Message[]): Message[] {
  if (patch.length === 0) return prev;
  const patchById = new Map(patch.map((m) => [m.messageId, m]));
  let changed = false;
  const out = prev.map((m) => {
    const nm = patchById.get(m.messageId);
    if (!nm) return m;
    if (rowSame(m, nm)) return m;
    changed = true;
    return nm;
  });
  for (const nm of patch) {
    if (!prev.some((m) => m.messageId === nm.messageId)) {
      changed = true;
      out.push(nm);
    }
  }
  if (!changed) return prev;
  return out.sort((a, b) => a.createdAt - b.createdAt);
}

/** FlatList first paint — about one screen; do not mount a long tail. */
export function chatListInitialRenderCount(length: number): number {
  return Math.min(Math.max(length, 8), CHAT_OPEN_WINDOW);
}

/**
 * Size of the initial DB / paint window — about one screen by default.
 * Grows only when unread requires the first-unread row to be inside the
 * window; never grows with total thread length.
 */
export function resolveChatOpenWindowSize(unreadCount: number): number {
  const need = unreadCount > 0 ? unreadCount + CHAT_UNREAD_WINDOW_BUFFER : CHAT_OPEN_WINDOW;
  return Math.min(Math.max(need, CHAT_OPEN_WINDOW), 40);
}

/**
 * Merge a freshly re-fetched *recent window* into live state without losing
 * older pages the user already paginated in via scroll-to-top. Rows older
 * than the fetched window's oldest row are left untouched; only the
 * overlapping tail is live-merged (delivery-status updates, new incoming
 * rows, optimistic-send reconciliation, etc. via mergeMessageRows).
 */
export function mergeChatWindowReload(prev: Message[], window: Message[]): Message[] {
  if (window.length === 0) return mergeMessageRows(prev, window);
  const cutoffOrderId = window[0]!.orderId;
  const olderKept = prev.filter((m) => m.orderId < cutoffOrderId);
  if (olderKept.length === 0) return mergeMessageRows(prev, window);
  const tailPrev = prev.filter((m) => m.orderId >= cutoffOrderId);
  const tailMerged = mergeMessageRows(tailPrev, window);
  return [...olderKept, ...tailMerged];
}

/** True when reload window matches painted rows (skip setState → list remount jank). */
export function chatMessageWindowUnchanged(
  prev: readonly Message[],
  next: readonly Message[]
): boolean {
  if (prev.length !== next.length) return false;
  for (let i = 0; i < prev.length; i++) {
    const a = prev[i]!;
    const b = next[i]!;
    if (a.messageId !== b.messageId) return false;
    if (a.deliveryStatus !== b.deliveryStatus) return false;
    if (a.receivedCount !== b.receivedCount) return false;
    if (a.plaintext !== b.plaintext) return false;
    if (a.orderId !== b.orderId) return false;
  }
  return true;
}

/** Prepend a fetched older-history page (scroll-to-top pagination) ahead of currently loaded rows. */
export function mergeOlderChatPage(prev: Message[], older: Message[]): Message[] {
  if (older.length === 0) return prev;
  return dedupeMessagesById([...older, ...prev]);
}
