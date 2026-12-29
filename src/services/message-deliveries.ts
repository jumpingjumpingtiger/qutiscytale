import type { SQLiteDatabase } from 'expo-sqlite';

import { repo } from '@/db/repository';
import type { DeliveryRecipientStatus, MessageDelivery, RejectReasonCode } from '@/types/protocol';
import { sha256Hex } from '@/utils/crypto';

/** agent.14 §6: exponential backoff base / cap / max attempts before give-up. */
export const DELIVERY_BACKOFF_BASE_MS = 2_000;
export const DELIVERY_BACKOFF_CAP_MS = 5 * 60_000;
// Attempts are bounded by the delivery deadline. Discovery can trigger a retry immediately.
export const DELIVERY_MAX_ATTEMPTS = Number.MAX_SAFE_INTEGER;
export const ACK_REQUEST_AFTER_ATTEMPTS = 3;
/** File metadata is known delivered; poll only for the final verified-file receipt. */
export const FILE_RECEIPT_PROBE_MS = 30_000;
export const TEXT_DELIVERY_MAX_AGE_MS = 30 * 24 * 60 * 60_000;
export const FILE_DELIVERY_MAX_AGE_MS = 7 * 24 * 60 * 60_000;

export function receiptTokenForCiphertext(ciphertext: string): string {
  return sha256Hex(`qc-receipt-v3|${ciphertext}`);
}

export const DELIVERY_UPSERT_SQL = `INSERT INTO message_deliveries
  (message_id, recipient_identity_id, status, reason_code, attempt_count,
   last_attempt_at, next_attempt_at, backfill, sealed_ciphertext, receipt_token, created_at)
 VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
 ON CONFLICT(message_id, recipient_identity_id) DO UPDATE SET
   status = CASE
     WHEN message_deliveries.status IN ('received','delivered','rejected') THEN message_deliveries.status
     WHEN excluded.status IN ('received','delivered','rejected') THEN excluded.status
     WHEN message_deliveries.status = 'descriptor_received' THEN message_deliveries.status
     ELSE excluded.status
   END,
   reason_code = CASE
     WHEN message_deliveries.status IN ('received','delivered','rejected','descriptor_received') THEN message_deliveries.reason_code
     ELSE excluded.reason_code
   END,
   attempt_count = CASE
     WHEN message_deliveries.status IN ('received','delivered','rejected','descriptor_received') THEN message_deliveries.attempt_count
     ELSE excluded.attempt_count
   END,
   last_attempt_at = CASE
     WHEN message_deliveries.status IN ('received','delivered','rejected','descriptor_received') THEN message_deliveries.last_attempt_at
     ELSE excluded.last_attempt_at
   END,
   next_attempt_at = CASE
     WHEN message_deliveries.status IN ('received','delivered','rejected','descriptor_received') THEN message_deliveries.next_attempt_at
     ELSE excluded.next_attempt_at
   END,
   backfill = CASE
     WHEN message_deliveries.status IN ('received','delivered','rejected','descriptor_received') THEN message_deliveries.backfill
     ELSE excluded.backfill
   END,
   sealed_ciphertext = COALESCE(message_deliveries.sealed_ciphertext, excluded.sealed_ciphertext),
   receipt_token = COALESCE(message_deliveries.receipt_token, excluded.receipt_token)`;

export function nextBackoffMs(attemptCount: number): number {
  if (attemptCount < 10) return Math.min(DELIVERY_BACKOFF_CAP_MS, DELIVERY_BACKOFF_BASE_MS * 2 ** Math.max(0, attemptCount));
  return attemptCount < 16 ? 60 * 60_000 : 6 * 60 * 60_000;
}

export async function upsertDelivery(
  db: SQLiteDatabase,
  delivery: MessageDelivery
): Promise<void> {
  if (await repo.upsertDelivery({ db, delivery })) return;
  await db.runAsync(
    DELIVERY_UPSERT_SQL,
    [
      delivery.messageId,
      delivery.recipientIdentityId,
      delivery.status,
      delivery.reasonCode,
      delivery.attemptCount,
      delivery.lastAttemptAt,
      delivery.nextAttemptAt,
      delivery.backfill ? 1 : 0,
      delivery.sealedCiphertext ?? null,
      delivery.receiptToken ?? null,
      delivery.createdAt,
    ]
  );
}

