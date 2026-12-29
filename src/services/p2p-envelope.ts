/**
 * agent.14 §7.6 — P2P application envelope.
 * clear_header stays minimal; business fields live in encrypted_body.
 */

import {
  aeadDecryptUtf8,
  aeadEncryptUtf8,
  openFromEncPrivateKey,
  sealToEncPublicKey,
} from '@/utils/aead';
import { openIdentityPrekey } from '@/db/secure-keys';
import { LanTransportNative } from 'lan-transport';
import { Platform } from 'react-native';

export const ENVELOPE_MAGIC = 'qc1';
export const PROTOCOL_VERSION_ENCRYPTED = 2;

export type OuterType = 'prekey_sealed' | 'session' | 'plaintext_legacy';

export type InnerType =
  | 'p2p_content'
  | 'group_content'
  | 'system'
  | 'ack';

export type ClearHeader = {
  magic: typeof ENVELOPE_MAGIC;
  protocolVersion: typeof PROTOCOL_VERSION_ENCRYPTED;
  outerType: OuterType;
  fromIdentityId: string;
  ephPublicKey?: string;
  /** Double Ratchet header fields (clear). */
  ratchetDhPub?: string;
  ratchetN?: number;
  ratchetPn?: number;
};

export type InnerPayload = {
  innerType: InnerType;
  body: string;
  messageId: string;
  conversationId?: string;
  groupId?: string;
  groupEpoch?: number;
  generationId?: string;
  groupSeq?: number;
  groupLayerCiphertext?: string;
  /** Cross-generation optional resend marker (agent.14 §1.2). */
  backfill?: boolean;
};

export type WireEnvelopeV2 = {
  h: ClearHeader;
  /** AEAD(sealed JSON InnerPayload) or legacy string. */
  b: string;
};

export function isWireEnvelopeV2(raw: string): boolean {
  if (!raw.startsWith('{')) return false;
  try {
    const parsed = JSON.parse(raw) as WireEnvelopeV2;
    return parsed?.h?.magic === ENVELOPE_MAGIC && parsed.h.protocolVersion === 2;
  } catch {
    return false;
  }
}

export async function sealP2pBody(params: {
  fromIdentityId: string;
  recipientEncPublicKey: string;
  inner: InnerPayload;
  aad?: string;
}): Promise<string> {
  const innerJson = JSON.stringify(params.inner);
  const { ephPublicKey, sealed } = await sealToEncPublicKey({
    recipientEncPublicKey: params.recipientEncPublicKey,
    plaintext: innerJson,
    aad: params.aad ?? params.fromIdentityId,
  });
  const wire: WireEnvelopeV2 = {
    h: {
      magic: ENVELOPE_MAGIC,
      protocolVersion: PROTOCOL_VERSION_ENCRYPTED,
      outerType: 'prekey_sealed',
      fromIdentityId: params.fromIdentityId,
      ephPublicKey,
    },
    b: sealed,
  };
  return JSON.stringify(wire);
}

export async function openP2pBody(params: {
  wire: string;
  recipientEncPrivateKey?: string;
  recipientIdentityId?: string;
  aad?: string;
  /** Optional: open session ratchet envelopes. */
  openSession?: (args: {
    sealed: string;
    fromIdentityId: string;
    ratchetDhPub?: string;
    ratchetN?: number;
    ratchetPn?: number;
    aad?: string;
  }) => string | Promise<string>;
}): Promise<InnerPayload> {
  const parsed = JSON.parse(params.wire) as WireEnvelopeV2;
  const nativeLanTransport = LanTransportNative;
  if (parsed.h?.magic !== ENVELOPE_MAGIC || parsed.h.protocolVersion !== 2) {
    throw new Error('Unsupported envelope');
  }
  if (
    Platform.OS === 'android' &&
    params.recipientIdentityId &&
    parsed.h.fromIdentityId &&
    nativeLanTransport?.openP2pEnvelopeNative
  ) {
    const innerJson = await nativeLanTransport.openP2pEnvelopeNative(
      params.recipientIdentityId,
      parsed.h.fromIdentityId,
      params.wire,
      params.aad ?? parsed.h.fromIdentityId
    );
    return JSON.parse(innerJson) as InnerPayload;
  }
  if (parsed.h.outerType === 'session') {
    if (!params.openSession) throw new Error('Session envelope requires openSession');
    const innerJson = await params.openSession({
      sealed: parsed.b,
      fromIdentityId: parsed.h.fromIdentityId,
      ratchetDhPub: parsed.h.ratchetDhPub,
      ratchetN: parsed.h.ratchetN,
      ratchetPn: parsed.h.ratchetPn,
      aad: params.aad ?? parsed.h.fromIdentityId,
    });
    return JSON.parse(innerJson) as InnerPayload;
  }
  if (parsed.h.outerType !== 'prekey_sealed' || !parsed.h.ephPublicKey) {
    throw new Error('Unsupported outer type');
  }
  const aad = params.aad ?? parsed.h.fromIdentityId;
  const innerJson = params.recipientIdentityId
    ? await openIdentityPrekey(params.recipientIdentityId, parsed.h.ephPublicKey, parsed.b, aad)
    : params.recipientEncPrivateKey
      ? await openFromEncPrivateKey({ recipientEncPrivateKey: params.recipientEncPrivateKey, ephPublicKey: parsed.h.ephPublicKey, sealed: parsed.b, aad })
      : (() => { throw new Error('Identity key or private key required to open prekey envelope'); })();
  return JSON.parse(innerJson) as InnerPayload;
}
