import type { SQLiteDatabase } from 'expo-sqlite';
import { requireNativeModule } from 'expo';
import { Platform } from 'react-native';

import { ensureActivityNoticesTable } from '@/db/schema';
import { repo } from '@/db/repository';
import { createMessageId } from '@/utils/ids';

type NativeActivityNoticeStore = {
  listOpenActivityNotices: (tab: ActivityNoticeTab | null) => Promise<string>;
  countOpenActivityNotices: () => Promise<string>;
  getActivityNoticeSnapshot: () => Promise<string>;
  upsertActivityNotice: (raw: string, resurrect: boolean) => Promise<void>;
  dismissActivityNotice: (id: string, groupId: string | null) => Promise<void>;
  dismissActivityNoticeAndGetSnapshot: (id: string) => Promise<string>;
  expireIncomingFriendRequests: (cutoff: number, now: number) => Promise<number>;
  syncGroupJoinIncomingNotices: (groupId: string, now: number) => Promise<number>;
  syncFriendActivityNotice: (kind: 'friend_incoming' | 'friend_accepted', peerIdentityId: string, now: number) => Promise<void>;
  recordGroupJoinedActivityNotice: (groupId: string, now: number) => Promise<number>;
};

export async function expireIncomingFriendRequestsNative(now: number): Promise<number | null> {
  if (!nativeActivityNoticeStore) return null;
  return nativeActivityNoticeStore.expireIncomingFriendRequests(now - 10 * 60 * 1000, now);
}
const nativeActivityNoticeStore = Platform.OS === 'android'
  ? requireNativeModule<NativeActivityNoticeStore>('ChatThread')
  : null;

export type ActivityNoticeKind =
  | 'friend_incoming'
  | 'friend_accepted'
  | 'group_join_incoming'
  | 'group_joined';

export type ActivityNoticeTab = 'contacts' | 'groups';

export type ActivityNotice = {
  id: string;
  kind: ActivityNoticeKind;
  tab: ActivityNoticeTab;
  title: string;
  body: string;
  peerIdentityId: string | null;
  groupId: string | null;
  createdAt: number;
  dismissedAt: number | null;
};

export type ActivityNoticeSnapshot = {
  notices: ActivityNotice[];
  counts: { contacts: number; groups: number };
  chatsUnread: number;
  /** Joined Plaza unread total, kept as one scalar across the app/provider bridge. */
  plazaUnread: number | null;
};

export function parseActivityNoticeSnapshot(raw: string): {
  notices: ActivityNotice[];
  counts: { contacts: number; groups: number };
  chatsUnread: number;
  plazaUnread: number | null;
} {
  const snapshot = JSON.parse(raw) as {
    notices: Record<string, unknown>[];
    counts: { contacts: number; groups: number };
    chatsUnread: number;
    plazaUnread?: number;
  };
  return {
    ...snapshot,
    plazaUnread: Number.isFinite(snapshot.plazaUnread) ? Number(snapshot.plazaUnread) : null,
    notices: snapshot.notices.map(mapRow),
  };
}

async function sumJoinedPlazaUnread(db: SQLiteDatabase): Promise<number> {
  const row = await db.getFirstAsync<{ total: number | null }>(
    `SELECT COALESCE(SUM(unread), 0) AS total FROM plaza_subscriptions
     WHERE joined = 1 AND owner_id = (SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1)`
  );
  return Number(row?.total ?? 0);
}

function mapRow(row: Record<string, unknown>): ActivityNotice {
  return {
    id: row.id as string,
    kind: row.kind as ActivityNoticeKind,
    tab: row.tab as ActivityNoticeTab,
    title: row.title as string,
    body: row.body as string,
    peerIdentityId: (row.peer_identity_id as string | null) ?? null,
    groupId: (row.group_id as string | null) ?? null,
    createdAt: row.created_at as number,
    dismissedAt: (row.dismissed_at as number | null) ?? null,
  };
}

