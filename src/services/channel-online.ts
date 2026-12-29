import * as Network from 'expo-network';
import { Platform } from 'react-native';

import { getLanBoundHint, lanBoundHintsCompatible } from '@/services/lan-fingerprint';
import { lanTransport } from '@/services/lan-transport';
import type { Contact, DiscoveredPeer, Group, GroupMember } from '@/types/models';

function normId(id: string): string {
  return id.trim().toLowerCase();
}

function normKey(pk: string | null | undefined): string {
  return (pk ?? '').trim().toLowerCase();
}

/**
 * BUG-29/30: discovery-based online window.
 * Keep slightly above native `QUIC_PEER_TIMEOUT_MS` (3s) so a single missed
 * idhb does not flap; LAN peers should look offline within a few seconds.
 */
export const PEER_DISCOVERY_ONLINE_MS = 5 * 1000;

/**
 * BUG-19: inbound decryptable traffic covers a brief idhb gap while reachable.
 * Must stay short on LAN — otherwise Contacts stay "online" long after Discover drops.
 */
export const PEER_INBOUND_TRAFFIC_MS = 8 * 1000;

/** @deprecated use PEER_DISCOVERY_ONLINE_MS — kept for older call sites. */
export const PEER_REACHABILITY_MS = PEER_DISCOVERY_ONLINE_MS;

/**
 * BUG-29/30: after connect/send ECONNREFUSED (or equivalent), treat the peer
 * as transport-unreachable for a cooldown so outbox / UI stop hammering them.
 */
const transportDeadUntil = new Map<string, number>();
const TRANSPORT_DEAD_COOLDOWN_MS = 60 * 1000;

export function markPeerTransportDead(
  identityId: string,
  cooldownMs: number = TRANSPORT_DEAD_COOLDOWN_MS
): void {
  const id = normId(identityId);
  if (!id) return;
  const until = Date.now() + Math.max(5_000, cooldownMs);
  if (lanTransport.markPeerDead(id, until)) return;
  transportDeadUntil.set(id, until);
}

export function clearPeerTransportDead(identityId: string): void {
  const id = normId(identityId);
  if (lanTransport.clearPeerDead(id)) return;
  transportDeadUntil.delete(id);
}

export function isPeerTransportDead(identityId: string): boolean {
  const id = normId(identityId);
  const native = lanTransport.isPeerDead(id, Date.now());
  if (native !== null) return native;
  const until = transportDeadUntil.get(id);
  if (!until) return false;
  if (Date.now() >= until) {
    transportDeadUntil.delete(normId(identityId));
    return false;
  }
  return true;
}

/**
 * BUG-19 (false-offline): last time we successfully received *decryptable*
 * traffic from a peer/member (any verified inbound message or system frame).
 * Discovery (`discoveredAt`) can go stale between NSD refreshes even while the
 * peer is clearly reachable — we just decoded a message from them — so treat
 * recent inbound traffic as a first-class liveness signal. Populated by the
 * inbox on every successful receive (see `recordInboundTraffic`).
 */
const inboundTrafficAt = new Map<string, number>();

export function recordInboundTraffic(identityId: string, ts: number = Date.now()): void {
  const id = normId(identityId);
  if (!id) return;
  const storedNatively = lanTransport.recordPeerTraffic(id, ts);
  const prev = inboundTrafficAt.get(id) ?? 0;
  if (!storedNatively && ts > prev) inboundTrafficAt.set(id, ts);
  // Successful inbound traffic proves the peer is reachable right now.
  clearPeerTransportDead(id);
}

export function hasRecentInboundTraffic(identityId: string): boolean {
  const id = normId(identityId);
  const native = lanTransport.isPeerRecentlyLive(id, Date.now(), PEER_DISCOVERY_ONLINE_MS, PEER_INBOUND_TRAFFIC_MS);
  if (native !== null) return native && !isPeerTransportDead(id);
  const seen = inboundTrafficAt.get(id);
  if (!seen) return false;
  return Date.now() - seen <= PEER_INBOUND_TRAFFIC_MS;
}