/** Read the current recipient row after entering its ratchet lane, never use a stale scheduler snapshot. */
export async function getDelivery(
  db: SQLiteDatabase,
  messageId: string,
  recipientIdentityId: string
): Promise<MessageDelivery | null> {
  const native = await repo.getDelivery(messageId, recipientIdentityId);
  if (native !== undefined) return native ? mapDelivery(JSON.parse(native) as Record<string, unknown>) : null;
  const row = await db.getFirstAsync<Record<string, unknown>>(
    `SELECT * FROM message_deliveries WHERE message_id = ? AND recipient_identity_id = ?`,
    messageId,
    recipientIdentityId
  );
  return row ? mapDelivery(row) : null;
}

/** Persist before network I/O so a retry never advances the same ratchet twice. */
export async function setDeliverySealedCiphertext(params: {
  db: SQLiteDatabase;
  messageId: string;
  recipientIdentityId: string;
  sealedCiphertext: string;
}): Promise<void> {
  if (await repo.setDeliverySealedCiphertext({
    ...params,
    receiptToken: receiptTokenForCiphertext(params.sealedCiphertext),
  })) return;
  await params.db.runAsync(
    `UPDATE message_deliveries
     SET sealed_ciphertext = ?, receipt_token = ?, reason_code = NULL
     WHERE message_id = ? AND recipient_identity_id = ?`,
    params.sealedCiphertext,
    receiptTokenForCiphertext(params.sealedCiphertext),
    params.messageId,
    params.recipientIdentityId
  );
}

/** Commit the exact message wire and its recipient retry/receipt state together before transport I/O. */
export async function persistSealedDelivery(params: {
  db: SQLiteDatabase;
  messageId: string;
  recipientIdentityId: string;
  sealedCiphertext: string;
}): Promise<void> {
  const receiptToken = receiptTokenForCiphertext(params.sealedCiphertext);
  if (await repo.persistSealedDelivery({ ...params, receiptToken })) return;
  await params.db.withTransactionAsync(async () => {
    await params.db.runAsync(`UPDATE messages SET ciphertext = ? WHERE message_id = ? AND is_outgoing = 1`, params.sealedCiphertext, params.messageId);
    await params.db.runAsync(
      `UPDATE message_deliveries SET sealed_ciphertext = ?, receipt_token = ?, reason_code = NULL WHERE message_id = ? AND recipient_identity_id = ?`,
      params.sealedCiphertext,
      receiptToken,
      params.messageId,
      params.recipientIdentityId
    );
  });
}

export async function listOpenDeliveries(
  db: SQLiteDatabase,
  messageId?: string
): Promise<MessageDelivery[]> {
  const native = await repo.listOpenDeliveries(messageId);
  if (native !== undefined) return (JSON.parse(native) as Record<string, unknown>[]).map(mapDelivery);
  const rows = messageId
    ? await db.getAllAsync<Record<string, unknown>>(
        `SELECT * FROM message_deliveries
         WHERE message_id = ? AND status IN ('pending','sent','descriptor_received','paused','failed_give_up_for_now')
         ORDER BY created_at ASC`,
        messageId
      )
    : await db.getAllAsync<Record<string, unknown>>(
        `SELECT * FROM message_deliveries
         WHERE status IN ('pending','sent','descriptor_received','paused','failed_give_up_for_now')
         ORDER BY created_at ASC`
      );
  return rows.map(mapDelivery);
}

/** Rows due for retry for a peer (pending/paused, next_attempt_at reached). */
export async function listDueDeliveriesForPeer(
  db: SQLiteDatabase,
  recipientIdentityId: string,
  now = Date.now()
): Promise<MessageDelivery[]> {
  const native = await repo.listDueDeliveriesForPeer(recipientIdentityId, now);
  if (native !== undefined) return (JSON.parse(native) as Record<string, unknown>[]).map(mapDelivery);
  const rows = await db.getAllAsync<Record<string, unknown>>(
    `SELECT * FROM message_deliveries
     WHERE recipient_identity_id = ?
       AND status IN ('pending','paused')
       AND (next_attempt_at IS NULL OR next_attempt_at <= ?)
     ORDER BY created_at ASC`,
    [recipientIdentityId, now]
  );
  return rows.map(mapDelivery);
}

