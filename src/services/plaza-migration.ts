import type { SQLiteDatabase } from 'expo-sqlite';
import { Platform } from 'react-native';
import { repo } from '@/db/repository';
import { parsePlazaPacket, type PlazaPacket } from '@/services/plaza-protocol';
import { sha256Hex } from '@/utils/crypto';

export type PlazaSubscriptionRow = {
  owner_id: string; plaza_id: string; name: string; nickname: string;
  joined_at: number; joined: number; unread: number; updated_at: number;
};
export type PlazaMessageRow = {
  owner_id: string; plaza_id: string; message_id: string; envelope: string;
  local_uri: string | null; mine: number; status: string; received_at: number;
};
export type PlazaLikeRow = {
  owner_id: string; plaza_id: string; target_message_id: string;
  like_id: string; nickname: string; created_at: number; mine: number;
};
export type PlazaMigrationData = {
  plazaSubscriptions?: PlazaSubscriptionRow[];
  plazaMessages?: PlazaMessageRow[];
  plazaLikes?: PlazaLikeRow[];
};
export function plazaMediaKey(row: Pick<PlazaMessageRow, 'owner_id' | 'plaza_id' | 'message_id'>): string {
  return sha256Hex(`${row.owner_id}\0${row.plaza_id}\0${row.message_id}`);
}
export async function exportPlazaMigration(db: SQLiteDatabase, exportedOwners: Set<string>, preloaded?: {
  subscriptions: PlazaSubscriptionRow[]; messages: PlazaMessageRow[]; likes: PlazaLikeRow[];
  mediaUris?: Array<Pick<PlazaMessageRow, 'owner_id' | 'plaza_id' | 'message_id' | 'local_uri'>>;
}): Promise<PlazaMigrationData> {
  const snapshot = preloaded ?? await repo.getMigrationPlazaSnapshot(db) as {
    subscriptions: PlazaSubscriptionRow[]; messages: PlazaMessageRow[]; likes: PlazaLikeRow[];
  } | null;
  const [subscriptions, messages, likes] = snapshot
    ? [snapshot.subscriptions as PlazaSubscriptionRow[], snapshot.messages as PlazaMessageRow[], snapshot.likes as PlazaLikeRow[]]
    : await Promise.all([
        repo.listMigrationPlazaSubscriptions(db) as Promise<PlazaSubscriptionRow[]>,
        repo.listMigrationPlazaMessages(db) as Promise<PlazaMessageRow[]>,
        repo.listMigrationPlazaLikes(db) as Promise<PlazaLikeRow[]>,
      ]);
  return {
    plazaSubscriptions: subscriptions.filter((r) => exportedOwners.has(r.owner_id)),
    plazaMessages: messages.filter((r) => exportedOwners.has(r.owner_id)).map((r) => ({ ...r, local_uri: null, status: r.status === 'sending' ? 'failed' : r.status })),
    plazaLikes: likes.filter((r) => exportedOwners.has(r.owner_id)),
  };
}
export async function plazaMigrationMedia(db: SQLiteDatabase, snapshot: PlazaMigrationData, mediaUris?: Array<Pick<PlazaMessageRow, 'owner_id' | 'plaza_id' | 'message_id' | 'local_uri'>>) {
  const local = mediaUris ?? await repo.listMigrationPlazaMediaUris(db) as Array<Pick<PlazaMessageRow, 'owner_id' | 'plaza_id' | 'message_id' | 'local_uri'>>;
  const uris = new Map(local.map((r) => [plazaMediaKey(r), r.local_uri!]));
  return (snapshot.plazaMessages ?? []).flatMap((row) => {
    const packet = JSON.parse(row.envelope) as PlazaPacket;
    if (!packet.file) return [];
    const key = plazaMediaKey(row);
    const uri = uris.get(key);
    if (!uri) throw new Error(`Plaza attachment is missing: ${packet.file.name}`);
    return [{ targetFileId: key, localUri: uri, fileName: packet.file.name, fileSize: packet.file.size, fileHash: packet.file.hash }];
  });
}
export async function importPlazaMigration(db: SQLiteDatabase, data: PlazaMigrationData, owners: Set<string>, uris: Map<string, string>, onRow?: () => void) {
  if (!data.plazaSubscriptions?.length && !data.plazaMessages?.length && !data.plazaLikes?.length) return;
  if (Platform.OS === 'android') {
    const subscriptions = data.plazaSubscriptions ?? [];
    const messages = data.plazaMessages ?? [];
    const likes = data.plazaLikes ?? [];
    const importedMessages = messages.map((p) => {
      const uri = uris.get(`plaza:${plazaMediaKey(p)}`) ?? null;
      return { ...p, local_uri: uri, status: p.status === 'sending' ? 'failed' : p.status };
    });
    await repo.importPlazaMigration(db, { owners: [...owners], plazaSubscriptions: subscriptions, plazaMessages: importedMessages, plazaLikes: likes });
    for (let i = 0; i < subscriptions.length + messages.length + likes.length; i++) onRow?.();
    return;
  }
  // Atomic activation for this new domain. Ordinary migration's wider
  // SQLite/SecureStore staging issue is tracked separately in the audit.
  await db.withExclusiveTransactionAsync(async (tx) => {
    for (const p of data.plazaSubscriptions ?? []) {
      if (!owners.has(p.owner_id)) throw new Error('Invalid plaza migration owner');
      await tx.runAsync(`INSERT INTO plaza_subscriptions(owner_id, plaza_id, name, nickname, joined_at, joined, unread, updated_at)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(owner_id, plaza_id) DO UPDATE SET
        name=excluded.name, nickname=excluded.nickname, joined_at=excluded.joined_at, joined=excluded.joined, unread=excluded.unread, updated_at=excluded.updated_at`,
      p.owner_id, p.plaza_id, p.name, p.nickname, p.joined_at, p.joined, p.unread, p.updated_at);
      onRow?.();
    }
    for (const p of data.plazaMessages ?? []) {
      if (!owners.has(p.owner_id)) throw new Error('Invalid plaza migration owner');
      const packet = parsePlazaPacket(p.envelope, true);
      if (!packet || packet.type !== 'message' || packet.messageId !== p.message_id || packet.plazaId !== p.plaza_id ||
          !data.plazaSubscriptions?.some((s) => s.owner_id === p.owner_id && s.plaza_id === p.plaza_id)) throw new Error('Invalid plaza migration message');
      const uri = packet.file ? uris.get(`plaza:${plazaMediaKey(p)}`) : null;
      if (packet.file && !uri) throw new Error(`Plaza migration media missing: ${packet.file.name}`);
      await tx.runAsync(`INSERT INTO plaza_messages(owner_id, plaza_id, message_id, envelope, local_uri, mine, status, received_at)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(owner_id, plaza_id, message_id) DO UPDATE SET local_uri=excluded.local_uri, status=excluded.status`,
      p.owner_id, p.plaza_id, p.message_id, p.envelope, uri ?? null, p.mine, p.status === 'sending' ? 'failed' : p.status, p.received_at);
      onRow?.();
    }
    for (const p of data.plazaLikes ?? []) {
      if (!owners.has(p.owner_id) || !data.plazaSubscriptions?.some((s) => s.owner_id === p.owner_id && s.plaza_id === p.plaza_id) ||
          !/^[a-f0-9]{32}$/.test(p.like_id) || !/^[a-f0-9]{32}$/.test(p.target_message_id) || !p.nickname || p.nickname.length > 40 ||
          !Number.isSafeInteger(p.created_at) || ![0, 1].includes(p.mine)) throw new Error('Invalid plaza migration like');
      await tx.runAsync(`INSERT OR IGNORE INTO plaza_likes(owner_id, plaza_id, target_message_id, like_id, nickname, created_at, mine)
        VALUES (?, ?, ?, ?, ?, ?, ?)`, p.owner_id, p.plaza_id, p.target_message_id, p.like_id, p.nickname, p.created_at, p.mine);
      onRow?.();
    }
    await tx.execAsync(`
      UPDATE plaza_messages SET reply_to_message_id = json_extract(envelope, '$.quote.messageId')
        WHERE reply_to_message_id IS NULL AND json_extract(envelope, '$.quote.messageId') IS NOT NULL;
      UPDATE plaza_messages SET reply_count = (
        SELECT COUNT(*) FROM plaza_messages AS reply
        WHERE reply.owner_id = plaza_messages.owner_id AND reply.plaza_id = plaza_messages.plaza_id
          AND reply.reply_to_message_id = plaza_messages.message_id
      );
    `);
  });
}
