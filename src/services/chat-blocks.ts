import type { SQLiteDatabase } from 'expo-sqlite';
import { requireNativeModule } from 'expo';
import { Platform } from 'react-native';

type NativeChatBlocks = {
  isChatTargetBlocked: (ownerId: string, type: BlockTargetType, targetId: string) => Promise<boolean>;
  setChatTargetBlocked: (ownerId: string, type: BlockTargetType, targetId: string, blocked: boolean) => Promise<void>;
};
const nativeChatBlocks = Platform.OS === 'android'
  ? requireNativeModule<NativeChatBlocks>('ChatThread')
  : null;

export type BlockTargetType = 'peer' | 'group' | 'plaza';

export async function isChatTargetBlocked(
  db: SQLiteDatabase | null,
  ownerId: string,
  type: BlockTargetType,
  targetId: string
): Promise<boolean> {
  if (!ownerId || !targetId) return false;
  if (Platform.OS === 'android') {
    return nativeChatBlocks!.isChatTargetBlocked(ownerId, type, targetId);
  }
  if (!db) throw new Error('Native block storage is unavailable.');
  const row = await db.getFirstAsync<{ target_id: string }>(
    'SELECT target_id FROM blocked_chats WHERE owner_id = ? AND target_type = ? AND target_id = ?',
    ownerId, type, targetId
  );
  return !!row;
}

export async function blockChatTarget(params: {
  db: SQLiteDatabase | null;
  ownerId: string;
  type: BlockTargetType;
  targetId: string;
}): Promise<void> {
  const { db, ownerId, type, targetId } = params;
  if (!ownerId || !targetId) throw new Error('Missing block target');
  if (Platform.OS === 'android') {
    await nativeChatBlocks!.setChatTargetBlocked(ownerId, type, targetId, true);
    return;
  }
  if (!db) throw new Error('Native block storage is unavailable.');
  await db.withTransactionAsync(async () => {
    await db.runAsync(
      `INSERT INTO blocked_chats(owner_id, target_type, target_id, created_at)
       VALUES (?, ?, ?, ?)
       ON CONFLICT(owner_id, target_type, target_id) DO NOTHING`,
      ownerId, type, targetId, Date.now()
    );
  });
}

export async function unblockChatTarget(params: {
  db: SQLiteDatabase | null;
  ownerId: string;
  type: BlockTargetType;
  targetId: string;
}): Promise<void> {
  const { db, ownerId, type, targetId } = params;
  if (Platform.OS === 'android') {
    await nativeChatBlocks!.setChatTargetBlocked(ownerId, type, targetId, false);
    return;
  }
  if (!db) throw new Error('Native block storage is unavailable.');
  await db.withTransactionAsync(async () => {
    await db.runAsync(
      'DELETE FROM blocked_chats WHERE owner_id = ? AND target_type = ? AND target_id = ?',
      ownerId, type, targetId
    );
  });
}
