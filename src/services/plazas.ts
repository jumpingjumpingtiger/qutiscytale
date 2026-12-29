import type { SQLiteDatabase } from 'expo-sqlite';
import { requireNativeModule } from 'expo';
import { Platform } from 'react-native';
import type { PlazaFile, PlazaInfo, PlazaLikePacket, PlazaPacket, PlazaQuote } from '@/services/plaza-protocol';

function assertPlazaDatabase(db: SQLiteDatabase | null): asserts db is SQLiteDatabase {
  if (!db) throw new Error('Legacy Plaza storage is unavailable on this device.');
}

type NativePlazaPersistence = {
  processIncomingPlazaPacket: (ownerId: string, packetJson: string, localUri: string | null) => Promise<string | null>;
  persistPlazaMessage: (raw: string) => Promise<boolean>;
  persistIncomingPlazaLike: (raw: string) => Promise<boolean>;
  mutatePlaza: (action: string, raw: string) => Promise<boolean>;
  sendPlazaPacketAndCommit: (ownerId: string, messageId: string, packetJson: string, localUri: string | null) => Promise<string | null>;
  sendPlazaMessageNative: (ownerId: string, plazaId: string, text: string, quoteJson: string | null, fileJson: string | null, localUri: string | null) => Promise<string>;
  sendPlazaAttachmentNative: (ownerId: string, plazaId: string, requestJson: string) => Promise<string>;
  sendPlazaLikeAndCommit: (ownerId: string, packetJson: string) => Promise<boolean>;
  sendPlazaLikeFromLocalState: (ownerId: string, plazaId: string, targetMessageId: string) => Promise<boolean>;
  getPlazaSubscriptions: (ownerId: string) => Promise<string>;
  getPlazaMessages: (ownerId: string, plazaId: string, beforeTime: number, beforeId: string, limit: number) => Promise<string>;
  getPlazaAttachments: (ownerId: string, plazaId: string) => Promise<string>;
  getPlazaLikeStats: (ownerId: string, plazaId: string) => Promise<string>;
  getPlazaMessagesAround: (ownerId: string, plazaId: string, messageId: string) => Promise<string>;
  searchPlazaMessages: (ownerId: string, plazaId: string, query: string, beforeTime: number, beforeId: string, limit: number) => Promise<string>;
  getPlazaMessagesByIds: (ownerId: string, plazaId: string, ids: string) => Promise<string>;
  getPlazaReplies: (ownerId: string, plazaId: string, parentId: string, limit: number) => Promise<string>;
  clearPlazaMessages: (ownerId: string, plazaId: string) => Promise<string>;
  clearPlazaMessagesAndRemoveFiles: (ownerId: string, plazaId: string) => Promise<void>;
  recoverPlazaInterrupted: (ownerId: string) => Promise<void>;
};
const nativePlazaPersistence = Platform.OS === 'android'
  ? requireNativeModule<NativePlazaPersistence>('ChatThread')
  : null;
async function mutateNativePlaza(action: string, payload: Record<string, unknown>): Promise<boolean | null> {
  if (!nativePlazaPersistence) return null;
  return nativePlazaPersistence.mutatePlaza(action, JSON.stringify(payload));
}

