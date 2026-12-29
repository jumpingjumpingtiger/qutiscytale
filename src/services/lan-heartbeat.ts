/**
 * agent.14 §3.3 (identity hb) / §4.4 (group hb) — UDP endpoint advert.
 * agent.28 — QUIC link hb canonicals in this file too (native `QuicLinkHeartbeat.kt`).
 */

import type { SQLiteDatabase } from 'expo-sqlite';
import { Platform } from 'react-native';

import { signWithIdentityKey } from '@/db/secure-keys';
import { getGroupCryptoMeta } from '@/services/group-crypto';
import { computeGroupMergleRoot } from '@/services/group-view-sync';
import { lanTransport } from '@/services/lan-transport';
import { computeViewCode } from '@/services/view-code';
import type { Contact, DiscoveredPeer, Group, Identity } from '@/types/models';

/**
 * How often app-provider should refresh + push QUIC link hb while foreground.
 * Background: skip business hb (UDP `t=ep` keeps the QUIC socket); on resume push immediately.
 */
export function canonicalIdentityHeartbeat(params: {
  identityId: string;
  publicKey: string;
  nickname: string;
  installationId: string;
  ts: number;
}): string {
  return [
    'qc-hb-v1',
    params.identityId,
    params.publicKey,
    params.nickname,
    params.installationId,
    String(params.ts),
  ].join('|');
}

export async function signIdentityHeartbeat(params: {
  identityId: string;
  publicKey: string;
  nickname: string;
  installationId: string;
  ts?: number;
}): Promise<{ ts: number; sig: string } | null> {
  const ts = params.ts ?? Date.now();
  const message = canonicalIdentityHeartbeat({ ...params, ts });
  let sig: string;
  try { sig = await signWithIdentityKey(params.identityId, message); } catch { return null; }
  return { ts, sig };
}

export function canonicalGroupHeartbeat(params: {
  groupId: string;
  mergleRoot: string;
  viewCode: string;
  committedGenerationId: string;
  identityPub: string;
  ts: number;
}): string {
  return [
    'qc-ghb-v1',
    params.groupId,
    params.mergleRoot,
    params.viewCode,
    params.committedGenerationId,
    params.identityPub,
    String(params.ts),
  ].join('|');
}

export async function signGroupHeartbeat(params: {
  groupId: string;
  mergleRoot: string;
  viewCode: string;
  committedGenerationId: string;
  identityId: string;
  identityPub: string;
  ts?: number;
}): Promise<{ ts: number; sig: string } | null> {
  const ts = params.ts ?? Date.now();
  const message = canonicalGroupHeartbeat({ ...params, ts });
  let sig: string;
  try { sig = await signWithIdentityKey(params.identityId, message); } catch { return null; }
  return { ts, sig };
}

export type SignedGroupHeartbeat = {
  groupId: string;
  mergleRoot: string;
  viewCode: string;
  committedGenerationId: string;
  identityPub: string;
  ts: number;
  sig: string;
  identityId?: string;
  groupName?: string;
  groupType?: string;
  groupEpoch?: number;
  advSig?: string;
};

/** BUG-32: Discover group advertise — signed separately from ghb view sync. */
export function canonicalGroupAdvertise(params: {
  groupId: string;
  groupName: string;
  groupType: string;
  groupEpoch: number;
  identityId: string;
  ts: number;
}): string {
  return [
    'qc-gadv-v1',
    params.groupId,
    params.groupName,
    params.groupType,
    String(params.groupEpoch),
    params.identityId,
    String(params.ts),
  ].join('|');
}

/** agent.28 — QUIC link identity heartbeat (verified conn). */
export function canonicalQuicIdentityHb(params: {
  identityPub: string;
  nickname: string;
  installationId: string;
  quicFinger: string;
  ts: number;
}): string {
  return [
    'qc-quic-idhb-v2',
    params.identityPub,
    params.nickname,
    params.installationId,
    params.quicFinger,
    String(params.ts),
  ].join('|');
}

/** agent.28 — QUIC link group heartbeat. */
export function canonicalQuicGroupHb(params: {
  groupId: string;
  mergleRoot: string;
  viewCode: string;
  committedGenerationId: string;
  identityPub: string;
  quicFinger: string;
  ts: number;
}): string {
  return [
    'qc-quic-ghb-v1',
    params.groupId,
    params.mergleRoot,
    params.viewCode,
    params.committedGenerationId,
    params.identityPub,
    params.quicFinger,
    String(params.ts),
  ].join('|');
}

