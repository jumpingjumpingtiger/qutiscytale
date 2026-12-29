import { validPlazaInfo } from '@/services/plaza-protocol';
import type { QrPayload } from '@/types/models';

function isText(value: unknown): value is string {
  return typeof value === 'string' && value.trim().length > 0;
}

export function parsePayload(raw: string): QrPayload | null {
  try {
    const data = JSON.parse(raw) as Record<string, unknown>;
    if (data?.kind === 'plaza') return data.v === 1 && validPlazaInfo(data) ? data as unknown as QrPayload : null;
    if (data?.kind === 'identity') {
      return isText(data.identityId) && isText(data.publicKey) && isText(data.nickname)
        ? (data as unknown as QrPayload)
        : null;
    }
    if (data?.kind === 'group_discover') {
      return isText(data.groupId) &&
        isText(data.groupName) &&
        (data.groupType === 'lan_bound' || data.groupType === 'lan_unbound') &&
        isText(data.hostIdentityId) &&
        typeof data.expiredAt === 'number'
        ? (data as unknown as QrPayload)
        : null;
    }
    if (data?.kind === 'group_invite') {
      // Legacy QR: still parse, but scan treats as discovery → request join (plan B).
      return isText(data.groupId) &&
        isText(data.groupName) &&
        (data.groupType === 'lan_bound' || data.groupType === 'lan_unbound') &&
        isText(data.groupRootPublicKey) &&
        isText(data.joinToken) &&
        typeof data.expiredAt === 'number' &&
        data.grantChain != null
        ? (data as unknown as QrPayload)
        : null;
    }
    if (data?.kind === 'file_ticket') {
      return isText(data.fileId) &&
        isText(data.fileTicket) &&
        isText(data.fileName) &&
        typeof data.fileSize === 'number' &&
        data.fileSize >= 0 &&
        typeof data.expiredAt === 'number'
        ? (data as unknown as QrPayload)
        : null;
    }
    if (data?.kind === 'migration') {
      // v2: DH offer QR (no wrapKey / file ticket yet)
      if (data.v === 2) {
        return isText(data.sessionId) &&
          isText(data.transPubKeyA) &&
          isText(data.host) &&
          typeof data.port === 'number' &&
          (typeof data.quicPort === 'number' ? data.quicPort > 0 : data.port > 0) &&
          (isText(data.quicCertFp) || typeof data.quicPort === 'number') &&
          isText(data.token) &&
          typeof data.tokenExp === 'number' &&
          isText(data.senderIdentityId)
          ? (data as unknown as QrPayload)
          : null;
      }
      // legacy v1
      return isText(data.fileId) &&
        isText(data.fileTicket) &&
        isText(data.fileName) &&
        typeof data.fileSize === 'number' &&
        data.fileSize >= 0 &&
        typeof data.expiredAt === 'number'
        ? (data as unknown as QrPayload)
        : null;
    }
    if (data?.kind === 'room_passphrase') {
      return data.v === 1 &&
        (data.mode === 'pin6' || data.mode === 'phrase') &&
        isText(data.secret) &&
        typeof data.expiresAt === 'number'
        ? (data as unknown as QrPayload)
        : null;
    }
    return null;
  } catch {
    return null;
  }
}

