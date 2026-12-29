/**
 * Group static view anti-entropy (agent.14 §5).
 */

import type { SQLiteDatabase } from 'expo-sqlite';
import { requireNativeModule } from 'expo';
import { Platform } from 'react-native';

import { getGroupCryptoMeta, upsertGroupCryptoMeta } from '@/services/group-crypto';
import { repo } from '@/db/repository';
import type { GroupViewRecord } from '@/types/protocol';
import { sha256Hex, verifySignature } from '@/utils/crypto';

const BUCKETS = 16;
type NativeGroupViewStore = {
  listGroupViewRecords: (groupId: string) => Promise<string>;
  getMemberGrantChain: (groupId: string, memberId: string) => Promise<string | null>;
  getGroupViewRecordStatus: (groupId: string, memberId: string) => Promise<string | null>;
  applyVerifiedGroupMemberLeave: (raw: string) => Promise<boolean>;
  upsertGroupViewRecord: (raw: string) => Promise<void>;
  getGroupViewBucketRoots: (groupId: string) => Promise<string>;
  getGroupViewRoot: (groupId: string) => Promise<string>;
  recordGroupDiffOutcome: (groupId: string, peerId: string, rootAfter: string) => Promise<void>;
  clearGroupDiffProgress: (groupId: string, peerId: string) => Promise<void>;
};
const nativeGroupViewStore = Platform.OS === 'android'
  ? requireNativeModule<NativeGroupViewStore>('ChatThread')
  : null;

function mapGroupViewRecord(row: Record<string, unknown>): GroupViewRecord {
  return {
    groupId: row.group_id as string,
    memberId: row.member_id as string,
    status: row.status as GroupViewRecord['status'],
    grantChainDigest: (row.grant_chain_digest as string) || '',
    grantChainJson: (row.grant_chain_json as string | undefined) || '',
    leaveTombstoneFp: (row.leave_tombstone_fp as string | null) ?? null,
    eventTime: row.event_time as number,
    signature: (row.signature as string) || '',
    signerIdentity: (row.signer_identity as string) || '',
  };
}

function bucketOf(memberId: string): number {
  const h = sha256Hex(memberId);
  return parseInt(h.slice(0, 4), 16) % BUCKETS;
}

export async function upsertViewRecord(
  db: SQLiteDatabase,
  record: GroupViewRecord
): Promise<void> {
  if (Platform.OS === 'android') {
    await nativeGroupViewStore!.upsertGroupViewRecord(JSON.stringify(record));
    return;
  }
  const existing = await db.getFirstAsync<Record<string, unknown>>(
    `SELECT * FROM group_view_records WHERE group_id = ? AND member_id = ?`,
    record.groupId,
    record.memberId
  );
  if (existing) {
    const prevStatus = existing.status as string;
    const prevEventTime = (existing.event_time as number) ?? 0;
    // BUG-22: resolve a conflicting status by EVENT TIME rather than treating
    // `left` as a permanent tombstone. A legitimate re-join produces a VERIFIED
    // `active` record (fresh grant chain) whose eventTime is later than the old
    // leave, and it must be allowed to supersede that `left` — otherwise a member
    // who left and was re-approved can never be re-added on third-party devices,
    // nor even see themselves. On an exact tie we keep `left` (safer default).
    // Same-status updates fall through and just bump event_time / refresh fields.
    if (prevStatus !== record.status) {
      const incomingWins =
        record.status === 'left'
          ? record.eventTime >= prevEventTime
          : record.eventTime > prevEventTime;
      if (!incomingWins) return;
    }
  }
  await db.runAsync(
    `INSERT INTO group_view_records
      (group_id, member_id, status, grant_chain_digest, grant_chain_json, leave_tombstone_fp, event_time, signature, signer_identity)
     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
     ON CONFLICT(group_id, member_id) DO UPDATE SET
       status = excluded.status,
       grant_chain_digest = excluded.grant_chain_digest,
       grant_chain_json = CASE
         WHEN excluded.grant_chain_json != '' THEN excluded.grant_chain_json
         ELSE group_view_records.grant_chain_json
       END,
       leave_tombstone_fp = CASE
         WHEN excluded.status = 'left'
           THEN COALESCE(excluded.leave_tombstone_fp, group_view_records.leave_tombstone_fp)
         ELSE NULL
       END,
       event_time = MAX(group_view_records.event_time, excluded.event_time),
       signature = excluded.signature,
       signer_identity = excluded.signer_identity`,
    record.groupId,
    record.memberId,
    record.status,
    record.grantChainDigest,
    record.grantChainJson ?? '',
    record.leaveTombstoneFp,
    record.eventTime,
    record.signature,
    record.signerIdentity
  );
}