/**
 * BUG-31: peer came back on a new host:port — clear backoff so queued rows
 * retry immediately instead of waiting up to DELIVERY_BACKOFF_CAP_MS.
 * BUG-36: also demote stuck `sent` (awaiting ACK) back to pending so we can
 * re-send / ack-request after the peer returns to the foreground.
 */
export async function forceDueDeliveriesForPeer(
  db: SQLiteDatabase,
  recipientIdentityId: string
): Promise<number> {
  const native = await repo.forceDueDeliveriesForPeer(recipientIdentityId);
  if (native !== null) return native;
  const result = await db.runAsync(
    `UPDATE message_deliveries
     SET next_attempt_at = NULL, status = 'pending'
     WHERE recipient_identity_id = ?
       AND (status IN ('pending','paused','sent') OR (status = 'failed_give_up_for_now' AND reason_code IS NULL))
       AND message_id IN (SELECT message_id FROM messages WHERE is_outgoing = 1 AND
         COALESCE(retry_until, created_at + CASE WHEN message_type = 'file' THEN ? ELSE ? END) > ?)`,
    recipientIdentityId, FILE_DELIVERY_MAX_AGE_MS, TEXT_DELIVERY_MAX_AGE_MS, Date.now()
  );
  return result.changes ?? 0;
}

/** BUG-36: deliveries that TCP-sent but never got a delivered ACK. */
export async function listSentAwaitingAckForPeer(
  db: SQLiteDatabase,
  recipientIdentityId: string,
  olderThanMs = 2_000,
  now = Date.now()
): Promise<MessageDelivery[]> {
  const native = await repo.listSentAwaitingAckForPeer(recipientIdentityId, now - olderThanMs);
  if (native !== undefined) return (JSON.parse(native) as Record<string, unknown>[]).map(mapDelivery);
  const rows = await db.getAllAsync<Record<string, unknown>>(
    `SELECT * FROM message_deliveries
     WHERE recipient_identity_id = ?
       AND status = 'sent'
       AND (last_attempt_at IS NULL OR last_attempt_at <= ?)
     ORDER BY created_at ASC`,
    recipientIdentityId,
    now - olderThanMs
  );
  return rows.map(mapDelivery);
}

/** Return a small stale `sent` window to the retry queue in one native write. */
export async function demoteStuckSentDeliveriesForPeer(
  db: SQLiteDatabase,
  recipientIdentityId: string,
  olderThanMs = 2_000,
  limit = 4,
  now = Date.now()
): Promise<number> {
  const native = await repo.demoteStuckSentDeliveriesForPeer(recipientIdentityId, now - olderThanMs, limit);
  if (native !== null) return native;
  const stuck = await listSentAwaitingAckForPeer(db, recipientIdentityId, olderThanMs, now);
  let changed = 0;
  for (const row of stuck.slice(0, Math.max(0, limit))) {
    await upsertDelivery(db, { ...row, status: 'pending', nextAttemptAt: null });
    changed += 1;
  }
  return changed;
}

/** File descriptors already arrived; ask periodically for the final hash-verified receipt. */
export async function listFileCompletionsAwaitingAckForPeer(
  db: SQLiteDatabase,
  recipientIdentityId: string,
  now = Date.now()
): Promise<MessageDelivery[]> {
  const native = await repo.listFileCompletionsAwaitingAckForPeer(recipientIdentityId, now);
  if (native !== undefined) return (JSON.parse(native) as Record<string, unknown>[]).map(mapDelivery);
  const rows = await db.getAllAsync<Record<string, unknown>>(
    `SELECT d.* FROM message_deliveries d
       INNER JOIN messages m ON m.message_id = d.message_id
     WHERE d.recipient_identity_id = ?
       AND d.status = 'descriptor_received'
       AND m.message_type = 'file'
       AND (d.next_attempt_at IS NULL OR d.next_attempt_at <= ?)
     ORDER BY d.created_at ASC`,
    recipientIdentityId,
    now
  );
  return rows.map(mapDelivery);
}

