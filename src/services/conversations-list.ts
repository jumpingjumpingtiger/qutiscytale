import type { SQLiteDatabase } from 'expo-sqlite';

import { repo } from '@/db/repository';
import type { Conversation, Group } from '@/types/models';
import { Platform } from 'react-native';
import { requireNativeModule } from 'expo';

type NativeConversationReads = { loadVisibleConversations: (identityId: string) => Promise<string> };
const nativeConversationReads = Platform.OS === 'android'
  ? requireNativeModule<NativeConversationReads>('ChatThread')
  : null;

export function filterVisibleConversations(
  all: Conversation[],
  selfId: string | undefined,
  liveGroupIds: ReadonlySet<string>
): Conversation[] {
  if (!selfId) return [];
  return all.filter((c) => {
    if (c.kind === 'group' && c.groupId) return liveGroupIds.has(c.groupId);
    if (c.kind === 'p2p' && c.conversationId) {
      return c.conversationId.split(':').includes(selfId);
    }
    return false;
  });
}

/** Single-query path: backfill missing group rows, then list + filter. */
export async function loadVisibleConversations(
  db: SQLiteDatabase,
  selfId: string | undefined,
  groups: Group[]
): Promise<Conversation[]> {
  if (!selfId) return [];
  if (nativeConversationReads) {
    return (JSON.parse(await nativeConversationReads.loadVisibleConversations(selfId)) as Record<string, unknown>[]).map((row) => ({
      conversationId: row.conversation_id as string,
      kind: row.kind as Conversation['kind'],
      peerIdentityId: (row.peer_identity_id as string | null) ?? null,
      groupId: (row.group_id as string | null) ?? null,
      updatedAt: row.updated_at as number,
      lastMessagePreview: (row.last_message_preview as string | null) ?? null,
      unreadCount: row.unread_count as number,
    }));
  }
  await repo.ensureGroupConversationBackfill(db, groups);
  const all = await repo.listConversations(db);
  const liveGroupIds = new Set(groups.map((g) => g.groupId));
  return filterVisibleConversations(all, selfId, liveGroupIds);
}