export async function getActivityNoticeSnapshot(db: SQLiteDatabase): Promise<{
  notices: ActivityNotice[];
  counts: { contacts: number; groups: number };
  chatsUnread: number;
  plazaUnread: number;
}> {
  if (nativeActivityNoticeStore) {
    // A present Android native reader is authoritative. Surface its failure to
    // the caller rather than hiding a broken notice store behind independent
    // Expo-SQLite notice/unread reads; the scalar query remains only for older
    // native snapshots that predate Plaza unread in this payload.
    const snapshot = parseActivityNoticeSnapshot(await nativeActivityNoticeStore.getActivityNoticeSnapshot());
    return { ...snapshot, plazaUnread: snapshot.plazaUnread ?? await sumJoinedPlazaUnread(db) };
  }
  const [noticesResult, countsResult, unreadResult, plazaUnreadResult] = await Promise.allSettled([
    listOpenActivityNotices(db),
    countOpenNoticesByTab(db),
    repo.sumUnreadMessages(db),
    sumJoinedPlazaUnread(db),
  ]);
  return {
    notices: noticesResult.status === 'fulfilled' ? noticesResult.value : [],
    counts: countsResult.status === 'fulfilled' ? countsResult.value : { contacts: 0, groups: 0 },
    chatsUnread: unreadResult.status === 'fulfilled' ? unreadResult.value : 0,
    plazaUnread: plazaUnreadResult.status === 'fulfilled' ? plazaUnreadResult.value : 0,
  };
}

/** Stable id so the same pending request doesn't spam duplicate banners. */
export function noticeIdFor(kind: ActivityNoticeKind, key: string): string {
  return `${kind}:${key}`;
}

export async function upsertActivityNotice(
  db: SQLiteDatabase,
  notice: Omit<ActivityNotice, 'dismissedAt'> & { dismissedAt?: number | null },
  /**
   * UI-07 / dup-badge: when `false`, an existing (possibly already-dismissed)
   * notice with the same id is left untouched — it will NOT be un-dismissed.
   * One-shot info notices (e.g. "You joined X") must not resurrect when the
   * triggering frame is retransmitted/re-processed. Actionable notices that
   * represent a genuinely re-raised request may still resurrect (default true).
   */
  resurrect: boolean = true
): Promise<void> {
  if (nativeActivityNoticeStore) {
    await nativeActivityNoticeStore.upsertActivityNotice(JSON.stringify(notice), resurrect);
    return;
  }
  await ensureActivityNoticesTable(db);
  if (!resurrect) {
    await db.runAsync(
      `INSERT INTO activity_notices
        (id, kind, tab, title, body, peer_identity_id, group_id, created_at, dismissed_at)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, NULL)
       ON CONFLICT(id) DO NOTHING`,
      notice.id,
      notice.kind,
      notice.tab,
      notice.title,
      notice.body,
      notice.peerIdentityId,
      notice.groupId,
      notice.createdAt
    );
    return;
  }
  await db.runAsync(
    `INSERT INTO activity_notices
      (id, kind, tab, title, body, peer_identity_id, group_id, created_at, dismissed_at)
     VALUES (?, ?, ?, ?, ?, ?, ?, ?, NULL)
     ON CONFLICT(id) DO UPDATE SET
       title = excluded.title,
       body = excluded.body,
       peer_identity_id = excluded.peer_identity_id,
       group_id = excluded.group_id,
       created_at = excluded.created_at,
       dismissed_at = NULL`,
    notice.id,
    notice.kind,
    notice.tab,
    notice.title,
    notice.body,
    notice.peerIdentityId,
    notice.groupId,
    notice.createdAt
  );
}

export async function listOpenActivityNotices(
  db: SQLiteDatabase,
  tab?: ActivityNoticeTab
): Promise<ActivityNotice[]> {
  if (nativeActivityNoticeStore) {
    return (JSON.parse(await nativeActivityNoticeStore.listOpenActivityNotices(tab ?? null)) as Record<string, unknown>[]).map(mapRow);
  }
  await ensureActivityNoticesTable(db);
  const rows = tab
    ? await db.getAllAsync<Record<string, unknown>>(
        `SELECT * FROM activity_notices
         WHERE dismissed_at IS NULL AND tab = ?
         ORDER BY created_at DESC`,
        tab
      )
    : await db.getAllAsync<Record<string, unknown>>(
        `SELECT * FROM activity_notices
         WHERE dismissed_at IS NULL
         ORDER BY created_at DESC`
      );
  return rows.map(mapRow);
}