export async function listViewRecords(
  db: SQLiteDatabase,
  groupId: string
): Promise<GroupViewRecord[]> {
  if (Platform.OS === 'android') {
    return (JSON.parse(await nativeGroupViewStore!.listGroupViewRecords(groupId)) as Record<string, unknown>[]).map(mapGroupViewRecord);
  }
  const rows = await db.getAllAsync<Record<string, unknown>>(
    `SELECT * FROM group_view_records WHERE group_id = ? ORDER BY member_id ASC`,
    groupId
  );
  return rows.map((row) => ({
    groupId: row.group_id as string,
    memberId: row.member_id as string,
    status: row.status as GroupViewRecord['status'],
    grantChainDigest: (row.grant_chain_digest as string) || '',
    grantChainJson: (row.grant_chain_json as string | undefined) || '',
    leaveTombstoneFp: (row.leave_tombstone_fp as string | null) ?? null,
    eventTime: row.event_time as number,
    signature: (row.signature as string) || '',
    signerIdentity: (row.signer_identity as string) || '',
  }));
}

/** Parsed grant chain last recorded for memberId (empty array if none known). */
export async function getMemberGrantChain(
  db: SQLiteDatabase,
  groupId: string,
  memberId: string
): Promise<import('@/services/grant-chain').GrantChain> {
  const { parseGrantChain } = await import('@/services/grant-chain');
  if (Platform.OS === 'android') {
    return parseGrantChain(await nativeGroupViewStore!.getMemberGrantChain(groupId, memberId));
  }
  const row = await db.getFirstAsync<{ grant_chain_json: string }>(
    `SELECT grant_chain_json FROM group_view_records WHERE group_id = ? AND member_id = ?`,
    groupId,
    memberId
  );
  return parseGrantChain(row?.grant_chain_json);
}

export function canonicalizeRecord(r: GroupViewRecord): string {
  return [
    r.memberId,
    r.status,
    r.grantChainDigest,
    r.leaveTombstoneFp ?? '',
    String(r.eventTime),
  ].join('|');
}

export async function getGroupViewRecordStatus(db: SQLiteDatabase, groupId: string, memberId: string): Promise<GroupViewRecord['status'] | null> {
  if (Platform.OS === 'android') {
    return await nativeGroupViewStore!.getGroupViewRecordStatus(groupId, memberId) as GroupViewRecord['status'] | null;
  }
  const row = await db.getFirstAsync<{ status: string }>(
    `SELECT status FROM group_view_records WHERE group_id = ? AND member_id = ?`, groupId, memberId
  );
  return (row?.status as GroupViewRecord['status'] | undefined) ?? null;
}

export async function computeBucketRoots(
  db: SQLiteDatabase,
  groupId: string
): Promise<string[]> {
  if (Platform.OS === 'android') {
    return JSON.parse(await nativeGroupViewStore!.getGroupViewBucketRoots(groupId)) as string[];
  }
  const records = await listViewRecords(db, groupId);
  const buckets: GroupViewRecord[][] = Array.from({ length: BUCKETS }, () => []);
  for (const r of records) {
    buckets[bucketOf(r.memberId)]!.push(r);
  }
  return buckets.map((bucket) => {
    const sorted = [...bucket].sort((a, b) => a.memberId.localeCompare(b.memberId));
    return sha256Hex(sorted.map(canonicalizeRecord).join('\n'));
  });
}

export async function computeGroupMergleRoot(
  db: SQLiteDatabase,
  groupId: string
): Promise<string> {
  if (Platform.OS === 'android') {
    return nativeGroupViewStore!.getGroupViewRoot(groupId);
  }
  const roots = await computeBucketRoots(db, groupId);
  return sha256Hex(roots.join('|'));
}

export async function refreshGroupMergleRoot(
  db: SQLiteDatabase,
  groupId: string
): Promise<string> {
  const root = await computeGroupMergleRoot(db, groupId);
  const meta = await getGroupCryptoMeta(db, groupId);
  await upsertGroupCryptoMeta(db, {
    groupId,
    committedGenerationId: meta.committedGenerationId,
    groupMergleRoot: root,
  });
  return root;
}