/**
 * Last time discovery/hb said this identity is on the LAN (not roster ghosts).
 * Used by BD TCP fan-out so we do not burn ~10s connect timeouts on stale members.
 */
const discoveryLiveAt = new Map<string, number>();

export function notePeerDiscoveryLive(identityId: string, ts: number = Date.now()): void {
  const id = normId(identityId);
  if (!id) return;
  if (lanTransport.notePeerLive(id, ts)) return;
  const prev = discoveryLiveAt.get(id) ?? 0;
  if (ts > prev) discoveryLiveAt.set(id, ts);
}

/** True if discovery/hb or recent inbound traffic says the peer is reachable. */
export function isPeerLiveOnLan(identityId: string): boolean {
  const id = normId(identityId);
  if (!id) return false;
  if (isPeerTransportDead(id)) return false;
  const native = lanTransport.isPeerRecentlyLive(id, Date.now(), PEER_DISCOVERY_ONLINE_MS, PEER_INBOUND_TRAFFIC_MS);
  if (native !== null) return native;
  if (hasRecentInboundTraffic(id)) return true;
  const seen = discoveryLiveAt.get(id);
  if (!seen) return false;
  return Date.now() - seen <= PEER_DISCOVERY_ONLINE_MS;
}

/**
 * P2P / member online: match discovered peer by identityId (case-insensitive)
 * or by publicKey when the roster id drifted (reinstall / stale sync).
 * BUG-29: discovery older than PEER_DISCOVERY_ONLINE_MS counts as offline.
 * BUG-19: recently-received decryptable traffic also counts as online.
 * BUG-30: a recent transport failure forces offline for the cooldown window.
 */
export function isPeerOnline(
  peerIdentityId: string,
  discoveredPeers: DiscoveredPeer[],
  publicKey?: string | null
): boolean {
  const id = normId(peerIdentityId);
  if (!id) return false;
  const now = Date.now();
  const pk = normKey(publicKey);
  const native = lanTransport.isPeerOrPublicKeyRecentlyLive(id, pk, now, PEER_DISCOVERY_ONLINE_MS, PEER_INBOUND_TRAFFIC_MS);
  if (native !== null) return native;
  if (isPeerTransportDead(id)) return false;
  const fresh = discoveredPeers.filter(
    (p) => now - (p.discoveredAt || 0) <= PEER_DISCOVERY_ONLINE_MS
  );
  if (fresh.some((p) => normId(p.identityId) === id)) return true;
  if (pk.length > 0) {
    if (fresh.some((p) => normKey(p.publicKey) === pk)) return true;
  }
  if (hasRecentInboundTraffic(id)) return true;
  return false;
}

/**
 * Group Members online — also follows Contacts when the roster identityId
 * drifted but the same person is already online as a contact.
 */
export function isGroupMemberOnline(
  member: Pick<GroupMember, 'identityId' | 'publicKey' | 'nickname'>,
  discoveredPeers: DiscoveredPeer[],
  contacts: Contact[] = []
): boolean {
  if (isPeerOnline(member.identityId, discoveredPeers, member.publicKey)) {
    return true;
  }

  const pk = normKey(member.publicKey);
  if (pk) {
    const byKey = contacts.find((c) => normKey(c.publicKey) === pk);
    if (byKey && isPeerOnline(byKey.identityId, discoveredPeers, byKey.publicKey)) {
      return true;
    }
  }

  const nick = member.nickname.trim().toLowerCase();
  if (nick.length > 1) {
    const matches = contacts.filter((c) => c.nickname.trim().toLowerCase() === nick);
    if (
      matches.length === 1 &&
      isPeerOnline(matches[0].identityId, discoveredPeers, matches[0].publicKey)
    ) {
      return true;
    }
  }

  return false;
}

/**
 * agent.14 §4.4: last time we saw a valid *signed* group heartbeat naming
 * this (groupId, identityId) pair. Populated from native's `onGroupHeartbeat`
 * (already signature-verified) — see `AppProvider`.
 */
