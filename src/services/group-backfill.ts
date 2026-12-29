import type { SQLiteDatabase } from 'expo-sqlite';

import { repo } from '@/db/repository';
import { upsertDelivery } from '@/services/message-deliveries';

/** How many of our most recent own group messages to backfill to a newcomer. */
const BACKFILL_LIMIT = 100;

function normId(id: string): string {
  return id.trim().toLowerCase();
}

/**
 * BUG-18 / BUG-20: when we learn a group member we didn't know about yet (via a
 * roster sync or anti-entropy projection), our own earlier group messages were
 * never fanned out to them — at send time they weren't in our roster, so no
 * per-recipient delivery row was ever created, and nothing later retried. The
 * result: a message shows "delivered" for us but the newcomer never receives it
 * (observed as HB1 reaching A but not C).
 *
 * Fix: for each of OUR OWN recent outgoing messages in this group, enqueue a
 * pending `backfill` delivery row targeting the new member (unless one already
 * exists). The normal outbox flush (`flushOpenDeliveries`) then reseals and
 * delivers them once the member is reachable. We can only backfill our own
 * messages — other authors' copies are signed with their identity key, so each
 * device is responsible for backfilling the messages it authored.
 */
export async function backfillOwnGroupMessagesToMember(
  db: SQLiteDatabase,
  groupId: string,
  memberId: string
): Promise<number> {
  if (!groupId || !memberId) return 0;

  const nativeCount = await repo.backfillOwnGroupMessagesToMember(groupId, memberId, BACKFILL_LIMIT);
  if (nativeCount !== null) return nativeCount;

  // Semantics guard: only re-deliver messages the member was actually entitled
  // to — i.e. sent at/after we recorded them as a member. A message sent before
  // this member existed in our roster must NOT be pushed to them (no leaking of
  // pre-join group history to a later joiner). `joinedAt` is our local record of
  // when we learned/added them.
  const memberRow = await db.getFirstAsync<{ joined_at: number }>(
    `SELECT joined_at FROM group_members WHERE group_id = ? AND identity_id = ?`,
    groupId,
    memberId
  );
  const memberJoinedAt = memberRow?.joined_at ?? Number.MAX_SAFE_INTEGER;

  const rows = await db.getAllAsync<{
    message_id: string;
    sender_identity_id: string;
    created_at: number;
  }>(
    `SELECT message_id, sender_identity_id, created_at
       FROM messages
      WHERE group_id = ? AND is_outgoing = 1 AND COALESCE(ciphertext, '') != '' AND created_at >= ?
      ORDER BY created_at DESC
      LIMIT ?`,
    [groupId, memberJoinedAt, BACKFILL_LIMIT]
  );
  if (rows.length === 0) return 0;

  // Our own messages → author is self; never backfill to the author.
  const selfId = rows[0].sender_identity_id;
  if (normId(memberId) === normId(selfId)) return 0;

  let enqueued = 0;
  for (const r of rows) {
    const existing = await db.getFirstAsync<{ one: number }>(
      `SELECT 1 AS one FROM message_deliveries
        WHERE message_id = ? AND recipient_identity_id = ?`,
      r.message_id,
      memberId
    );
    if (existing) continue;
    await upsertDelivery(db, {
      messageId: r.message_id,
      recipientIdentityId: memberId,
      status: 'pending',
      reasonCode: null,
      attemptCount: 0,
      lastAttemptAt: null,
      nextAttemptAt: null,
      backfill: true,
      createdAt: r.created_at,
    });
    enqueued += 1;
  }
  return enqueued;
}

/** Batch newly learned group members so Android can query and enqueue within one native transaction. */
export async function backfillOwnGroupMessagesToMembers(
  db: SQLiteDatabase,
  selfIdentityId: string,
  groupId: string,
  memberIds: string[],
): Promise<number> {
  const targets = [...new Set(memberIds.map(normId).filter(Boolean))];
  if (!selfIdentityId || !groupId || targets.length === 0) return 0;
  const nativeCount = await repo.backfillOwnGroupMessagesToMembers(selfIdentityId, groupId, targets, BACKFILL_LIMIT);
  if (nativeCount !== null) return nativeCount;
  let total = 0;
  for (const memberId of targets) total += await backfillOwnGroupMessagesToMember(db, groupId, memberId);
  return total;
}
