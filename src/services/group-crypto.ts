/**
 * Group init-key memory store + Burmester–Desmedt–style rekey (agent.14 §7.2–7.3).
 *
 * Two-phase BD attempt state machine:
 *   Round1  — members broadcast an X25519 public contribution bound to
 *             (groupId, rekeyAttemptId, parent, cause). No final generation
 *             id yet (agent.14 §7.3 step 2).
 *   Round2  — once Round1 is frozen (timeout OR enough participants), the
 *             candidate generation id is derived from the frozen participant
 *             set + frozen view hash, and every frozen member broadcasts a
 *             fresh Round2 contribution bound to that exact
 *             (rekeyAttemptId, frozenViewHash, generationId) tuple.
 *   Commit  — once Round2 has a contribution from every frozen participant,
 *             the group_init_key is derived from *both* rounds' material,
 *             held in memory and SecureStore for restart.
 *
 * All signing/verification of the wire payloads happens in
 * `protocol-control.ts` (it owns identity key access); this module only
 * manages in-memory attempt state and the pure key-derivation math, and
 * records the signatures it was handed for audit/idempotency.
 */

import type { SQLiteDatabase } from 'expo-sqlite';
import { requireNativeModule } from 'expo';
import { Platform } from 'react-native';
import { LanTransportNative } from 'lan-transport';

import { generateX25519KeyPair, hkdfSha256, randomBytes, x25519SharedSecret } from '@/utils/aead';
import { fromHex, sha256Hex, toHex } from '@/utils/crypto';
import { createMessageId } from '@/utils/ids';

type NativeGroupCryptoMetaStore = {
  getGroupCryptoMeta: (groupId: string) => Promise<string | null>;
  upsertGroupCryptoMeta: (raw: string) => Promise<void>;
};
const nativeGroupCryptoMetaStore = Platform.OS === 'android'
  ? requireNativeModule<NativeGroupCryptoMetaStore>('ChatThread')
  : null;

type GroupKeyState = {
  groupId: string;
  generationId: string;
  groupInitKey: Uint8Array;
  senderChain: Uint8Array;
  senderSeq: number;
};

const memoryKeys = new Map<string, GroupKeyState>();

/** Android decrypts committed group payloads with its vault-backed init key. */
export async function openCommittedGroupMessage(params: {
  groupId: string;
  senderIdentityId: string;
  messageId: string;
  generationId: string;
  sequence: number;
  wire: string;
}): Promise<{ kind: 'opened'; plaintext: string } | { kind: 'missing-key' } | { kind: 'generation-mismatch' } | undefined> {
  if (Platform.OS !== 'android') return undefined;
  if (!LanTransportNative) throw new Error('Android LanTransport group crypto is unavailable.');
  const result = await LanTransportNative.openGroupContent(
    params.groupId,
    params.senderIdentityId,
    params.messageId,
    params.generationId,
    params.sequence,
    params.wire
  );
  if (result.status === 'opened' && typeof result.plaintext === 'string') return { kind: 'opened', plaintext: result.plaintext };
  if (result.status === 'generation_mismatch') return { kind: 'generation-mismatch' };
  return { kind: 'missing-key' };
}

export type BdCause = 'join' | 'leave' | 'bootstrap';
export type BdPhase = 'round1' | 'round2' | 'commit';

/**
 * Default Round1/Round2 wait before freeze/abort.
 * Safety net only — aligned peers freeze as soon as contributions arrive.
 * Leave-to-solo skips BD entirely (see beginAndBroadcastBd).
 */
export const BD_ROUND_TIMEOUT_MS = 1_200;

export type BdContribution = {
  identityId: string;
  identityPub: string;
  /** hex: Round1 X25519 pub, or Round2 nonce/value */
  value: string;
  /** Signature over the round's canonical binding string (audit trail only — verified by caller before ingest). */
  signature: string;
};

