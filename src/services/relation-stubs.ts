import type { SQLiteDatabase } from 'expo-sqlite';

import { repo } from '@/db/repository';
import { randomHex, sha256Hex } from '@/utils/crypto';
import type { RejectReasonCode, RelationStub } from '@/types/protocol';

const STUB_SALT_KEY = 'relationStubSalt';

export async function getOrCreateStubSalt(db: SQLiteDatabase): Promise<string> {
  const existing = await repo.getSetting(db, STUB_SALT_KEY);
  if (existing) return existing;
  const salt = await randomHex(16);
  await repo.setSetting(db, STUB_SALT_KEY, salt);
  return salt;
}

/** stub = Hash(my_identity_id || peer_or_group_id || salt || relation_type) */
export async function computeRelationStub(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  peerOrGroupId: string;
  relationType: 'friend' | 'group';
}): Promise<string> {
  const native = await repo.operateRelationStub({
    operation: 'compute', ownerIdentityId: params.selfIdentityId,
    peerOrGroupId: params.peerOrGroupId, relationType: params.relationType,
  });
  if (native) return native.hash;
  const salt = await getOrCreateStubSalt(params.db);
  return sha256Hex(
    `${params.selfIdentityId}|${params.peerOrGroupId}|${salt}|${params.relationType}`
  );
}

export async function saveRelationStub(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  peerOrGroupId: string;
  relationType: 'friend' | 'group';
}): Promise<RelationStub> {
  const createdAt = Date.now();
  const nativeOperation = await repo.operateRelationStub({
    operation: 'upsert', ownerIdentityId: params.selfIdentityId,
    peerOrGroupId: params.peerOrGroupId, relationType: params.relationType, createdAt,
  });
  if (nativeOperation) {
    return { stubHash: nativeOperation.hash, relationType: params.relationType, peerOrGroupId: params.peerOrGroupId, createdAt };
  }
  const stubHash = await computeRelationStub(params);
  const native = await repo.upsertRelationStub({
    stubHash,
    relationType: params.relationType,
    peerOrGroupId: params.peerOrGroupId,
    createdAt,
  });
  if (native) return { stubHash, relationType: params.relationType, peerOrGroupId: params.peerOrGroupId, createdAt };
  await params.db.runAsync(
    `INSERT OR REPLACE INTO relation_stubs (stub_hash, relation_type, peer_or_group_id, created_at)
     VALUES (?, ?, ?, ?)`,
    stubHash,
    params.relationType,
    params.peerOrGroupId,
    createdAt
  );
  return {
    stubHash,
    relationType: params.relationType,
    peerOrGroupId: params.peerOrGroupId,
    createdAt,
  };
}

export async function matchRelationStub(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  peerOrGroupId: string;
  relationType: 'friend' | 'group';
}): Promise<boolean> {
  const nativeOperation = await repo.operateRelationStub({
    operation: 'has', ownerIdentityId: params.selfIdentityId,
    peerOrGroupId: params.peerOrGroupId, relationType: params.relationType,
  });
  if (nativeOperation) return nativeOperation.exists === true;
  const stubHash = await computeRelationStub(params);
  const native = await repo.hasRelationStub(stubHash);
  if (native !== null) return native;
  const row = await params.db.getFirstAsync<{ stub_hash: string }>(
    `SELECT stub_hash FROM relation_stubs WHERE stub_hash = ?`,
    stubHash
  );
  return Boolean(row);
}

/** A newly accepted relationship supersedes any local deletion tombstone. */
export async function clearRelationStub(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  peerOrGroupId: string;
  relationType: 'friend' | 'group';
}): Promise<void> {
  const nativeOperation = await repo.operateRelationStub({
    operation: 'delete', ownerIdentityId: params.selfIdentityId,
    peerOrGroupId: params.peerOrGroupId, relationType: params.relationType,
  });
  if (nativeOperation) return;
  const stubHash = await computeRelationStub(params);
  if (await repo.deleteRelationStub(stubHash)) return;
  await params.db.runAsync(`DELETE FROM relation_stubs WHERE stub_hash = ?`, stubHash);
}

export function isEligibilityReject(code: RejectReasonCode): boolean {
  return (
    code === 'not_friend' ||
    code === 'blocked' ||
    code === 'left_group' ||
    code === 'not_member'
  );
}

/**
 * Eligibility-reject reason implied by a matched relation stub (agent.14 §1.4):
 * a stub hit means we ourselves already know the relation is gone, so the
 * failure isn't a transient decode/auth problem — reply with the specific
 * reason so the peer stops retrying instead of treating it as retryable.
 */
export function reasonCodeForStub(relationType: 'friend' | 'group'): RejectReasonCode {
  return relationType === 'friend' ? 'not_friend' : 'left_group';
}