export type PlazaSubscription = PlazaInfo & {
  nickname: string; joined: boolean; unread: number; updatedAt: number;
  /** Compact Android directory projection sourced with the subscription row. */
  latestMessage?: PlazaMessage | null;
};
export type PlazaMessage = {
  packet: PlazaPacket; uri: string | null; mine: boolean;
  status: 'sending' | 'sent' | 'failed' | 'received'; receivedAt: number; replyCount: number;
};
export type PlazaLikeStats = { counts: Record<string, number>; mine: string[] };
type MessageRow = { envelope: string; local_uri: string | null; mine: number; status: PlazaMessage['status']; received_at: number; reply_count: number };
function mapRow(r: MessageRow): PlazaMessage {
  return { packet: JSON.parse(r.envelope) as PlazaPacket, uri: r.local_uri, mine: !!r.mine, status: r.status, receivedAt: r.received_at, replyCount: r.reply_count ?? 0 };
}
export const plazaRepo = {
  async joinNative(owner: string, plaza: PlazaInfo, nickname: string): Promise<boolean | null> {
    return mutateNativePlaza('join', {
      ownerId: owner, plazaId: plaza.plazaId, name: plaza.name, nickname, now: Date.now(),
    });
  },
  async leaveNative(owner: string, plazaId: string): Promise<boolean | null> {
    return mutateNativePlaza('leave', { ownerId: owner, plazaId });
  },
  hasNativeMessageSend(): boolean {
    return nativePlazaPersistence !== null;
  },
  async sendMessageNative(owner: string, plazaId: string, text: string, quote: PlazaQuote | undefined, file: PlazaFile | undefined, uri: string | null) {
    if (!nativePlazaPersistence) return null;
    const raw = await nativePlazaPersistence.sendPlazaMessageNative(owner, plazaId, text, quote ? JSON.stringify(quote) : null, file ? JSON.stringify(file) : null, uri);
    const result = JSON.parse(raw) as { messageId?: unknown };
    return typeof result.messageId === 'string' && result.messageId.length > 0 ? result.messageId : null;
  },
  hasNativeAttachmentSend(): boolean {
    return Platform.OS === 'android' && nativePlazaPersistence !== null;
  },
  async sendAttachmentNative(owner: string, plazaId: string, text: string, quote: PlazaQuote | undefined, asset: { uri: string; name?: string; mimeType?: string; width?: number; height?: number }) {
    if (!nativePlazaPersistence) return null;
    const raw = await nativePlazaPersistence.sendPlazaAttachmentNative(owner, plazaId, JSON.stringify({
      text,
      quoteJson: quote ? JSON.stringify(quote) : null,
      sourceUri: asset.uri,
      fileName: asset.name ?? 'Attachment',
      mimeType: asset.mimeType ?? 'application/octet-stream',
      width: asset.width ?? null,
      height: asset.height ?? null,
    }));
    const result = JSON.parse(raw) as { messageId?: unknown };
    return typeof result.messageId === 'string' && result.messageId.length > 0 ? result.messageId : null;
  },
  hasNativeRead(): boolean {
    return Platform.OS === 'android' && nativePlazaPersistence !== null;
  },
  async markReadNative(owner: string, plazaId: string): Promise<boolean | null> {
    return mutateNativePlaza('read', { ownerId: owner, plazaId });
  },
  hasNativePacketSend(): boolean {
    return nativePlazaPersistence !== null;
  },
  hasNativeIncomingPacketProcessor(): boolean {
    return nativePlazaPersistence !== null;
  },
  hasNativeLikeSend(): boolean {
    return nativePlazaPersistence !== null;
  },
  hasNativeLikeFromLocalState(): boolean {
    return Platform.OS === 'android' && nativePlazaPersistence !== null;
  },
  async sendLikeFromLocalState(owner: string, plazaId: string, targetMessageId: string): Promise<boolean | null> {
    if (!nativePlazaPersistence) return null;
    return nativePlazaPersistence.sendPlazaLikeFromLocalState(owner, plazaId, targetMessageId);
  },
  async processIncomingPacketNative(owner: string, packetJson: string, localUri: string | null): Promise<{
    kind: string; plazaId?: string; discardUri: boolean;
    subscriptionSnapshot?: PlazaSubscription | null;
    latestMessageSnapshot?: PlazaMessage | null;
    roomSnapshot?: { subscription: PlazaSubscription | null; messages: PlazaMessage[]; likes: PlazaLikeStats };
  } | null> {
    if (!nativePlazaPersistence) return null;
    const raw = await nativePlazaPersistence.processIncomingPlazaPacket(owner, packetJson, localUri);
    return raw === null ? null : this.parseIncomingPacketResult(raw);
  },
  parseIncomingPacketResult(raw: string): {
    kind: string; plazaId?: string; discardUri: boolean;
    subscriptionSnapshot?: PlazaSubscription | null;
    latestMessageSnapshot?: PlazaMessage | null;
    roomSnapshot?: { subscription: PlazaSubscription | null; messages: PlazaMessage[]; likes: PlazaLikeStats };
  } {
    const result = JSON.parse(raw) as {
      kind: string; plazaId?: string; discardUri: boolean;
      subscriptionSnapshot?: { plaza_id: string; name: string; nickname: string; joined: number; unread: number; updated_at: number } | null;
      latestMessageSnapshot?: MessageRow | null;
      roomSnapshot?: {
        subscription: { plaza_id: string; name: string; nickname: string; joined: number; unread: number; updated_at: number } | null;
        messages: MessageRow[]; likes: PlazaLikeStats;
      };
    };
    const row = result.roomSnapshot?.subscription;
    const subscriptionRow = result.subscriptionSnapshot;
    return {
      kind: result.kind,
      plazaId: result.plazaId,
      discardUri: result.discardUri,
      ...(result.subscriptionSnapshot !== undefined ? { subscriptionSnapshot: subscriptionRow ? {
        plazaId: subscriptionRow.plaza_id, name: subscriptionRow.name, nickname: subscriptionRow.nickname,
        joined: !!subscriptionRow.joined, unread: subscriptionRow.unread, updatedAt: subscriptionRow.updated_at,
      } : null } : {}),
      ...(result.latestMessageSnapshot !== undefined ? { latestMessageSnapshot: result.latestMessageSnapshot ? mapRow(result.latestMessageSnapshot) : null } : {}),
      ...(result.roomSnapshot ? { roomSnapshot: {
        subscription: row ? { plazaId: row.plaza_id, name: row.name, nickname: row.nickname, joined: !!row.joined, unread: row.unread, updatedAt: row.updated_at } : null,
        messages: result.roomSnapshot.messages.map(mapRow),
        likes: result.roomSnapshot.likes,
      } } : {}),
    };
  },
  async sendPacketAndCommitNative(owner: string, messageId: string, packetJson: string, localUri: string | null): Promise<boolean | null> {
    if (!nativePlazaPersistence) return null;
    const raw = await nativePlazaPersistence.sendPlazaPacketAndCommit(owner, messageId, packetJson, localUri);
    if (!raw) return null;
    const result = JSON.parse(raw) as { status?: unknown };
    return result.status === 'sent';
  },
  async sendLikeAndCommitNative(owner: string, packetJson: string): Promise<boolean | null> {
    if (!nativePlazaPersistence) return null;
    return nativePlazaPersistence.sendPlazaLikeAndCommit(owner, packetJson);
  },
  async subscriptions(db: SQLiteDatabase | null, owner: string): Promise<PlazaSubscription[]> {
    if (nativePlazaPersistence) {
      const rows = JSON.parse(await nativePlazaPersistence.getPlazaSubscriptions(owner)) as Array<{
        plaza_id: string; name: string; nickname: string; joined: number; unread: number; updated_at: number;
        latest_message?: MessageRow | null;
      }>;
      return rows.map((r) => ({ plazaId: r.plaza_id, name: r.name, nickname: r.nickname, joined: !!r.joined,
        unread: r.unread, updatedAt: r.updated_at, latestMessage: r.latest_message ? mapRow(r.latest_message) : null }));
    }
    assertPlazaDatabase(db);
    const rows = await db.getAllAsync<{ plaza_id: string; name: string; nickname: string; joined: number; unread: number; updated_at: number }>(
      'SELECT * FROM plaza_subscriptions WHERE owner_id = ? ORDER BY updated_at DESC', owner);
    return rows.map((r) => ({ plazaId: r.plaza_id, name: r.name, nickname: r.nickname,
      joined: !!r.joined, unread: r.unread, updatedAt: r.updated_at, latestMessage: null }));
  },
  async roomSnapshot(db: SQLiteDatabase | null, owner: string, plazaId: string): Promise<{ subscription: PlazaSubscription | null; messages: PlazaMessage[]; likes: PlazaLikeStats }> {
    const [subscriptions, messages, likes] = await Promise.all([
      this.subscriptions(db, owner), this.messages(db, owner, plazaId), this.likeStats(db, owner, plazaId),
    ]);
    return { subscription: subscriptions.find((row) => row.plazaId === plazaId) ?? null, messages, likes };
  },
  async join(db: SQLiteDatabase | null, owner: string, plaza: PlazaInfo, nickname: string) {
    const now = Date.now();
    if (await this.joinNative(owner, plaza, nickname) !== null) return;
    assertPlazaDatabase(db);
    await db.withExclusiveTransactionAsync(async (tx) => {
      const blocked = await tx.getFirstAsync('SELECT 1 FROM blocked_chats WHERE owner_id = ? AND target_type = ? AND target_id = ? LIMIT 1', owner, 'plaza', plaza.plazaId);
      if (blocked) throw new Error('Unblock this plaza before joining.');
      const current = await tx.getFirstAsync<{ joined: number }>('SELECT joined FROM plaza_subscriptions WHERE owner_id = ? AND plaza_id = ? LIMIT 1', owner, plaza.plazaId);
      if (!current?.joined) {
        const joined = await tx.getFirstAsync<{ count: number }>('SELECT COUNT(*) AS count FROM plaza_subscriptions WHERE owner_id = ? AND joined = 1', owner);
        if ((joined?.count ?? 0) >= 64) throw new Error('You can join up to 64 plazas.');
      }
      await tx.runAsync(`INSERT INTO plaza_subscriptions(owner_id, plaza_id, name, nickname, joined_at, updated_at)
        VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT(owner_id, plaza_id) DO UPDATE SET joined = 1, name = excluded.name,
        nickname = excluded.nickname, updated_at = excluded.updated_at`,
      owner, plaza.plazaId, plaza.name, nickname, now, now);
    });
  },
  async leave(db: SQLiteDatabase | null, owner: string, id: string) {
    if (await this.leaveNative(owner, id) !== null) return;
    assertPlazaDatabase(db);
    await db.runAsync('UPDATE plaza_subscriptions SET joined = 0, unread = 0 WHERE owner_id = ? AND plaza_id = ?', owner, id);
  },
  async read(db: SQLiteDatabase | null, owner: string, id: string) {
    if (await mutateNativePlaza('read', { ownerId: owner, plazaId: id }) !== null) return;
    assertPlazaDatabase(db);
    await db.runAsync('UPDATE plaza_subscriptions SET unread = 0 WHERE owner_id = ? AND plaza_id = ?', owner, id);
  },
  async messages(db: SQLiteDatabase | null, owner: string, id: string, before?: { time: number; id: string }): Promise<PlazaMessage[]> {
    if (nativePlazaPersistence) {
      const rows = JSON.parse(await nativePlazaPersistence.getPlazaMessages(owner, id, before?.time ?? Number.MAX_SAFE_INTEGER, before?.id ?? '', 60)) as MessageRow[];
      return rows.map(mapRow);
    }
    assertPlazaDatabase(db);
    const time = before?.time ?? Number.MAX_SAFE_INTEGER;
    const rows = await db.getAllAsync<MessageRow>(
      `SELECT * FROM plaza_messages WHERE owner_id = ? AND plaza_id = ? AND (received_at < ? OR (received_at = ? AND message_id < ?))
       ORDER BY received_at DESC, message_id DESC LIMIT 60`, owner, id, time, time, before?.id ?? '');
    return rows.reverse().map(mapRow);
  },
  async attachments(owner: string, id: string): Promise<Array<{
    messageId: string; fileId: string; name: string; mime: string; uri: string | null;
    createdAt: number; size: number; width?: number; height?: number;
  }> | null> {
    if (!nativePlazaPersistence) return null;
    return JSON.parse(await nativePlazaPersistence.getPlazaAttachments(owner, id)) as Array<{
      messageId: string; fileId: string; name: string; mime: string; uri: string | null;
      createdAt: number; size: number; width?: number; height?: number;
    }>;
  },
  async around(db: SQLiteDatabase | null, owner: string, id: string, targetId: string): Promise<PlazaMessage[] | null> {
    if (nativePlazaPersistence) {
      const rows = JSON.parse(await nativePlazaPersistence.getPlazaMessagesAround(owner, id, targetId)) as MessageRow[] | null;
      return rows?.map(mapRow) ?? null;
    }
    assertPlazaDatabase(db);
    const target = await db.getFirstAsync<MessageRow>('SELECT * FROM plaza_messages WHERE owner_id = ? AND plaza_id = ? AND message_id = ?', owner, id, targetId);
    if (!target) return null;
    const before = await this.messages(db, owner, id, { time: target.received_at, id: targetId });
    const after = await db.getAllAsync<MessageRow>(`SELECT * FROM plaza_messages WHERE owner_id = ? AND plaza_id = ?
      AND (received_at > ? OR (received_at = ? AND message_id >= ?)) ORDER BY received_at, message_id LIMIT 61`, owner, id, target.received_at, target.received_at, targetId);
    return [...before, ...after.map(mapRow)];
  },
  async search(db: SQLiteDatabase | null, owner: string, id: string, query: string, limit = 200, before?: { time: number; id: string }): Promise<PlazaMessage[]> {
    const time = before?.time ?? Number.MAX_SAFE_INTEGER;
    if (nativePlazaPersistence) {
      const rows = JSON.parse(await nativePlazaPersistence.searchPlazaMessages(owner, id, query, time, before?.id ?? '', limit)) as MessageRow[];
      return rows.map(mapRow);
    }
    assertPlazaDatabase(db);
    const rows = await db.getAllAsync<MessageRow>(`SELECT * FROM plaza_messages WHERE owner_id = ? AND plaza_id = ?
      AND (received_at < ? OR (received_at = ? AND message_id < ?))
      AND (instr(lower(json_extract(envelope, '$.text')), lower(?)) > 0
        OR instr(lower(COALESCE(json_extract(envelope, '$.file.name'), '')), lower(?)) > 0)
      ORDER BY received_at DESC, message_id DESC LIMIT ?`, owner, id, time, time, before?.id ?? '', query, query, Math.max(1, Math.min(201, limit)));
    return rows.map(mapRow);
  },
  async byIds(db: SQLiteDatabase | null, owner: string, id: string, ids: string[]): Promise<PlazaMessage[]> {
    const unique = [...new Set(ids)].slice(0, 60);
    if (!unique.length) return [];
    if (nativePlazaPersistence) {
      const rows = JSON.parse(await nativePlazaPersistence.getPlazaMessagesByIds(owner, id, JSON.stringify(unique))) as MessageRow[];
      return rows.map(mapRow);
    }
    assertPlazaDatabase(db);
    const marks = unique.map(() => '?').join(',');
    const rows = await db.getAllAsync<MessageRow>(`SELECT * FROM plaza_messages WHERE owner_id = ? AND plaza_id = ? AND message_id IN (${marks})`, owner, id, ...unique);
    return rows.map(mapRow);
  },
  async replies(db: SQLiteDatabase | null, owner: string, id: string, parentId: string, limit = 100): Promise<PlazaMessage[]> {
    if (nativePlazaPersistence) {
      const rows = JSON.parse(await nativePlazaPersistence.getPlazaReplies(owner, id, parentId, limit)) as MessageRow[];
      return rows.map(mapRow);
    }
    assertPlazaDatabase(db);
    const rows = await db.getAllAsync<MessageRow>(`SELECT * FROM plaza_messages WHERE owner_id = ? AND plaza_id = ? AND reply_to_message_id = ?
      ORDER BY received_at, message_id LIMIT ?`, owner, id, parentId, Math.max(1, Math.min(500, limit)));
    return rows.map(mapRow);
  },
  async likeStats(db: SQLiteDatabase | null, owner: string, id: string): Promise<PlazaLikeStats> {
    if (nativePlazaPersistence) {
      return JSON.parse(await nativePlazaPersistence.getPlazaLikeStats(owner, id)) as PlazaLikeStats;
    }
    assertPlazaDatabase(db);
    const [counts, own] = await Promise.all([
      db.getAllAsync<{ target_message_id: string; count: number }>(`SELECT target_message_id, COUNT(*) AS count FROM plaza_likes
        WHERE owner_id = ? AND plaza_id = ? GROUP BY target_message_id`, owner, id),
      db.getAllAsync<{ target_message_id: string }>('SELECT target_message_id FROM plaza_likes WHERE owner_id = ? AND plaza_id = ? AND mine = 1', owner, id),
    ]);
    return { counts: Object.fromEntries(counts.map((row) => [row.target_message_id, row.count])), mine: own.map((row) => row.target_message_id) };
  },
  async insertLike(db: SQLiteDatabase | null, owner: string, packet: PlazaLikePacket, mine: boolean): Promise<boolean> {
    const native = await mutateNativePlaza('like', { ownerId: owner, plazaId: packet.plazaId, targetMessageId: packet.targetMessageId, likeId: packet.likeId, nickname: packet.nickname, timestamp: packet.timestamp, mine });
    if (native !== null) return native;
    assertPlazaDatabase(db);
    const result = await db.runAsync(`INSERT OR IGNORE INTO plaza_likes(owner_id, plaza_id, target_message_id, like_id, nickname, created_at, mine)
      VALUES (?, ?, ?, ?, ?, ?, ?)`, owner, packet.plazaId, packet.targetMessageId, packet.likeId, packet.nickname, packet.timestamp, mine ? 1 : 0);
    return result.changes > 0;
  },
  async persistIncomingLikeNative(owner: string, packet: PlazaLikePacket): Promise<boolean | null> {
    if (!nativePlazaPersistence) return null;
    return nativePlazaPersistence.persistIncomingPlazaLike(JSON.stringify({ ownerId: owner, ...packet }));
  },
  async removeLike(db: SQLiteDatabase | null, owner: string, id: string, likeId: string): Promise<void> {
    if (await mutateNativePlaza('unlike', { ownerId: owner, plazaId: id, likeId }) !== null) return;
    assertPlazaDatabase(db);
    await db.runAsync('DELETE FROM plaza_likes WHERE owner_id = ? AND plaza_id = ? AND like_id = ? AND mine = 1', owner, id, likeId);
  },
  async insert(db: SQLiteDatabase | null, owner: string, message: PlazaMessage, reading: boolean) {
    if (nativePlazaPersistence) {
      return nativePlazaPersistence.persistPlazaMessage(JSON.stringify({
        ownerId: owner,
        plazaId: message.packet.plazaId,
        messageId: message.packet.messageId,
        envelope: JSON.stringify(message.packet),
        localUri: message.uri,
        mine: message.mine,
        status: message.status,
        receivedAt: message.receivedAt,
        reading,
      }));
    }
    assertPlazaDatabase(db);
    // Inbound duplication, local history, unread and list timestamp are one transaction.
    let inserted = false;
    await db.withExclusiveTransactionAsync(async (tx) => {
      const subscription = await tx.getFirstAsync<{ joined: number }>('SELECT joined FROM plaza_subscriptions WHERE owner_id = ? AND plaza_id = ?', owner, message.packet.plazaId);
      if (!subscription?.joined) {
        if (message.mine) throw new Error('You have left this plaza.');
        return;
      }
      const replyTo = message.packet.type === 'message' ? message.packet.quote?.messageId ?? null : null;
      const result = await tx.runAsync(`INSERT OR IGNORE INTO plaza_messages
        (owner_id, plaza_id, message_id, envelope, local_uri, mine, status, received_at, reply_to_message_id, reply_count) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0)`,
      owner, message.packet.plazaId, message.packet.messageId, JSON.stringify(message.packet), message.uri,
      message.mine ? 1 : 0, message.status, message.receivedAt, replyTo);
      inserted = result.changes > 0;
      if (inserted) {
        if (replyTo) {
          await tx.runAsync(`UPDATE plaza_messages SET reply_count = reply_count + 1
            WHERE owner_id = ? AND plaza_id = ? AND message_id = ?`, owner, message.packet.plazaId, replyTo);
        }
        const existingReplies = await tx.getFirstAsync<{ count: number }>(`SELECT COUNT(*) AS count FROM plaza_messages
          WHERE owner_id = ? AND plaza_id = ? AND reply_to_message_id = ?`, owner, message.packet.plazaId, message.packet.messageId);
        if (existingReplies?.count) await tx.runAsync(`UPDATE plaza_messages SET reply_count = ?
          WHERE owner_id = ? AND plaza_id = ? AND message_id = ?`, existingReplies.count, owner, message.packet.plazaId, message.packet.messageId);
        await tx.runAsync(`UPDATE plaza_subscriptions SET updated_at = ?, unread = unread + ?
          WHERE owner_id = ? AND plaza_id = ?`, message.receivedAt, !message.mine && !reading ? 1 : 0, owner, message.packet.plazaId);
      }
    });
    return inserted;
  },
  async status(db: SQLiteDatabase | null, owner: string, id: string, status: PlazaMessage['status']) {
    if (await mutateNativePlaza('status', { ownerId: owner, messageId: id, status }) !== null) return;
    assertPlazaDatabase(db);
    await db.runAsync('UPDATE plaza_messages SET status = ? WHERE owner_id = ? AND message_id = ?', status, owner, id);
  },
  async recoverInterrupted(db: SQLiteDatabase | null, owner: string) {
    // Never replay a send after restart: UDP "send once" is a product guarantee.
    if (nativePlazaPersistence) {
      await nativePlazaPersistence.recoverPlazaInterrupted(owner);
      return;
    }
    assertPlazaDatabase(db);
    await db.runAsync("UPDATE plaza_messages SET status = 'failed' WHERE owner_id = ? AND status = 'sending'", owner);
  },
  async clear(db: SQLiteDatabase | null, owner: string, id: string) {
    if (nativePlazaPersistence) {
      await nativePlazaPersistence.clearPlazaMessagesAndRemoveFiles(owner, id);
      return [];
    }
    assertPlazaDatabase(db);
    const rows = await db.getAllAsync<{ local_uri: string }>('SELECT local_uri FROM plaza_messages WHERE owner_id = ? AND plaza_id = ? AND local_uri IS NOT NULL', owner, id);
    await db.withExclusiveTransactionAsync(async (tx) => {
      await tx.runAsync('DELETE FROM plaza_messages WHERE owner_id = ? AND plaza_id = ?', owner, id);
      await tx.runAsync('UPDATE plaza_subscriptions SET unread = 0 WHERE owner_id = ? AND plaza_id = ?', owner, id);
    });
    return rows.map((r) => r.local_uri);
  },
};
