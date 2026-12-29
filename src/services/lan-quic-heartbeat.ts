/**
 * agent.28 — push signed identity/group heartbeats over verified QUIC links.
 */

import type { SQLiteDatabase } from 'expo-sqlite';
import { Platform } from 'react-native';

import { ensureIdentitySigningKeyAvailable, signWithIdentityKey } from '@/db/secure-keys';
import { getGroupCryptoMeta } from '@/services/group-crypto';
import { computeGroupMergleRoot } from '@/services/group-view-sync';
import {
  buildSignedGroupHeartbeats,
  canonicalQuicGroupAdv,
  canonicalQuicGroupHb,
  signQuicIdentityHb,
  type SignedGroupHeartbeat,
} from '@/services/lan-heartbeat';
import { lanTransport } from '@/services/lan-transport';
import { computeViewCode } from '@/services/view-code';
import type { Contact, DiscoveredPeer, Group, Identity } from '@/types/models';

export type QuicLinkTarget = {
  connectionId: string;
  peerIdentityId?: string;
  quicFinger: string;
  host: string;
  quicPort: number;
  verified: boolean;
};

export async function pushQuicLinkHeartbeats(params: {
  db: SQLiteDatabase;
  identity: Identity;
  installationId: string;
  groups: Group[];
  discoveredPeers: DiscoveredPeer[];
  contacts?: Contact[];
  groupHeartbeats?: SignedGroupHeartbeat[];
}): Promise<void> {
  if (!lanTransport.isNativeAvailable()) return;
  if (Platform.OS === 'android') {
    await lanTransport.refreshQuicLinkHeartbeats().catch(() => undefined);
    return;
  }
  const groupBatch = params.groupHeartbeats ?? await buildSignedGroupHeartbeats({
    db: params.db,
    identity: params.identity,
    groups: params.groups,
    discoveredPeers: params.discoveredPeers,
    contacts: params.contacts,
  });
  const canSignNatively = await ensureIdentitySigningKeyAvailable(params.identity.identityId);
  const nativePushed = canSignNatively && await lanTransport.prepareAndPushQuicLinkHeartbeats({
    identityId: params.identity.identityId,
    identityPub: params.identity.publicKey,
    nickname: params.identity.nickname,
    installationId: params.installationId,
    groups: groupBatch.map((group) => ({
      groupId: group.groupId,
      mergleRoot: group.mergleRoot,
      viewCode: group.viewCode,
      committedGenerationId: group.committedGenerationId,
      identityPub: group.identityPub,
      ts: group.ts,
      groupName: group.groupName,
      groupType: group.groupType,
      groupEpoch: group.groupEpoch,
    })),
  });
  if (nativePushed) return;

  const targets = await lanTransport.getQuicLinkTargets();
  if (targets.length === 0) return;
  const endpoint = await lanTransport.getLocalEndpoint();
  const groupById = new Map(groupBatch.map((g) => [g.groupId, g]));

  const peers: Array<{
    peerIdentityId: string;
    identityHb?: Record<string, unknown>;
    groupHbs?: Record<string, unknown>[];
    groupAdv?: Record<string, unknown>;
  }> = [];

  for (const target of targets) {
    let peerId = target.peerIdentityId?.trim();
    if (!peerId) {
      // STEP2 unbound session — route hb by connectionId (transparent to Discover).
      peerId = target.connectionId;
    }
    if (!peerId || peerId === params.identity.identityId) continue;
    const quicFinger = target.quicFinger.trim().toLowerCase();
    const idHb = await signQuicIdentityHb({
      identityId: params.identity.identityId,
      identityPub: params.identity.publicKey,
      nickname: params.identity.nickname,
      installationId: params.installationId,
      quicFinger,
    });
    if (!idHb) continue;

    const groupHbs: Record<string, unknown>[] = [];
    const advRows: SignedGroupHeartbeat[] = [];

    {
      for (const group of params.groups) {
        const g = groupById.get(group.groupId);
        if (!g) continue;
        const ts = g.ts;
        const gSig = await signWithIdentityKey(
          params.identity.identityId,
          canonicalQuicGroupHb({
            groupId: g.groupId,
            mergleRoot: g.mergleRoot,
            viewCode: g.viewCode,
            committedGenerationId: g.committedGenerationId,
            identityPub: g.identityPub,
            quicFinger,
            ts,
          })
        );
        groupHbs.push({
          groupId: g.groupId,
          mergleRoot: g.mergleRoot,
          viewCode: g.viewCode,
          committedGenerationId: g.committedGenerationId,
          identityPub: g.identityPub,
          quicFinger,
          ts,
          sig: gSig,
        });
        if (g.advSig && g.groupName) {
          advRows.push(g);
        }
      }
    }

    peers.push({
      peerIdentityId: peerId,
      identityHb: {
        identityPub: idHb.identityPub,
        nickname: idHb.nickname,
        installationId: idHb.installationId,
        quicFinger: idHb.quicFinger,
        ts: idHb.ts,
        sig: idHb.sig,
      },
      groupHbs,
    });

    if (advRows.length > 0 && endpoint) {
      for (const g of advRows) {
        const advSig = await signWithIdentityKey(
          params.identity.identityId,
          canonicalQuicGroupAdv({
            groupId: g.groupId,
            groupName: g.groupName ?? '',
            groupType: g.groupType ?? 'lan_unbound',
            groupEpoch: g.groupEpoch ?? 0,
            identityId: params.identity.identityId,
            quicFinger,
            ts: g.ts,
          })
        );
        peers.push({
          peerIdentityId: peerId,
          groupAdv: {
            groupId: g.groupId,
            groupName: g.groupName,
            groupType: g.groupType,
            groupEpoch: g.groupEpoch,
            identityId: params.identity.identityId,
            identityPub: g.identityPub,
            quicFinger,
            ts: g.ts,
            sig: advSig,
            host: endpoint.host,
            port: endpoint.port,
            quicPort: endpoint.quicPort ?? endpoint.port,
          },
        });
      }
    }
  }

  if (peers.length === 0) return;
  try {
    await lanTransport.pushQuicLinkHeartbeats({ peers });
  } catch {
    // best-effort
  }
}

/** After native dial completes, push link hb immediately for that peer. */
export async function pushQuicLinkHeartbeatsForPeer(params: {
  db: SQLiteDatabase;
  identity: Identity;
  peerIdentityId: string;
  quicFinger: string;
  groups: Group[];
  discoveredPeers: DiscoveredPeer[];
  contacts?: Contact[];
  installationId?: string;
}): Promise<void> {
  await pushQuicLinkHeartbeats({
    db: params.db,
    identity: params.identity,
    installationId: params.installationId ?? '',
    groups: params.groups,
    discoveredPeers: params.discoveredPeers,
    contacts: params.contacts,
  });
}