export type BdAttempt = {
  groupId: string;
  rekeyAttemptId: string;
  parent: string;
  cause: BdCause;
  phase: BdPhase;
  /** identityId → Round1 public contribution */
  round1: Map<string, BdContribution>;
  /** identityId → Round2 contribution (only populated once frozen) */
  round2: Map<string, BdContribution>;
  ourPriv: string;
  ourPub: string;
  ourRound2Value: string | null;
  selfIdentityId: string;
  startedAt: number;
  /** Refreshed on every qualifying inbound packet (agent.14 §7.3 step 2). */
  lastPacketAt: number;
  timeoutMs: number;
  /** Set once Round1 freezes into Round2. */
  frozenViewHash: string | null;
  frozenGenerationId: string | null;
  frozenParticipantIds: string[] | null;
};

const attempts = new Map<string, BdAttempt>();

export async function getGroupCryptoMeta(
  db: SQLiteDatabase,
  groupId: string
): Promise<{
  committedGenerationId: string;
  heldGenerationId: string | null;
  groupMergleRoot: string | null;
}> {
  if (nativeGroupCryptoMetaStore) {
    const raw = await nativeGroupCryptoMetaStore.getGroupCryptoMeta(groupId);
    if (!raw) return { committedGenerationId: '0', heldGenerationId: null, groupMergleRoot: null };
    const row = JSON.parse(raw) as Record<string, unknown>;
    return {
      committedGenerationId: (row.committed_generation_id as string) || '0',
      heldGenerationId: (row.held_generation_id as string | null) ?? null,
      groupMergleRoot: (row.group_mergle_root as string | null) ?? null,
    };
  }
  const row = await db.getFirstAsync<Record<string, unknown>>(
    `SELECT * FROM group_crypto_meta WHERE group_id = ?`,
    groupId
  );
  if (!row) {
    return { committedGenerationId: '0', heldGenerationId: null, groupMergleRoot: null };
  }
  return {
    committedGenerationId: (row.committed_generation_id as string) || '0',
    heldGenerationId: (row.held_generation_id as string | null) ?? null,
    groupMergleRoot: (row.group_mergle_root as string | null) ?? null,
  };
}

export async function upsertGroupCryptoMeta(
  db: SQLiteDatabase,
  meta: {
    groupId: string;
    committedGenerationId: string;
    heldGenerationId?: string | null;
    groupMergleRoot?: string | null;
  }
): Promise<void> {
  if (nativeGroupCryptoMetaStore) {
    await nativeGroupCryptoMetaStore.upsertGroupCryptoMeta(JSON.stringify(meta));
    return;
  }
  await db.runAsync(
    `INSERT INTO group_crypto_meta
      (group_id, committed_generation_id, held_generation_id, group_mergle_root)
     VALUES (?, ?, ?, ?)
     ON CONFLICT(group_id) DO UPDATE SET
       committed_generation_id = excluded.committed_generation_id,
       held_generation_id = COALESCE(excluded.held_generation_id, group_crypto_meta.held_generation_id),
       group_mergle_root = COALESCE(excluded.group_mergle_root, group_crypto_meta.group_mergle_root)`,
    meta.groupId,
    meta.committedGenerationId,
    meta.heldGenerationId ?? null,
    meta.groupMergleRoot ?? null
  );
}

/** Remember committed group_init_key in process memory. */
export function rememberGroupInitKey(params: {
  groupId: string;
  generationId: string;
  groupInitKeyHex: string;
}): void {
  const groupInitKey = fromHex(params.groupInitKeyHex);
  memoryKeys.set(params.groupId, {
    groupId: params.groupId,
    generationId: params.generationId,
    groupInitKey,
    senderChain: hkdfSha256(groupInitKey, 'qc-group-sender0-v1'),
    senderSeq: 0,
  });
}

/**
 * Load group_init_key into memory from SecureStore when meta says a generation is committed.
 */
