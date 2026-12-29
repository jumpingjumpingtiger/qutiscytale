/**
 * Group membership authorization chain (agent.13 / agent.14 §4.2).
 *
 * A grant chain proves *join path* — that a member's **group grant public key**
 * was introduced by a signed line of custody back to the group root key. It
 * does NOT prove the holder is still a current member; that additionally
 * requires an unrevoked entry in the group static view (see
 * `group-view-sync.ts` / leave tombstones).
 *
 * Important: grant Sign/Verify uses each member's group grant keypair only —
 * personal identity keys are unrelated. On leave, grant keys are destroyed;
 * a later re-join presents a new grant pubkey and must be treated as a new
 * applicant even if the personal identity is unchanged.
 *
 * Link 0 (the chain root) is self-signed by the group_root private key and
 * grants the creator's grant pubkey. Every later link is signed by the
 * approver's group grant private key (`grantorPub` must equal some earlier
 * link's `granteePub`).
 */

import type { SQLiteDatabase } from 'expo-sqlite';
import { requireNativeModule } from 'expo';
import { Platform } from 'react-native';

import { sha256Hex, verifySignature } from '@/utils/crypto';
import { signWithGroupGrantKey, signWithGroupRootKey } from '@/db/secure-keys';

type NativeGrantChainVerifier = { verifyGrantChain: (raw: string, groupRootPublicKey: string, groupId: string) => Promise<boolean> };
const nativeGrantChainVerifier = Platform.OS === 'android'
  ? requireNativeModule<NativeGrantChainVerifier>('LanTransport')
  : null;

export interface GrantLink {
  groupId: string;
  sequence: number;
  /** '' only for the chain root, which is self-signed by the group root key. */
  grantorPub: string;
  /** Grantee's group grant public key (not personal identity pubkey). */
  granteePub: string;
  signature: string;
  /**
   * @deprecated wire compat with pre-grant-keypair builds — prefer grantorPub.
   */
  grantorIdentityPub?: string;
  /**
   * @deprecated wire compat with pre-grant-keypair builds — prefer granteePub.
   */
  granteeIdentityPub?: string;
}

export type GrantChain = GrantLink[];

/** Normalize legacy identity-named fields onto grantorPub/granteePub. */
export function normalizeGrantLink(link: GrantLink): GrantLink {
  return {
    groupId: link.groupId,
    sequence: link.sequence,
    grantorPub: link.grantorPub || link.grantorIdentityPub || '',
    granteePub: link.granteePub || link.granteeIdentityPub || '',
    signature: link.signature,
  };
}

function canonicalGrantPayload(link: Omit<GrantLink, 'signature'>): string {
  const n = normalizeGrantLink({ ...link, signature: '' });
  return [n.groupId, String(n.sequence), n.grantorPub, n.granteePub].join('|');
}

/** Creator self-grant as chain root, signed by the group_root private key. */
export async function createRootGrant(params: {
  groupId: string;
  creatorGrantPub: string;
}): Promise<GrantLink> {
  const link: Omit<GrantLink, 'signature'> = {
    groupId: params.groupId,
    sequence: 0,
    grantorPub: '',
    granteePub: params.creatorGrantPub,
  };
  const signature = await signWithGroupRootKey(params.groupId, canonicalGrantPayload(link));
  return { ...link, signature };
}

/**
 * Approver extends their own valid chain with a new link for the grantee.
 * `approverGrantPub` must already be the `granteePub` of some link in `chain`.
 */
export async function extendGrantChain(params: {
  chain: GrantChain;
  groupId: string;
  granteeGrantPub: string;
  approverGrantPub: string;
}): Promise<GrantChain> {
  const normalized = params.chain.map(normalizeGrantLink);
  const nextSequence = normalized.reduce((max, link) => Math.max(max, link.sequence), -1) + 1;
  const link: Omit<GrantLink, 'signature'> = {
    groupId: params.groupId,
    sequence: nextSequence,
    grantorPub: params.approverGrantPub,
    granteePub: params.granteeGrantPub,
  };
  const signature = await signWithGroupGrantKey(params.groupId, canonicalGrantPayload(link));
  return [...normalized, { ...link, signature }];
}

/**
 * Verify every link, in order, traces back to `groupRootPublicKeyHex`.
 * Does not check current membership (see module docstring).
 */
