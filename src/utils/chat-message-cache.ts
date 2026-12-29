import type { Message } from '@/types/models';

const cache = new Map<string, Message[]>();

export function readChatMessageCache(key: string): Message[] | null {
  if (!cache.has(key)) return null;
  return cache.get(key) ?? [];
}

export function writeChatMessageCache(key: string, rows: Message[]): void {
  cache.set(key, rows);
}

export function clearChatMessageCache(key: string): void {
  cache.delete(key);
}

export function chatCacheKeyForGroup(groupId: string): string {
  return `group:${groupId}`;
}

export function chatCacheKeyForConversation(conversationId: string): string {
  return `conv:${conversationId}`;
}