export async function ensureBdInitLoaded(
  db: SQLiteDatabase,
  groupId: string
): Promise<GroupKeyState | null> {
  const mem = memoryKeys.get(groupId);
  if (mem) return mem;
  const meta = await getGroupCryptoMeta(db, groupId);
  if (!meta.committedGenerationId || meta.committedGenerationId === '0') {
    return mem ?? null;
  }
  const { loadGroupInitKey } = await import('@/db/secure-keys');
  const stored = await loadGroupInitKey(groupId);
  if (stored && stored.generationId === meta.committedGenerationId) {
    rememberGroupInitKey({
      groupId,
      generationId: stored.generationId,
      groupInitKeyHex: stored.initKeyHex,
    });
    return memoryKeys.get(groupId) ?? null;
  }
  return mem ?? null;
}

/** Persist + remember after BD commit or key_restore. */
export async function commitGroupInitKeyLocally(params: {
  groupId: string;
  generationId: string;
  groupInitKeyHex: string;
}): Promise<void> {
  const { saveGroupInitKey } = await import('@/db/secure-keys');
  await saveGroupInitKey(params.groupId, params.generationId, params.groupInitKeyHex);
  rememberGroupInitKey(params);
}

export function getMemoryGroupKey(groupId: string): GroupKeyState | null {
  return memoryKeys.get(groupId) ?? null;
}

export function clearMemoryGroupKey(groupId: string): void {
  memoryKeys.delete(groupId);
  attempts.delete(groupId);
}

export function nextGroupMessageKey(
  groupId: string,
  senderIdentityId: string
): {
  messageKey: Uint8Array;
  generationId: string;
  seq: number;
} | null {
  const state = memoryKeys.get(groupId);
  if (!state) return null;
  const seq = state.senderSeq;
  // Deterministic per (init, generation, sender, seq) so any member can decrypt.
  const messageKey = deriveMessageKeyFromInit(
    toHex(state.groupInitKey),
    state.generationId,
    senderIdentityId,
    seq
  );
  state.senderSeq += 1;
  return { messageKey, generationId: state.generationId, seq };
}

export function deriveMessageKeyFromInit(
  groupInitKeyHex: string,
  generationId: string,
  senderIdentityId: string,
  seq: number
): Uint8Array {
  const init = fromHex(groupInitKeyHex);
  let chain = hkdfSha256(init, `qc-group-sender0-v1|${senderIdentityId}|${generationId}`);
  for (let i = 0; i < seq; i += 1) {
    chain = hkdfSha256(chain, 'qc-group-chain-v1');
  }
  return hkdfSha256(chain, `qc-group-mk-v1|${seq}`);
}

// ---------------------------------------------------------------------------
// Canonical BD wire binding strings — mirrored byte-for-byte by
// `LanUdpBeacon.bdRound1Canonical` / `bdRound2Canonical` / `bdCommitCanonical`
// in the Android native beacon, so UDP-broadcast BD packets verify the same
// way on both the native and JS verification paths.
// ---------------------------------------------------------------------------

export function canonicalBdRound1(params: {
  groupId: string;
  rekeyAttemptId: string;
  parent: string;
  cause: BdCause;
  senderIdentityId: string;
  contributionPub: string;
  ts: number;
}): string {
  return [
    'qc-bd1-v1',
    params.groupId,
    params.rekeyAttemptId,
    params.parent,
    params.cause,
    params.senderIdentityId,
    params.contributionPub,
    String(params.ts),
  ].join('|');
}

export function canonicalBdRound2(params: {
  groupId: string;
  rekeyAttemptId: string;
  frozenViewHash: string;
  frozenGenerationId: string;
  senderIdentityId: string;
  contribution: string;
  ts: number;
}): string {
  return [
    'qc-bd2-v1',
    params.groupId,
    params.rekeyAttemptId,
    params.frozenViewHash,
    params.frozenGenerationId,
    params.senderIdentityId,
    params.contribution,
    String(params.ts),
  ].join('|');
}

