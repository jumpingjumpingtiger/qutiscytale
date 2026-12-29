import type { SQLiteDatabase } from 'expo-sqlite';

import { repo } from '@/db/repository';
import { signWithIdentityKey } from '@/db/secure-keys';
import { lanTransport } from '@/services/lan-transport';
import { PROTOCOL_VERSION_ENCRYPTED, sealP2pBody } from '@/services/p2p-envelope';
import { encodeSystemPayload, SYS } from '@/services/system-protocol';
import { createMessageId } from '@/utils/ids';

export async function sendSystemToPeer(params: {
  selfIdentityId: string;
  selfInstallationId: string;
  peerIdentityId: string;
  prefix: string;
  body: unknown;
  /** Preferred: pass the SQLiteProvider db. Avoid openDatabaseSync (NPE races). */
  db?: SQLiteDatabase;
  /** Optional direct endpoint (e.g. migration QR) when peer map is cold. */
  host?: string;
  port?: number;
  /** Refuse the legacy plaintext fallback for privacy-sensitive control data. */
  requireEncrypted?: boolean;
  /** Group roster member encryption key when the peer is not a friend. */
  recipientEncPublicKey?: string;
}): Promise<void> {
  if (!lanTransport.isNativeAvailable() || !lanTransport.isForegroundCapable()) {
    return;
  }
  let contactEncPublicKey = params.recipientEncPublicKey;
  if (await lanTransport.sendSystemMessageNative({
    selfIdentityId: params.selfIdentityId,
    selfInstallationId: params.selfInstallationId,
    peerIdentityId: params.peerIdentityId,
    prefix: params.prefix,
    body: params.body,
    recipientEncPublicKey: contactEncPublicKey,
    host: params.host,
    port: params.port,
    requireEncrypted: params.requireEncrypted,
  })) return;

  const messageId = await createMessageId();
  const createdAt = Date.now();
  const systemText = encodeSystemPayload(params.prefix, params.body);
  try {
    if (!contactEncPublicKey && params.db) {
      contactEncPublicKey = (await repo.getContact(params.db, params.peerIdentityId))?.encPublicKey || undefined;
    }
  } catch {
    // Preserve the current best-effort plaintext fallback for legacy contacts.
  }

  let ciphertext = systemText;
  let protocolVersion = 1;
  try {
    // Only use the caller-provided db — a second openDatabaseSync('qutiscytale.db')
    // alongside SQLiteProvider has caused NativeDatabase.prepareAsync NPEs on Android.
    const recipientEncPublicKey = contactEncPublicKey;
    if (recipientEncPublicKey) {
      ciphertext = await sealP2pBody({
        fromIdentityId: params.selfIdentityId,
        recipientEncPublicKey,
        inner: {
          innerType: 'system',
          body: systemText,
          messageId,
        },
      });
      protocolVersion = PROTOCOL_VERSION_ENCRYPTED;
    }
  } catch (error) {
    if (params.requireEncrypted) throw error;
    ciphertext = systemText;
    protocolVersion = 1;
  }

  if (params.requireEncrypted && protocolVersion !== PROTOCOL_VERSION_ENCRYPTED) {
    throw new Error('Encrypted system channel unavailable');
  }

  const digest = `${messageId}|system|${createdAt}`;
  let sendSignature = '';
  try { sendSignature = await signWithIdentityKey(params.selfIdentityId, digest); } catch {}
  await lanTransport.sendP2pMessage({
    peerIdentityId: params.peerIdentityId,
    host: params.host,
    port: params.port,
    payload: {
      protocolVersion,
      messageId,
      orderId: `${createdAt}`,
      messageType: 'system',
      messageFrom: params.selfIdentityId,
      messageTo: params.peerIdentityId,
      senderIdentityId: params.selfIdentityId,
      senderInstallationId: params.selfInstallationId,
      createdAt,
      nonce: messageId,
      ciphertext,
      messageDigest: digest,
      sendSignature,
    },
  });
}

/** Push nickname to currently discovered peers before NSD re-register. */
export async function broadcastNicknameUpdate(params: {
  selfIdentityId: string;
  selfInstallationId: string;
  selfPublicKey: string;
  nickname: string;
  peerIdentityIds: string[];
}): Promise<void> {
  const body = {
    identityId: params.selfIdentityId,
    publicKey: params.selfPublicKey,
    nickname: params.nickname,
  };
  await Promise.allSettled(
    params.peerIdentityIds.map((peerIdentityId) =>
      sendSystemToPeer({
        selfIdentityId: params.selfIdentityId,
        selfInstallationId: params.selfInstallationId,
        peerIdentityId,
        prefix: SYS.nicknameUpdate,
        body,
      })
    )
  );
}