export async function deferFileCompletionProbe(params: {
  db: SQLiteDatabase;
  messageId: string;
  recipientIdentityId: string;
}): Promise<void> {
  if (await repo.deferFileCompletionProbe(params)) return;
  const now = Date.now();
  await params.db.runAsync(
    `UPDATE message_deliveries
       SET last_attempt_at = ?, next_attempt_at = ?
     WHERE message_id = ? AND recipient_identity_id = ? AND status = 'descriptor_received'`,
    now,
    now + FILE_RECEIPT_PROBE_MS,
    params.messageId,
    params.recipientIdentityId
  );
}

/** Wall-clock terminal bound in addition to the online-attempt limit. */
export async function expireStaleDeliveries(
  db: SQLiteDatabase,
  now = Date.now()
): Promise<void> {
  if (await repo.expireStaleDeliveries({
    db,
    textCutoff: now - TEXT_DELIVERY_MAX_AGE_MS,
    fileCutoff: now - FILE_DELIVERY_MAX_AGE_MS,
  })) return;
  await db.runAsync(
    `UPDATE message_deliveries
        SET status = 'failed_give_up_for_now', reason_code = 'expired', next_attempt_at = NULL
      WHERE (status IN ('pending','sent','descriptor_received','paused') OR
        (status = 'failed_give_up_for_now' AND reason_code IS NULL))
        AND message_id IN (
          SELECT message_id FROM messages
           WHERE is_outgoing = 1 AND
             COALESCE(retry_until, created_at + CASE WHEN message_type = 'file' THEN ? ELSE ? END) <= ?
        )`,
    FILE_DELIVERY_MAX_AGE_MS, TEXT_DELIVERY_MAX_AGE_MS, now
  );
  await db.runAsync(
    `UPDATE messages
        SET delivery_status = 'failed'
      WHERE is_outgoing = 1
        AND delivery_status IN ('pending','sent','delivering','paused')
        AND EXISTS (
          SELECT 1 FROM message_deliveries d
           WHERE d.message_id = messages.message_id
             AND d.reason_code = 'expired'
        )
        AND NOT EXISTS (SELECT 1 FROM message_deliveries d WHERE d.message_id = messages.message_id
          AND d.status IN ('pending','paused','sent','descriptor_received'))`
  );
}

/** @deprecated use listDueDeliveriesForPeer */
export async function listPendingDeliveriesForPeer(
  db: SQLiteDatabase,
  recipientIdentityId: string
): Promise<MessageDelivery[]> {
  return listDueDeliveriesForPeer(db, recipientIdentityId);
}

export async function markDeliveryStatus(params: {
  db: SQLiteDatabase;
  messageId: string;
  recipientIdentityId: string;
  status: DeliveryRecipientStatus;
  reasonCode?: RejectReasonCode | null;
}): Promise<void> {
  if (await repo.markDeliveryStatus(params)) return;
  const now = Date.now();
  const nextAttemptAt =
    params.status === 'descriptor_received' ? now + FILE_RECEIPT_PROBE_MS : null;
  await params.db.runAsync(
    `UPDATE message_deliveries
     SET status = ?, reason_code = COALESCE(?, reason_code), last_attempt_at = ?,
         next_attempt_at = ?,
         attempt_count = attempt_count + CASE WHEN ? IN ('sent','pending') THEN 1 ELSE 0 END
     WHERE message_id = ? AND recipient_identity_id = ?
       AND (
         ? <> 'descriptor_received'
         OR status NOT IN ('received','delivered','rejected')
       )`,
    params.status,
    params.reasonCode ?? null,
    now,
    nextAttemptAt,
    params.status,
    params.messageId,
    params.recipientIdentityId,
    params.status
  );
}

export function mapDelivery(row: Record<string, unknown>): MessageDelivery {
  return {
    messageId: row.message_id as string,
    recipientIdentityId: row.recipient_identity_id as string,
    status: row.status as DeliveryRecipientStatus,
    reasonCode: (row.reason_code as RejectReasonCode | null) ?? null,
    attemptCount: (row.attempt_count as number) ?? 0,
    lastAttemptAt: (row.last_attempt_at as number | null) ?? null,
    nextAttemptAt: (row.next_attempt_at as number | null) ?? null,
    backfill: Boolean(row.backfill),
    sealedCiphertext: (row.sealed_ciphertext as string | null) ?? null,
    receiptToken: (row.receipt_token as string | null) ?? null,
    createdAt: row.created_at as number,
  };
}