const groupHeartbeatSeenAt = new Map<string, number>();

function groupHbKey(groupId: string, identityId: string): string {
  return `${groupId}::${normId(identityId)}`;
}

export function recordGroupHeartbeatSeen(
  groupId: string,
  identityId: string,
  ts: number = Date.now()
): void {
  if (lanTransport.recordGroupHeartbeatSeen(groupId, identityId, ts)) return;
  const key = groupHbKey(groupId, identityId);
  const prev = groupHeartbeatSeenAt.get(key) ?? 0;
  if (ts > prev) groupHeartbeatSeenAt.set(key, ts);
}

export function getGroupHeartbeatSeenAt(groupId: string, identityId: string): number | null {
  return groupHeartbeatSeenAt.get(groupHbKey(groupId, identityId)) ?? null;
}

export function isGroupHeartbeatFresh(groupId: string, identityId: string): boolean {
  const native = lanTransport.isGroupHeartbeatFresh(groupId, identityId, Date.now(), PEER_INBOUND_TRAFFIC_MS);
  if (native !== null) return native;
  const seen = getGroupHeartbeatSeenAt(groupId, identityId);
  if (!seen) return false;
  // Group hb cycles one group per native tick; allow the longer inbound window
  // so multi-group devices don't flicker offline between cycles.
  return Date.now() - seen <= PEER_INBOUND_TRAFFIC_MS;
}

export function clearGroupHeartbeats(groupId: string): void {
  if (lanTransport.clearGroupHeartbeats(groupId)) return;
  const prefix = `${groupId}::`;
  for (const key of [...groupHeartbeatSeenAt.keys()]) {
    if (key.startsWith(prefix)) groupHeartbeatSeenAt.delete(key);
  }
}

/**
 * Group-scoped online check: general LAN discovery OR a fresh signed group
 * heartbeat naming this member for this specific group (agent.14 §4.4). Use
 * this (instead of `isGroupMemberOnline`) wherever a per-group hb signal
 * should count — e.g. `view_code` (agent.14 §4.3).
 */
export function isGroupMemberOnlineForGroup(
  groupId: string,
  member: Pick<GroupMember, 'identityId' | 'publicKey' | 'nickname'>,
  discoveredPeers: DiscoveredPeer[],
  contacts: Contact[] = []
): boolean {
  if (isGroupMemberOnline(member, discoveredPeers, contacts)) return true;
  return isGroupHeartbeatFresh(groupId, member.identityId);
}

/**
 * Resolve discovered peer for a roster member (id / publicKey drift).
 */
export function findDiscoveredPeerForMember(
  member: Pick<GroupMember, 'identityId' | 'publicKey'>,
  discoveredPeers: DiscoveredPeer[]
): DiscoveredPeer | undefined {
  const id = normId(member.identityId);
  const byId = discoveredPeers.find((p) => normId(p.identityId) === id);
  if (byId) return byId;
  const pk = normKey(member.publicKey);
  if (!pk) return undefined;
  return discoveredPeers.find((p) => normKey(p.publicKey) === pk);
}