export function canonicalBdCommit(params: {
  groupId: string;
  rekeyAttemptId: string;
  generationId: string;
  senderIdentityId: string;
  ts: number;
}): string {
  return [
    'qc-bdc-v1',
    params.groupId,
    params.rekeyAttemptId,
    params.generationId,
    params.senderIdentityId,
    String(params.ts),
  ].join('|');
}

// ---------------------------------------------------------------------------
// Attempt lifecycle
// ---------------------------------------------------------------------------

export async function startBdAttempt(params: {
  db: SQLiteDatabase;
  groupId: string;
  cause: BdCause;
  selfIdentityId: string;
  selfIdentityPub: string;
  timeoutMs?: number;
  /** Adopt an inbound attempt id (join peer's Round1) instead of minting a new one. */
  rekeyAttemptId?: string;
  /** Parent generation from inbound packet; defaults to local committed. */
  parent?: string;
}): Promise<BdAttempt> {
  const meta = await getGroupCryptoMeta(params.db, params.groupId);
  const kp = await generateX25519KeyPair();
  const now = Date.now();
  const attempt: BdAttempt = {
    groupId: params.groupId,
    rekeyAttemptId: params.rekeyAttemptId ?? (await createMessageId()),
    parent: params.parent ?? (meta.committedGenerationId || '0'),
    cause: params.cause,
    phase: 'round1',
    round1: new Map([
      [
        params.selfIdentityId,
        {
          identityId: params.selfIdentityId,
          identityPub: params.selfIdentityPub,
          value: kp.publicKey,
          signature: '',
        },
      ],
    ]),
    round2: new Map(),
    ourPriv: kp.privateKey,
    ourPub: kp.publicKey,
    ourRound2Value: null,
    selfIdentityId: params.selfIdentityId,
    startedAt: now,
    lastPacketAt: now,
    timeoutMs: params.timeoutMs ?? BD_ROUND_TIMEOUT_MS,
    frozenViewHash: null,
    frozenGenerationId: null,
    frozenParticipantIds: null,
  };
  attempts.set(params.groupId, attempt);
  return attempt;
}

export function getBdAttempt(groupId: string): BdAttempt | null {
  return attempts.get(groupId) ?? null;
}

/** Attach our own signature to the Round1 contribution already sitting in the map. */
export function setOwnRound1Signature(groupId: string, signature: string): void {
  const attempt = attempts.get(groupId);
  if (!attempt) return;
  const own = attempt.round1.get(attempt.selfIdentityId);
  if (own) own.signature = signature;
}

/** Attach our own signature to the Round2 contribution (set after freeze). */
export function setOwnRound2Signature(groupId: string, signature: string): void {
  const attempt = attempts.get(groupId);
  if (!attempt) return;
  const own = attempt.round2.get(attempt.selfIdentityId);
  if (own) own.signature = signature;
}

/**
 * Ingest an *already signature-verified* Round1 contribution.
 * agent.14 §7.3 mixed-packet guards: attempt_id + parent must match; one
 * contribution kept per (attempt, sender) — first one locks it in; every
 * qualifying packet refreshes the wait timeout.
 */
export function ingestBdRound1(params: {
  groupId: string;
  rekeyAttemptId: string;
  parent: string;
  senderIdentityId: string;
  senderIdentityPub: string;
  contributionPub: string;
  signature: string;
}): boolean {
  const attempt = attempts.get(params.groupId);
  if (!attempt) return false;
  if (attempt.phase !== 'round1') return false;
  if (attempt.rekeyAttemptId !== params.rekeyAttemptId) return false;
  if (attempt.parent !== params.parent) return false;
  if (!attempt.round1.has(params.senderIdentityId)) {
    attempt.round1.set(params.senderIdentityId, {
      identityId: params.senderIdentityId,
      identityPub: params.senderIdentityPub,
      value: params.contributionPub,
      signature: params.signature,
    });
  }
  attempt.lastPacketAt = Date.now();
  return true;
}

