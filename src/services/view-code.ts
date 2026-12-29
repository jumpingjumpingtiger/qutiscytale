/**
 * agent.14 §4.3 — `view_code`: fingerprint of the currently online + active
 * member set for a group (distinct from `group_mergle_root`, which fingerprints
 * the full static view including offline/left members).
 *
 *   view_code = sha256(sorted(online_active_member_ids).join('|') + '|' + groupId)
 *
 * "Online" follows agent.14 §1.2/§4.3: discovered within PEER_REACHABILITY_MS
 * (10 min) — see `channel-online.ts`. A fresh signed group heartbeat for this
 * specific group also counts (agent.14 §4.4), since it directly proves the
 * member is online *for this group*, even if general LAN discovery lags.
 */

import type { SQLiteDatabase } from 'expo-sqlite';

import { repo } from '@/db/repository';
import { isGroupMemberOnlineForGroup } from '@/services/channel-online';
import { listViewRecords } from '@/services/group-view-sync';
import type { Contact, DiscoveredPeer, GroupMember } from '@/types/models';
import { sha256Hex } from '@/utils/crypto';

/** Members whose static-view membership is `active`, falling back to the roster. */
export async function listActiveMemberIds(
  db: SQLiteDatabase,
  groupId: string
): Promise<string[]> {
  const records = await listViewRecords(db, groupId);
  if (records.length > 0) {
    return records.filter((r) => r.status === 'active').map((r) => r.memberId);
  }
  // Static view not bootstrapped yet (e.g. legacy group) — roster is the best guess.
  const members = await repo.listGroupMembers(db, groupId);
  return members.map((m) => m.identityId);
}

/** Active member ids currently reachable (self always counts as online). */
export async function listOnlineActiveMemberIds(params: {
  db: SQLiteDatabase;
  groupId: string;
  selfIdentityId: string;
  discoveredPeers: DiscoveredPeer[];
  contacts?: Contact[];
}): Promise<string[]> {
  const activeIds = await listActiveMemberIds(params.db, params.groupId);
  const members = await repo.listGroupMembers(params.db, params.groupId);
  const byId = new Map(members.map((m) => [m.identityId, m]));
  const contacts = params.contacts ?? [];

  const online: string[] = [];
  for (const id of activeIds) {
    if (id === params.selfIdentityId) {
      online.push(id);
      continue;
    }
    const member: Pick<GroupMember, 'identityId' | 'publicKey' | 'nickname'> =
      byId.get(id) ?? { identityId: id, publicKey: '', nickname: id.slice(0, 8) };
    if (
      isGroupMemberOnlineForGroup(params.groupId, member, params.discoveredPeers, contacts)
    ) {
      online.push(id);
    }
  }
  return online;
}

/** Pure hash — callers that already resolved the online id set can call this directly. */
export function computeViewCodeFromIds(onlineActiveMemberIds: string[], groupId: string): string {
  const sorted = [...new Set(onlineActiveMemberIds)].sort();
  return sha256Hex(`${sorted.join('|')}|${groupId}`);
}

export async function computeViewCode(params: {
  db: SQLiteDatabase;
  groupId: string;
  selfIdentityId: string;
  discoveredPeers: DiscoveredPeer[];
  contacts?: Contact[];
}): Promise<string> {
  const onlineIds = await listOnlineActiveMemberIds(params);
  return computeViewCodeFromIds(onlineIds, params.groupId);
}