/** Seed view from current group_members as active. */
export async function bootstrapViewFromMembers(
  db: SQLiteDatabase,
  groupId: string
): Promise<void> {
  const members = await repo.listGroupMembers(db, groupId);
  const now = Date.now();
  for (const m of members) {
    await upsertViewRecord(db, {
      groupId,
      memberId: m.identityId,
      status: 'active',
      grantChainDigest: sha256Hex(m.publicKey || m.identityId),
      grantChainJson: '',
      leaveTombstoneFp: null,
      eventTime: now,
      signature: '',
      signerIdentity: m.identityId,
    });
  }
  await refreshGroupMergleRoot(db, groupId);
}

export async function markMemberLeft(params: {
  db: SQLiteDatabase;
  groupId: string;
  memberId: string;
  leaveTombstoneFp: string;
  signerIdentity: string;
  signature: string;
  /** Leaver's group grant pub — peers use this when roster grant_public_key is empty. */
  grantPublicKey?: string;
}): Promise<void> {
  const leaveGrantJson = params.grantPublicKey?.trim()
    ? JSON.stringify({ leaveGrantPub: params.grantPublicKey.trim() })
    : '';
  await upsertViewRecord(params.db, {
    groupId: params.groupId,
    memberId: params.memberId,
    status: 'left',
    grantChainDigest: '',
    grantChainJson: leaveGrantJson,
    leaveTombstoneFp: params.leaveTombstoneFp,
    eventTime: Date.now(),
    signature: params.signature,
    signerIdentity: params.signerIdentity,
  });
  await projectViewRecordToMembers(params.db, params.groupId, params.memberId, 'left');
  await refreshGroupMergleRoot(params.db, params.groupId);
}

export async function applyVerifiedMemberLeave(params: {
  db: SQLiteDatabase; groupId: string; memberId: string; leaveTombstoneFp: string;
  signerIdentity: string; signature: string; grantPublicKey?: string; expectedSenderIdentityId?: string;
}): Promise<boolean | null> {
  if (Platform.OS === 'android') {
    return await nativeGroupViewStore!.applyVerifiedGroupMemberLeave(JSON.stringify({
      groupId: params.groupId, memberId: params.memberId, leaveTombstoneFp: params.leaveTombstoneFp,
      signerIdentity: params.signerIdentity, signature: params.signature,
      grantPublicKey: params.grantPublicKey ?? '', expectedSenderIdentityId: params.expectedSenderIdentityId ?? '', eventTime: Date.now(),
    }));
  }
  // A caller that asks native code to authenticate the envelope sender must
  // not silently fall back to an unverified mutation on an older binary.
  if (params.expectedSenderIdentityId) return null;
  await markMemberLeft(params);
  await repo.deleteGroupMember(params.db, params.groupId, params.memberId);
  return true;
}

/**
 * BUG-15: the anti-entropy static view (`group_view_records`) and the roster
 * that drives the Members UI count (`group_members`) were decoupled — a
 * verified `left` tombstone that arrived only via gossip (because the one-shot
 * `SYS.groupLeave` was missed) updated the view but never removed the member
 * from the roster, so the count stayed permanently wrong. Project the verified
 * status back onto `group_members`:
 *  - `left`   → remove the roster row.
 *  - `active` → best-effort insert if we don't already have the member (lets a
 *    device that only learned membership via gossip show the right count).
 */