export async function dismissActivityNotice(
  db: SQLiteDatabase,
  id: string
): Promise<void> {
  if (nativeActivityNoticeStore) {
    await nativeActivityNoticeStore.dismissActivityNotice(id, null);
    return;
  }
  await ensureActivityNoticesTable(db);
  await db.runAsync(
    `UPDATE activity_notices SET dismissed_at = ? WHERE id = ?`,
    Date.now(),
    id
  );
}

/** Android dismiss + refreshed notice/badge state in one native SQLite transaction. */
export async function dismissActivityNoticeAndGetSnapshot(
  db: SQLiteDatabase,
  id: string
): Promise<ActivityNoticeSnapshot | null> {
  if (nativeActivityNoticeStore) {
    return parseActivityNoticeSnapshot(await nativeActivityNoticeStore.dismissActivityNoticeAndGetSnapshot(id));
  }
  await dismissActivityNotice(db, id);
  return null;
}

export async function dismissActivityNoticesByKindKey(
  db: SQLiteDatabase,
  kind: ActivityNoticeKind,
  key: string
): Promise<void> {
  await dismissActivityNotice(db, noticeIdFor(kind, key));
}

/** Drop all open banners tied to a group (e.g. after leave). */
export async function dismissActivityNoticesForGroup(
  db: SQLiteDatabase,
  groupId: string
): Promise<void> {
  if (nativeActivityNoticeStore) {
    await nativeActivityNoticeStore.dismissActivityNotice('', groupId);
    return;
  }
  await ensureActivityNoticesTable(db);
  const now = Date.now();
  await db.runAsync(
    `UPDATE activity_notices SET dismissed_at = ?
     WHERE group_id = ? AND dismissed_at IS NULL`,
    now,
    groupId
  );
}

export async function recordFriendIncomingNotice(params: {
  db: SQLiteDatabase;
  peerIdentityId: string;
  nickname: string;
}): Promise<void> {
  await upsertActivityNotice(params.db, {
    id: noticeIdFor('friend_incoming', params.peerIdentityId),
    kind: 'friend_incoming',
    tab: 'contacts',
    title: `${params.nickname} wants to be friends`,
    body: 'Accept or reject in Contacts.',
    peerIdentityId: params.peerIdentityId,
    groupId: null,
    createdAt: Date.now(),
  });
}

export async function recordFriendAcceptedNotice(params: {
  db: SQLiteDatabase;
  peerIdentityId: string;
  nickname: string;
}): Promise<void> {
  await upsertActivityNotice(params.db, {
    id: noticeIdFor('friend_accepted', params.peerIdentityId),
    kind: 'friend_accepted',
    tab: 'contacts',
    title: `${params.nickname} accepted your friend request`,
    body: 'Tap to start chatting.',
    peerIdentityId: params.peerIdentityId,
    groupId: null,
    createdAt: Date.now(),
  });
}

/** Persist the correct local contact label and friend notice with one Android native call. */
export async function syncFriendActivityNotice(
  db: SQLiteDatabase,
  kind: 'friend_incoming' | 'friend_accepted',
  peerIdentityId: string,
): Promise<void> {
  const now = Date.now();
  if (nativeActivityNoticeStore) {
    await nativeActivityNoticeStore.syncFriendActivityNotice(kind, peerIdentityId, now);
    return;
  }
  const contact = await repo.getContact(db, peerIdentityId);
  const nickname = contact?.remark || contact?.nickname || peerIdentityId.slice(0, 8);
  if (kind === 'friend_incoming') {
    await recordFriendIncomingNotice({ db, peerIdentityId, nickname });
  } else {
    await recordFriendAcceptedNotice({ db, peerIdentityId, nickname });
  }
}