/**
 * Freeze the Round1 participant set S and derive the candidate generation id
 * (agent.14 §7.3 step 3). Transitions phase → 'round2' and mints our own
 * Round2 nonce (signed by the caller afterwards via `setOwnRound2Signature`).
 */
export async function freezeBdRound1(params: {
  groupId: string;
  frozenViewHash: string;
}): Promise<{
  generationId: string;
  participantIds: string[];
  ourRound2Value: string;
} | null> {
  const attempt = attempts.get(params.groupId);
  if (!attempt || attempt.phase !== 'round1' || attempt.round1.size < 1) return null;

  const sortedIds = [...attempt.round1.keys()].sort();
  const generationId = sha256Hex(
    `${params.groupId}|${params.frozenViewHash}|${attempt.parent}|${attempt.cause}|${attempt.rekeyAttemptId}|${sortedIds.join(',')}`
  ).slice(0, 32);

  const round2Nonce = toHex(await randomBytes(32));

  attempt.phase = 'round2';
  attempt.frozenViewHash = params.frozenViewHash;
  attempt.frozenGenerationId = generationId;
  attempt.frozenParticipantIds = sortedIds;
  attempt.ourRound2Value = round2Nonce;
  attempt.lastPacketAt = Date.now();
  attempt.round2.set(attempt.selfIdentityId, {
    identityId: attempt.selfIdentityId,
    identityPub: attempt.round1.get(attempt.selfIdentityId)?.identityPub ?? '',
    value: round2Nonce,
    signature: '',
  });

  return { generationId, participantIds: sortedIds, ourRound2Value: round2Nonce };
}

/**
 * Ingest an *already signature-verified* Round2 contribution. Must be bound
 * to the exact frozen (rekeyAttemptId, frozenViewHash, generationId) tuple
 * and come from a member of the frozen participant set S — otherwise it
 * cannot possibly be for this attempt and is dropped (agent.14 §7.3 step 4:
 * "reject mismatched tuples").
 */
export function ingestBdRound2(params: {
  groupId: string;
  rekeyAttemptId: string;
  frozenViewHash: string;
  frozenGenerationId: string;
  senderIdentityId: string;
  senderIdentityPub: string;
  contribution: string;
  signature: string;
}): boolean {
  const attempt = attempts.get(params.groupId);
  if (!attempt) return false;
  if (attempt.phase !== 'round2') return false;
  if (attempt.rekeyAttemptId !== params.rekeyAttemptId) return false;
  if (attempt.frozenViewHash !== params.frozenViewHash) return false;
  if (attempt.frozenGenerationId !== params.frozenGenerationId) return false;
  if (!attempt.frozenParticipantIds?.includes(params.senderIdentityId)) return false;
  if (!attempt.round2.has(params.senderIdentityId)) {
    attempt.round2.set(params.senderIdentityId, {
      identityId: params.senderIdentityId,
      identityPub: params.senderIdentityPub,
      value: params.contribution,
      signature: params.signature,
    });
  }
  attempt.lastPacketAt = Date.now();
  return true;
}

/** Round2 is complete once every frozen participant in S has a contribution. */
export function isBdRound2Complete(groupId: string): boolean {
  const attempt = attempts.get(groupId);
  if (!attempt || attempt.phase !== 'round2' || !attempt.frozenParticipantIds) return false;
  return attempt.frozenParticipantIds.every((id) => attempt.round2.has(id));
}

export function isBdTimedOut(groupId: string): boolean {
  const attempt = attempts.get(groupId);
  if (!attempt) return false;
  return Date.now() - attempt.lastPacketAt > attempt.timeoutMs;
}

/**
 * Commit once Round2 is complete for all of S: derive `group_init_key` from
 * *both* rounds' material (Round1 pairwise ECDH + Round2 fresh nonces), so
 * commit genuinely requires every frozen participant to have taken part in
 * Round2, not just Round1.
 */