export async function projectViewRecordToMembers(
  db: SQLiteDatabase,
  groupId: string,
  memberId: string,
  status: GroupViewRecord['status']
): Promise<void> {
  if (status === 'left') {
    await repo.deleteGroupMember(db, groupId, memberId);
    return;
  }

  const existing = (await repo.listGroupMembers(db, groupId)).some((member) => member.identityId === memberId);
  if (existing) return;

  // Resolve identity pubkey / nickname from contacts; grant pubkey from chain holder.
  let grantPublicKey = '';
  const chain = await getMemberGrantChain(db, groupId, memberId);
  if (chain.length > 0) {
    const { grantChainHolder } = await import('@/services/grant-chain');
    grantPublicKey = grantChainHolder(chain) ?? '';
  }
  const contact = await repo.getContact(db, memberId);
  await repo.insertGroupMemberIfMissing(db, {
    groupId,
    identityId: memberId,
    publicKey: contact?.publicKey ?? '',
    grantPublicKey,
    encPublicKey: contact?.encPublicKey ?? '',
    nickname: contact?.nickname ?? memberId.slice(0, 8),
    joinedAt: Date.now(),
  });

  // BUG-18/BUG-20: we just learned this member via anti-entropy (their `left`
  // tombstone was absent and we had no roster row). Backfill our own earlier
  // group messages to them so a message we sent before we knew about them still
  // arrives (the "delivered to us but never received by the newcomer" gap).
  const { backfillOwnGroupMessagesToMember } = await import('@/services/group-backfill');
  await backfillOwnGroupMessagesToMember(db, groupId, memberId);
}

export function recordsInUnequalBuckets(
  local: GroupViewRecord[],
  unequalBuckets: number[]
): GroupViewRecord[] {
  const set = new Set(unequalBuckets);
  return local.filter((r) => set.has(bucketOf(r.memberId)));
}

async function resolveKnownGrantPublicKey(
  db: SQLiteDatabase,
  groupId: string,
  identityId: string
): Promise<string | null> {
  const member = (await repo.listGroupMembers(db, groupId)).find((row) => row.identityId === identityId);
  const fromMember = (member?.grantPublicKey ?? '').trim();
  if (fromMember) return fromMember;

  // BUG-40 / UI-13: peers often lack grant_public_key on the roster row. Fall
  // back to the holder of the member's verified grant chain still on the local
  // view record (preserved across left upserts when incoming chain is empty).
  try {
    const chain = await getMemberGrantChain(db, groupId, identityId);
    if (chain.length > 0) {
      const { grantChainHolder } = await import('@/services/grant-chain');
      const holder = grantChainHolder(chain);
      if (holder?.trim()) return holder.trim();
    }
  } catch {
    // best-effort
  }
  return null;
}

/**
 * agent.14 §5.1/§7 (phase 7): every record carried over anti-entropy must be
 * verified before it is allowed to merge into the local static view.
 *
 * - `left`: `signature` must verify against the leaver's **group grant** public
 *   key over `leaveTombstoneFp`.
 * - `active`: the record's embedded grant chain must verify to the group root
 *   and its holder must match that member's known grant pubkey when we have one.
 */
export async function verifyIncomingViewRecord(
  db: SQLiteDatabase,
  groupRootPublicKey: string,
  record: GroupViewRecord
): Promise<boolean> {
  if (record.status === 'left') {
    if (!record.leaveTombstoneFp || !record.signature || !record.signerIdentity) return false;
    // Try every candidate grant pub: a stale/wrong roster grant must not block
    // leaveGrantPub (or chain holder) carried on the tombstone wire.
    const candidates: string[] = [];
    const pushCand = (v: string | null | undefined) => {
      const t = (v ?? '').trim();
      if (t && !candidates.includes(t)) candidates.push(t);
    };
    pushCand(await resolveKnownGrantPublicKey(db, record.groupId, record.signerIdentity));
    if (record.grantChainJson) {
      try {
        const parsed = JSON.parse(record.grantChainJson) as { leaveGrantPub?: string };
        if (typeof parsed?.leaveGrantPub === 'string') {
          pushCand(parsed.leaveGrantPub);
        } else {
          const { parseGrantChain, grantChainHolder } = await import('@/services/grant-chain');
          pushCand(grantChainHolder(parseGrantChain(record.grantChainJson)));
        }
      } catch {
        // ignore
      }
    }
    for (const grantPub of candidates) {
      if (await verifySignature(record.leaveTombstoneFp, record.signature, grantPub)) {
        return true;
      }
    }
    return false;
  }

  if (!groupRootPublicKey) return true;
  if (!record.grantChainJson) return false;
  const { parseGrantChain, verifyGrantChain, grantChainHolder } = await import(
    '@/services/grant-chain'
  );
  const chain = parseGrantChain(record.grantChainJson);
  if (chain.length === 0) return false;
  const chainOk = await verifyGrantChain(chain, groupRootPublicKey, record.groupId);
  if (!chainOk) return false;
  const holder = grantChainHolder(chain);
  if (!holder) return false;
  const knownGrant = await resolveKnownGrantPublicKey(db, record.groupId, record.memberId);
  if (knownGrant) return holder === knownGrant;
  // First time we see this member via gossip — accept verified chain; project
  // will store holder as grant_public_key.
  return true;
}