export async function verifyGrantChain(
  chain: GrantChain,
  groupRootPublicKeyHex: string,
  groupId: string
): Promise<boolean> {
  if (Platform.OS === 'android') return nativeGrantChainVerifier!.verifyGrantChain(JSON.stringify(chain), groupRootPublicKeyHex, groupId);
  if (!Array.isArray(chain) || chain.length === 0 || !groupRootPublicKeyHex) return false;

  const sorted = [...chain].map(normalizeGrantLink).sort((a, b) => a.sequence - b.sequence);
  const root = sorted[0];
  if (
    !root ||
    root.sequence !== 0 ||
    root.grantorPub !== '' ||
    root.groupId !== groupId ||
    !root.granteePub
  ) {
    return false;
  }
  const rootOk = await verifySignature(
    canonicalGrantPayload(root),
    root.signature,
    groupRootPublicKeyHex
  );
  if (!rootOk) return false;

  const grantedPubs = new Set<string>([root.granteePub]);
  for (let i = 1; i < sorted.length; i += 1) {
    const link = sorted[i]!;
    if (
      link.groupId !== groupId ||
      link.sequence !== i ||
      !link.grantorPub ||
      !link.granteePub ||
      !grantedPubs.has(link.grantorPub)
    ) {
      return false;
    }
    const ok = await verifySignature(canonicalGrantPayload(link), link.signature, link.grantorPub);
    if (!ok) return false;
    grantedPubs.add(link.granteePub);
  }
  return true;
}

/** Group grant pub of the member this chain's newest link grants membership to. */
export function grantChainHolder(chain: GrantChain): string | null {
  if (!Array.isArray(chain) || chain.length === 0) return null;
  const sorted = [...chain].map(normalizeGrantLink).sort((a, b) => a.sequence - b.sequence);
  return sorted[sorted.length - 1]?.granteePub ?? null;
}

/** Stable digest for `group_view_records.grant_chain_digest` / anti-entropy comparisons. */
export function computeGrantChainDigest(chain: GrantChain): string {
  const sorted = [...chain].map(normalizeGrantLink).sort((a, b) => a.sequence - b.sequence);
  return sha256Hex(sorted.map((link) => `${canonicalGrantPayload(link)}|${link.signature}`).join('\n'));
}

/**
 * Current membership check for control-plane gating — e.g. before serving a
 * `key_restore_response` (agent.14 §7.4 step 2): the requester's grant chain
 * must still verify to the group root AND no leave tombstone must be on file
 * for them in the local static view. Grant-chain proof alone only proves
 * *join path*, not "still in group" (see module docstring) — the tombstone
 * check is what rules out complete/left members.
 */
export async function verifyCurrentGroupMembership(params: {
  db: SQLiteDatabase;
  groupId: string;
  memberId: string;
  groupRootPublicKey: string;
}): Promise<boolean> {
  const { listViewRecords, getMemberGrantChain } = await import('@/services/group-view-sync');
  const { repo } = await import('@/db/repository');
  const records = await listViewRecords(params.db, params.groupId);
  const record = records.find((r) => r.memberId === params.memberId);
  if (record?.status === 'left') return false;

  if (params.groupRootPublicKey) {
    const chain = await getMemberGrantChain(params.db, params.groupId, params.memberId);
    if (chain.length > 0) {
      const chainOk = await verifyGrantChain(chain, params.groupRootPublicKey, params.groupId);
      const holder = grantChainHolder(chain);
      const members = await repo.listGroupMembers(params.db, params.groupId);
      const member = members.find((m) => m.identityId === params.memberId);
      if (
        !chainOk ||
        !holder ||
        !member?.grantPublicKey ||
        holder !== member.grantPublicKey
      ) {
        return false;
      }
    }
  }

  return record ? record.status === 'active' : true;
}

export function serializeGrantChain(chain: GrantChain): string {
  return JSON.stringify(chain.map(normalizeGrantLink));
}

export function parseGrantChain(json: string | null | undefined): GrantChain {
  if (!json) return [];
  try {
    const parsed = JSON.parse(json);
    if (!Array.isArray(parsed)) return [];
    return (parsed as GrantLink[]).map(normalizeGrantLink);
  } catch {
    return [];
  }
}