export async function commitBdRound2(params: {
  db: SQLiteDatabase;
  groupId: string;
}): Promise<{ generationId: string; groupInitKeyHex: string } | null> {
  const attempt = attempts.get(params.groupId);
  if (
    !attempt ||
    (attempt.phase !== 'round2' && attempt.phase !== 'commit') ||
    !attempt.frozenParticipantIds ||
    !attempt.frozenGenerationId ||
    !isBdRound2Complete(params.groupId)
  ) {
    return null;
  }

  // Surface commit phase to UI for one poll tick before the attempt is cleared.
  attempt.phase = 'commit';

  const sortedIds = attempt.frozenParticipantIds;
  const generationId = attempt.frozenGenerationId;

  // Round1 material: XOR of pairwise ECDH(ourPriv, each peer's Round1 pub).
  let round1Material = new Uint8Array(32);
  for (const id of sortedIds) {
    const contrib = attempt.round1.get(id);
    if (!contrib || contrib.value === attempt.ourPub) continue;
    const shared = x25519SharedSecret(attempt.ourPriv, contrib.value);
    for (let i = 0; i < 32; i += 1) {
      round1Material[i] = (round1Material[i]! ^ shared[i]!) & 0xff;
    }
  }
  const selfMix = hkdfSha256(fromHex(attempt.ourPriv), `qc-bd-self|${attempt.rekeyAttemptId}`);
  for (let i = 0; i < 32; i += 1) {
    round1Material[i] = (round1Material[i]! ^ selfMix[i]!) & 0xff;
  }

  // Round2 material: XOR of every participant's fresh nonce, each HKDF-expanded
  // so no single contribution can be trivially cancelled by a chosen value.
  let round2Material = new Uint8Array(32);
  for (const id of sortedIds) {
    const contrib = attempt.round2.get(id);
    if (!contrib) continue;
    const expanded = hkdfSha256(fromHex(contrib.value), `qc-bd-round2|${attempt.rekeyAttemptId}|${id}`);
    for (let i = 0; i < 32; i += 1) {
      round2Material[i] = (round2Material[i]! ^ expanded[i]!) & 0xff;
    }
  }

  const finalMaterial = new Uint8Array(32);
  for (let i = 0; i < 32; i += 1) {
    finalMaterial[i] = (round1Material[i]! ^ round2Material[i]!) & 0xff;
  }

  const groupInitKey = hkdfSha256(finalMaterial, `qc-bd-commit-v2|${generationId}`);
  const groupInitKeyHex = toHex(groupInitKey);

  rememberGroupInitKey({
    groupId: params.groupId,
    generationId,
    groupInitKeyHex,
  });

  await upsertGroupCryptoMeta(params.db, {
    groupId: params.groupId,
    committedGenerationId: generationId,
    heldGenerationId: generationId,
  });

  const { saveGroupInitKey } = await import('@/db/secure-keys');
  await saveGroupInitKey(params.groupId, generationId, groupInitKeyHex);

  attempts.delete(params.groupId);
  finishedBdAttempts.add(finishedKey(params.groupId, attempt.rekeyAttemptId));
  return { generationId, groupInitKeyHex };
}

export function abortBdAttempt(groupId: string): void {
  attempts.delete(groupId);
}

/** Attempts that already committed (or were superseded) — ignore late Round1 storms. */
const finishedBdAttempts = new Set<string>();

function finishedKey(groupId: string, rekeyAttemptId: string): string {
  return `${groupId}|${rekeyAttemptId}`;
}

export function isBdAttemptFinished(groupId: string, rekeyAttemptId: string): boolean {
  return finishedBdAttempts.has(finishedKey(groupId, rekeyAttemptId));
}

export function markBdAttemptFinished(groupId: string, rekeyAttemptId: string): void {
  finishedBdAttempts.add(finishedKey(groupId, rekeyAttemptId));
}