export async function mergeRemoteRecords(
  db: SQLiteDatabase,
  groupId: string,
  remote: GroupViewRecord[]
): Promise<void> {
  const groupRow = await repo.getGroup(db, groupId);
  const groupRootPublicKey = groupRow?.groupRootPublicKey ?? '';
  for (const r of remote) {
    if (r.groupId !== groupId) continue;
    const verified = await verifyIncomingViewRecord(db, groupRootPublicKey, r);
    if (!verified) {
      console.warn(
        '[group-view-sync] dropping unverifiable record',
        r.groupId,
        r.memberId,
        r.status
      );
      continue;
    }
    await upsertViewRecord(db, r);
    // BUG-15: keep the Members roster in sync with the verified view record.
    // BUG-22: project the RESOLVED status (after conflict resolution), NOT the
    // raw incoming record — a stale `left` that lost to a newer `active` must not
    // delete the freshly re-joined member from the roster.
    const effectiveStatus = await getGroupViewRecordStatus(db, groupId, r.memberId);
    await projectViewRecordToMembers(
      db,
      groupId,
      r.memberId,
      effectiveStatus ?? r.status
    );
  }
  await refreshGroupMergleRoot(db, groupId);
}

/**
 * DIFF-round progress tracker (agent.14 §5.5): "recompute the root; back off when no progress is made to avoid a busy loop". Keyed per (group, peer) so unrelated pairs don't share backoff.
 * Kept below business message priority — this only throttles best-effort
 * static-view anti-entropy, never blocks/delays outbox flushes or acks.
 */
type DiffProgressState = {
  lastRoot: string;
  attempt: number;
  nextEligibleAt: number;
};

const diffProgress = new Map<string, DiffProgressState>();

const DIFF_BACKOFF_BASE_MS = 5_000;
const DIFF_BACKOFF_CAP_MS = 10 * 60_000;

function diffProgressKey(groupId: string, peerIdentityId: string): string {
  return `${groupId}|${peerIdentityId}`;
}

/** False while (group, peer) is cooling down after a no-progress DIFF round. */
export function isDiffEligibleNow(
  groupId: string,
  peerIdentityId: string,
  now = Date.now()
): boolean {
  const state = diffProgress.get(diffProgressKey(groupId, peerIdentityId));
  return !state || state.nextEligibleAt <= now;
}

/**
 * Record the result of a DIFF round with a peer for a group. Root unchanged
 * since the last round with this same peer ⇒ no progress ⇒ grow the backoff;
 * root changed (or first round) ⇒ progress ⇒ reset to fast retry.
 */
export function recordDiffOutcome(params: {
  groupId: string;
  peerIdentityId: string;
  rootAfter: string;
}): void {
  const key = diffProgressKey(params.groupId, params.peerIdentityId);
  const prev = diffProgress.get(key);
  if (!prev || prev.lastRoot !== params.rootAfter) {
    diffProgress.set(key, { lastRoot: params.rootAfter, attempt: 0, nextEligibleAt: 0 });
    if (Platform.OS === 'android') void nativeGroupViewStore!.recordGroupDiffOutcome(params.groupId, params.peerIdentityId, params.rootAfter).catch(() => undefined);
    return;
  }
  const attempt = Math.min(prev.attempt + 1, 10);
  const delay = Math.min(DIFF_BACKOFF_CAP_MS, DIFF_BACKOFF_BASE_MS * 2 ** attempt);
  diffProgress.set(key, {
    lastRoot: params.rootAfter,
    attempt,
    nextEligibleAt: Date.now() + delay,
  });
  if (Platform.OS === 'android') void nativeGroupViewStore!.recordGroupDiffOutcome(params.groupId, params.peerIdentityId, params.rootAfter).catch(() => undefined);
}

export function clearDiffProgress(groupId: string, peerIdentityId: string): void {
  diffProgress.delete(diffProgressKey(groupId, peerIdentityId));
  if (Platform.OS === 'android') void nativeGroupViewStore!.clearGroupDiffProgress(groupId, peerIdentityId).catch(() => undefined);
}

export { BUCKETS, bucketOf };