async function isOnLanWifi(): Promise<boolean> {
  // Read the current transport first. An endpoint can survive a Wi‑Fi →
  // cellular transition briefly; accepting it before this check made an
  // unbound group stay Online on pure cellular data.
  const state = await Network.getNetworkStateAsync().catch(() => null);
  if (!state || state.isConnected === false) return false;

  const type = state.type;
  // Cellular is authoritative: a stale endpoint from the previous Wi‑Fi
  // session must not keep a LAN group Online after Wi‑Fi → cellular.
  if (type === Network.NetworkStateType.CELLULAR) return false;

  // Android VPN networks can report VPN as the active transport even when
  // their underlying network is Wi‑Fi. The native endpoint is derived from
  // the current Wi‑Fi Network's LinkProperties, so it is a stronger LAN signal
  // than the VPN-facing active-network type. Keep the explicit cellular check
  // above to avoid accepting a stale endpoint on mobile data.
  try {
    const endpoint = await lanTransport.getLocalEndpoint();
    if (endpoint?.host && endpoint.port > 0) return true;
  } catch {
    // ignore and fall through to the transport/IP checks
  }

  // A stale native LAN endpoint can survive a Wi‑Fi → cellular transition for
  // a short period. Without a current native endpoint, only an explicitly
  // reported Wi‑Fi transport is accepted; other types fail closed.
  const isWifi =
    type === Network.NetworkStateType.WIFI ||
    String(type ?? '').toUpperCase() === String(Network.NetworkStateType.WIFI).toUpperCase();
  if (!isWifi) return false;

  // Confirm we have a usable local IPv4 when possible. A reported Wi‑Fi
  // transport with no address is still allowed because some OEMs delay the
  // address callback during association; the next network revision rechecks.
  const ip = Platform.OS === 'android'
    ? await lanTransport.getWifiIpv4()
    : await Network.getIpAddressAsync().catch(() => null);
  if (ip && (ip === '0.0.0.0' || ip.startsWith('10.10.'))) return false;
  return true;
}

/**
 * BUG-16: whether LAN discovery is currently running. A group channel is only
 * "online" (able to send without queuing) while discovery is active — mirrors
 * the user-facing model: a group is reachable only when this phone is on the
 * LAN AND has discovery on. Android reads NativeDiscoverySnapshot's running
 * state directly; other platforms retain the AppProvider-owned fallback.
 */
let discoveryActive = false;

export function setDiscoveryActive(value: boolean): void {
  // Current Android discovery is owned by NativeDiscoverySnapshot. Retain the
  // JS mirror only when an older Android module lacks the native state query.
  if (Platform.OS === 'android' && lanTransport.isDiscoveryRunning() !== null) return;
  discoveryActive = value;
}

export function isDiscoveryActive(): boolean {
  const nativeState = lanTransport.isDiscoveryRunning();
  if (nativeState !== null) return nativeState;
  return discoveryActive;
}

/**
 * Group channel online (agent.7 / agent.15, refined for BUG-16). A group is
 * "online" (messages send as delivered rather than queuing) purely from LOCAL
 * conditions — never from whether individual peers are currently reachable:
 * - discovery off / native unavailable → offline queue
 * - cellular (not on a LAN) → offline queue
 * - lan_unbound on any Wi‑Fi / LAN → online
 * - lan_bound only on the originally-bound Wi‑Fi (BSSID) → online
 *
 * Foreground gating belongs to the transport send path, not channel presence.
 * Android reads NativeDiscoverySnapshot directly so RN lifecycle-event lag
 * cannot briefly report stale Online after Discover stops. Other platforms may
 * pass `discoveryOn` from their provider-owned lifecycle state.
 */
export async function isGroupChannelOnline(
  group: Group,
  opts?: { discoveryOn?: boolean }
): Promise<boolean> {
  if (!lanTransport.isNativeAvailable()) {
    return false;
  }
  if (Platform.OS === 'android') {
    let nativeOnline: boolean | null;
    try {
      nativeOnline = await lanTransport.isGroupChannelOnline(group.groupType, group.boundLanHint ?? null);
    } catch {
      // An installed Android owner that cannot evaluate LAN state must fail
      // closed. Do not fall back to exporting the device BSSID/subnet into JS.
      return false;
    }
    if (nativeOnline !== null) return nativeOnline;
  }
  const discoveryOn = Platform.OS === 'android'
    ? isDiscoveryActive()
    : opts?.discoveryOn ?? discoveryActive;
  if (!discoveryOn) return false;

  const onLan = await isOnLanWifi();
  if (!onLan) return false;

  if (group.groupType === 'lan_bound') {
    const current = await getLanBoundHint();
    return lanBoundHintsCompatible(group.boundLanHint, current);
  }

  return true;
}
