import type { SQLiteDatabase } from 'expo-sqlite';

import { repo } from '@/db/repository';
import { dismissActivityNoticesByKindKey, expireIncomingFriendRequestsNative } from '@/services/activity-notices';

/** FEAT-02: unanswered friend request expires after this wall-clock window. */
export const FRIEND_REQUEST_TTL_MS = 10 * 60 * 1000;

/** Stable start time for an incoming request (set when status → incoming). */
export function incomingFriendRequestStartedAt(contact: {
  updatedAt?: number | null;
  createdAt?: number | null;
}): number {
  return contact.updatedAt || contact.createdAt || 0;
}

export function isIncomingFriendRequestExpired(
  contact: { status: string; updatedAt?: number | null; createdAt?: number | null },
  now = Date.now()
): boolean {
  if (contact.status !== 'incoming') return false;
  const started = incomingFriendRequestStartedAt(contact);
  if (!started) return false;
  return now - started > FRIEND_REQUEST_TTL_MS;
}

/**
 * Receiver side: drop stale `incoming` contacts + banners so an expired
 * request is no longer actionable (matches sender Pending→Resend clock).
 */
export async function expireStaleIncomingFriendRequests(
  db: SQLiteDatabase,
  now = Date.now()
): Promise<number> {
  const nativeCount = await expireIncomingFriendRequestsNative(now);
  if (nativeCount !== null) return nativeCount;
  const contacts = await repo.listContacts(db);
  let n = 0;
  for (const c of contacts) {
    if (!isIncomingFriendRequestExpired(c, now)) continue;
    await repo.upsertContact(db, {
      ...c,
      status: 'discovered',
      // Keep updatedAt as the original request time so diagnostics stay stable;
      // discovery will not bump it (see upsertDiscoveredContact).
      updatedAt: c.updatedAt || now,
    });
    await dismissActivityNoticesByKindKey(db, 'friend_incoming', c.identityId);
    n += 1;
  }
  return n;
}