export async function recordGroupJoinIncomingNotice(params: {
  db: SQLiteDatabase;
  groupId: string;
  groupName: string;
  requesterIdentityId: string;
  nickname: string;
}): Promise<void> {
  await upsertActivityNotice(params.db, {
    id: noticeIdFor(
      'group_join_incoming',
      `${params.groupId}:${params.requesterIdentityId}`
    ),
    kind: 'group_join_incoming',
    tab: 'groups',
    title: `${params.nickname} wants to join “${params.groupName}”`,
    body: 'Open Members to approve or deny.',
    peerIdentityId: params.requesterIdentityId,
    groupId: params.groupId,
    createdAt: Date.now(),
  });
}

/** Refresh all actionable requests for a group; Android reads and upserts in one native transaction. */
export async function syncGroupJoinIncomingNotices(
  db: SQLiteDatabase,
  groupId: string,
): Promise<number> {
  const now = Date.now();
  if (nativeActivityNoticeStore) {
    return nativeActivityNoticeStore.syncGroupJoinIncomingNotices(groupId, now);
  }
  const [group, requests] = await Promise.all([
    repo.getGroup(db, groupId),
    repo.listGroupJoinRequests(db, groupId),
  ]);
  for (const request of requests) {
    await recordGroupJoinIncomingNotice({
      db,
      groupId,
      groupName: group?.groupName ?? groupId.slice(0, 8),
      requesterIdentityId: request.requesterIdentityId,
      nickname: request.nickname,
    });
  }
  return requests.length;
}

export async function recordGroupJoinedNotice(params: {
  db: SQLiteDatabase;
  groupId: string;
  groupName: string;
  /** BUG-28: per-join instance so re-joining the same group can notify again. */
  joinedAt?: number;
}): Promise<void> {
  // UI-07: one-shot "you joined" notice — never resurrect a dismissed instance.
  // BUG-28: key by join instance (joinedAt) so a later re-join shows a fresh banner.
  const instanceKey = `${params.groupId}:${params.joinedAt ?? Date.now()}`;
  await upsertActivityNotice(
    params.db,
    {
      id: noticeIdFor('group_joined', instanceKey),
      kind: 'group_joined',
      tab: 'groups',
      title: `You joined “${params.groupName}”`,
      body: 'Tap to open the group chat.',
      peerIdentityId: null,
      groupId: params.groupId,
      createdAt: Date.now(),
    },
    false
  );
}

/** Android resolves group name/join instance and creates its one-shot notice natively. */
export async function recordGroupJoinedNoticeForGroup(
  db: SQLiteDatabase,
  groupId: string,
): Promise<void> {
  const now = Date.now();
  if (nativeActivityNoticeStore) {
    await nativeActivityNoticeStore.recordGroupJoinedActivityNotice(groupId, now);
    return;
  }
  const group = await repo.getGroup(db, groupId);
  await recordGroupJoinedNotice({
    db,
    groupId,
    groupName: group?.groupName ?? groupId.slice(0, 8),
    joinedAt: group?.joinedAt ?? now,
  });
}

export async function newNoticeId(): Promise<string> {
  return createMessageId();
}

export async function countOpenNoticesByTab(
  db: SQLiteDatabase
): Promise<{ contacts: number; groups: number }> {
  if (nativeActivityNoticeStore) {
    return JSON.parse(await nativeActivityNoticeStore.countOpenActivityNotices()) as { contacts: number; groups: number };
  }
  await ensureActivityNoticesTable(db);
  const rows = await db.getAllAsync<{ tab: string; c: number }>(
    `SELECT tab, COUNT(*) AS c FROM activity_notices
     WHERE dismissed_at IS NULL
     GROUP BY tab`
  );
  let contacts = 0;
  let groups = 0;
  for (const row of rows) {
    if (row.tab === 'contacts') contacts = row.c;
    if (row.tab === 'groups') groups = row.c;
  }
  return { contacts, groups };
}
