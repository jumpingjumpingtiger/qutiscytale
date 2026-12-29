import type { GroupMember, Message } from '@/types/models';
import { AppState } from 'react-native';

import {
  chatCacheKeyForConversation,
  chatCacheKeyForGroup,
  clearChatMessageCache,
  readChatMessageCache,
  writeChatMessageCache,
} from '@/utils/chat-message-cache';
import { upsertMessageRow } from '@/utils/chat-list';

/** Extra open-screen data warmed from the Chats list (process memory only). */
export type ChatSessionSnapshot = {
  messages: Message[];
  members?: GroupMember[];
  draft?: string;
  unreadCount?: number;
  channelOnline?: boolean;
  memberOnlineCount?: number;
  memberTotal?: number;
  warmedAt: number;
  /** True when `messages` is a recent window, not full history. */
  partial?: boolean;
};

const sessionMeta = new Map<string, Omit<ChatSessionSnapshot, 'messages'>>();
const activeChatSessions = new Map<string, { count: number; atBottom: boolean }>();

/** Register the conversation currently focused in the chat navigator. */
export function activateChatSession(key: string): () => void {
  const entry = activeChatSessions.get(key);
  activeChatSessions.set(key, { count: (entry?.count ?? 0) + 1, atBottom: entry?.atBottom ?? true });
  let active = true;
  return () => {
    if (!active) return;
    active = false;
    const current = activeChatSessions.get(key);
    if (!current || current.count <= 1) activeChatSessions.delete(key);
    else activeChatSessions.set(key, { ...current, count: current.count - 1 });
  };
}

export function setChatSessionAtBottom(key: string, atBottom: boolean): void {
  const current = activeChatSessions.get(key);
  if (current) activeChatSessions.set(key, { ...current, atBottom });
}

/** A focused foreground thread has already received these messages in context. */
export function isChatSessionActive(key: string): boolean {
  const current = activeChatSessions.get(key);
  // At-bottom is useful for the thread's jump-to-latest affordance, but it is
  // a layout signal and can briefly flip during RecyclerView updates. Using it
  // to decide unread status made messages arrive as unread while the user was
  // actively viewing that conversation.
  return AppState.currentState === 'active' && Boolean(current?.count);
}

export function readChatSessionSnapshot(key: string): ChatSessionSnapshot | null {
  const messages = readChatMessageCache(key);
  const meta = sessionMeta.get(key);
  if (messages === null && !meta) return null;
  return {
    messages: messages ?? [],
    ...meta,
    warmedAt: meta?.warmedAt ?? 0,
  };
}

export function writeChatSessionSnapshot(key: string, snapshot: ChatSessionSnapshot): void {
  const prev = sessionMeta.get(key);
  writeChatMessageCache(key, snapshot.messages);
  sessionMeta.set(key, {
    members: snapshot.members !== undefined ? snapshot.members : prev?.members,
    draft: snapshot.draft !== undefined ? snapshot.draft : prev?.draft,
    unreadCount: snapshot.unreadCount !== undefined ? snapshot.unreadCount : prev?.unreadCount,
    channelOnline:
      snapshot.channelOnline !== undefined ? snapshot.channelOnline : prev?.channelOnline,
    memberOnlineCount:
      snapshot.memberOnlineCount !== undefined
        ? snapshot.memberOnlineCount
        : prev?.memberOnlineCount,
    memberTotal: snapshot.memberTotal !== undefined ? snapshot.memberTotal : prev?.memberTotal,
    warmedAt: snapshot.warmedAt,
    partial: snapshot.partial !== undefined ? snapshot.partial : prev?.partial,
  });
}

export function patchChatSessionSnapshot(
  key: string,
  patch: Partial<Omit<ChatSessionSnapshot, 'messages' | 'warmedAt'>>
): void {
  const prev = readChatSessionSnapshot(key);
  if (!prev) return;
  writeChatSessionSnapshot(key, { ...prev, ...patch });
}

/**
 * Keep a warm open-snapshot in sync when an inbound chat row lands in SQLite.
 * Without this, list badges bump while `ramHit` open still paints a stale window
 * (unread dots, no new bubbles).
 */
export function appendChatSessionInboundMessage(
  key: string,
  message: Message,
  incrementUnread = true
): void {
  const prev = readChatSessionSnapshot(key);
  if (!prev?.warmedAt) return;
  if (prev.messages.some((m) => m.messageId === message.messageId)) {
    writeChatSessionSnapshot(key, {
      ...prev,
      messages: upsertMessageRow(prev.messages, message),
      warmedAt: Date.now(),
    });
    return;
  }
  let messages = upsertMessageRow(prev.messages, message);
  const last = messages[messages.length - 1];
  const prevLast = messages[messages.length - 2];
  if (last?.messageId === message.messageId && prevLast && prevLast.orderId > message.orderId) {
    messages = [...messages].sort((a, b) =>
      a.orderId < b.orderId ? -1 : a.orderId > b.orderId ? 1 : 0
    );
  }
  writeChatSessionSnapshot(key, {
    ...prev,
    messages,
    unreadCount: incrementUnread ? (prev.unreadCount ?? 0) + 1 : prev.unreadCount ?? 0,
    warmedAt: Date.now(),
  });
}

export function clearChatSessionSnapshot(key: string): void {
  clearChatMessageCache(key);
  sessionMeta.delete(key);
}

/** How long a list prefetch / warm snapshot is treated as fresh for instant open. */
export const CHAT_SESSION_CACHE_TTL_MS = 60_000;

export function isChatSessionSnapshotFresh(
  key: string,
  ttlMs = CHAT_SESSION_CACHE_TTL_MS
): boolean {
  const meta = sessionMeta.get(key);
  if (!meta?.warmedAt) return false;
  return Date.now() - meta.warmedAt < ttlMs;
}

/** Snapshot exists and can paint the thread — TTL does not matter. */
export function isChatSessionSnapshotReady(key: string): boolean {
  const meta = sessionMeta.get(key);
  return Boolean(meta?.warmedAt);
}

export { chatCacheKeyForConversation, chatCacheKeyForGroup };