/** agent.28 — QUIC link group discover advertise. */
export function canonicalQuicGroupAdv(params: {
  groupId: string;
  groupName: string;
  groupType: string;
  groupEpoch: number;
  identityId: string;
  quicFinger: string;
  ts: number;
}): string {
  return [
    'qc-quic-gadv-v1',
    params.groupId,
    params.groupName,
    params.groupType,
    String(params.groupEpoch),
    params.identityId,
    params.quicFinger,
    String(params.ts),
  ].join('|');
}

export async function signQuicIdentityHb(params: {
  identityId: string;
  identityPub: string;
  nickname: string;
  installationId: string;
  quicFinger: string;
  ts?: number;
}): Promise<{
  ts: number;
  sig: string;
  identityPub: string;
  nickname: string;
  installationId: string;
  quicFinger: string;
} | null> {
  const ts = params.ts ?? Date.now();
  const quicFinger = params.quicFinger.trim().toLowerCase();
  const nickname = params.nickname.trim();
  const installationId = params.installationId.trim();
  const message = canonicalQuicIdentityHb({
    identityPub: params.identityPub,
    nickname,
    installationId,
    quicFinger,
    ts,
  });
  let sig: string;
  try { sig = await signWithIdentityKey(params.identityId, message); } catch { return null; }
  return {
    ts,
    sig,
    identityPub: params.identityPub,
    nickname,
    installationId,
    quicFinger,
  };
}

/** Build one signed group-hb per group the identity currently belongs to. */
export async function buildSignedGroupHeartbeats(params: {
  db: SQLiteDatabase;
  identity: Identity;
  groups: Group[];
  discoveredPeers: DiscoveredPeer[];
  contacts?: Contact[];
}): Promise<SignedGroupHeartbeat[]> {
  const ts = Date.now();
  const out: SignedGroupHeartbeat[] = [];
  for (const group of params.groups) {
    const meta = await getGroupCryptoMeta(params.db, group.groupId);
    const mergleRoot =
      meta.groupMergleRoot ?? (await computeGroupMergleRoot(params.db, group.groupId));
    const viewCode = await computeViewCode({
      db: params.db,
      groupId: group.groupId,
      selfIdentityId: params.identity.identityId,
      discoveredPeers: params.discoveredPeers,
      contacts: params.contacts,
    });
    const signed = await signGroupHeartbeat({
      groupId: group.groupId,
      mergleRoot,
      viewCode,
      committedGenerationId: meta.committedGenerationId,
      identityId: params.identity.identityId,
      identityPub: params.identity.publicKey,
      ts,
    });
    if (!signed) continue;
    let advSig = '';
    try {
      advSig = await signWithIdentityKey(
        params.identity.identityId,
        canonicalGroupAdvertise({
            groupId: group.groupId,
            groupName: group.groupName,
            groupType: group.groupType,
            groupEpoch: group.groupEpoch,
            identityId: params.identity.identityId,
            ts: signed.ts,
        })
      );
    } catch {
      // Keep discovery alive if a legacy identity has no signing key.
    }
    out.push({
      groupId: group.groupId,
      mergleRoot,
      viewCode,
      committedGenerationId: meta.committedGenerationId,
      identityPub: params.identity.publicKey,
      ts: signed.ts,
      sig: signed.sig,
      identityId: params.identity.identityId,
      groupName: group.groupName,
      groupType: group.groupType,
      groupEpoch: group.groupEpoch,
      advSig,
    });
  }
  return out;
}

/**
 * agent.28 STEP3 — push signed identity/group heartbeats over QUIC only.
 * UDP STEP1 is endpoint-only (no identity signatures).
 */
export async function pushIdentityAndGroupHeartbeats(params: {
  db: SQLiteDatabase;
  identity: Identity;
  installationId: string;
  groups: Group[];
  discoveredPeers: DiscoveredPeer[];
  contacts?: Contact[];
}): Promise<void> {
  if (Platform.OS === 'android') {
    await lanTransport.refreshQuicLinkHeartbeats().catch(() => undefined);
    return;
  }
  const groupHbs = await buildSignedGroupHeartbeats({
    db: params.db,
    identity: params.identity,
    groups: params.groups,
    discoveredPeers: params.discoveredPeers,
    contacts: params.contacts,
  });
  try {
    await lanTransport.updateGroupPresence(groupHbs);
  } catch {
    // native cache for QUIC group hb push
  }

  try {
    const { pushQuicLinkHeartbeats } = await import('@/services/lan-quic-heartbeat');
    await pushQuicLinkHeartbeats({ ...params, groupHeartbeats: groupHbs });
  } catch {
    // best-effort
  }
}
