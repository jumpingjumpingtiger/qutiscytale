import { randomHex, sha256Hex } from '@/utils/crypto';

export async function createMessageId(): Promise<string> {
  return randomHex(16);
}

/** @deprecated groupId is now derived from the root signature (see deriveGroupIdFromRootSignature). */
export async function createGroupId(): Promise<string> {
  return randomHex(16);
}

/**
 * groupId = Hash(group_root_public_key || root_signature_over_creation_params).
 * Ties the id to proof-of-possession of the root key rather than pure
 * randomness (agent.14 §4.1: "derive the group ID from creation parameters signed by the group root key or a secure digest").
 */
export function deriveGroupIdFromRootSignature(
  groupRootPublicKeyHex: string,
  rootSignatureHex: string
): string {
  return sha256Hex(`${groupRootPublicKeyHex}|${rootSignatureHex}`).slice(0, 32);
}

export async function createFileId(): Promise<string> {
  return randomHex(16);
}

export async function createInstallationId(): Promise<string> {
  return randomHex(16);
}

export async function createConversationId(
  selfId: string,
  peerId: string
): Promise<string> {
  const [a, b] = [selfId, peerId].sort();
  return `p2p:${a}:${b}`;
}

export function createGroupConversationId(groupId: string): string {
  return `group:${groupId}`;
}

/** Point-to-point orderId = lamportId + localSeq (simplified for v1). */
export function buildP2pOrderId(lamportId: number, localSeq: number): string {
  return `${lamportId.toString().padStart(12, '0')}:${localSeq.toString().padStart(8, '0')}`;
}

/** Group orderId = groupEpoch + lamportId + senderNodeId + localSeq. */
export function buildGroupOrderId(params: {
  groupEpoch: number;
  lamportId: number;
  senderNodeId: string;
  localSeq: number;
}): string {
  const { groupEpoch, lamportId, senderNodeId, localSeq } = params;
  return [
    groupEpoch.toString().padStart(6, '0'),
    lamportId.toString().padStart(12, '0'),
    senderNodeId,
    localSeq.toString().padStart(8, '0'),
  ].join(':');
}

/**
 * Host bits of current IP under subnet mask, used only as senderNodeId
 * for breaking group order ties — not for identity.
 */
export function hostBitsFromIp(ip: string, prefixLength: number): string {
  const parts = ip.split('.').map((p) => Number(p));
  if (parts.length !== 4 || parts.some((n) => Number.isNaN(n))) {
    return '0000';
  }
  const ipNum =
    ((parts[0]! << 24) >>> 0) +
    ((parts[1]! << 16) >>> 0) +
    ((parts[2]! << 8) >>> 0) +
    (parts[3]! >>> 0);
  const hostBits = 32 - prefixLength;
  if (hostBits <= 0 || hostBits > 32) {
    return '0000';
  }
  const mask = hostBits === 32 ? 0xffffffff : (1 << hostBits) - 1;
  const host = ipNum & mask;
  return host.toString(16).padStart(Math.ceil(hostBits / 4), '0');
}
