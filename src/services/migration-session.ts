/**
 * In-memory state for the encrypted LAN migration offerer (device A).
 * QR carries X25519 transPubKeyA + host/port + one-shot token; AES is derived
 * after B's hello (transPubKeyB) — wrapKey never appears in the QR.
 */
import {
  aeadDecrypt,
  aeadEncrypt,
  generateX25519KeyPair,
  hkdfSha256,
  x25519SharedSecret,
} from '@/utils/aead';
import { randomHex, utf8Decode, utf8Encode } from '@/utils/crypto';
import { Platform } from 'react-native';
import { requireNativeModule } from 'expo';

type NativeMigrationCryptoModule = {
  beginMigrationCrypto(sessionId: string): Promise<string>;
  deriveMigrationCrypto(sessionId: string, peerPublicKey: string): Promise<void>;
  sealMigrationCrypto(sessionId: string, aad: string, plaintext: string): Promise<string>;
  openMigrationCrypto(sessionId: string, aad: string, ciphertext: string): Promise<string>;
  clearMigrationCrypto(sessionId: string): Promise<void>;
  sealMigrationFile(sessionId: string, aad: string, inputUri: string, outputUri: string): Promise<{ fileSize: number; fileHash: string }>;
  openMigrationFile(sessionId: string, aad: string, inputUri: string, outputUri: string): Promise<{ fileSize: number; fileHash: string }>;
};
const nativeMigrationCrypto = Platform.OS === 'android'
  ? requireNativeModule<NativeMigrationCryptoModule>('LanTransport')
  : null;
type NativeMigrationSignal = {
  type: 'hello_ack' | 'confirm_ack' | 'ready' | 'pull_started' | 'pull_progress' | 'abort' | 'retired' | 'offer_hello' | 'offer_confirm' | 'offer_error' | 'offer_retired';
  sessionId: string;
  peerIdentityId?: string;
  metadata?: string;
  metadataJson?: string;
  replyHost?: string | null;
  replyPort?: number | null;
  message?: string;
  sealedMeta?: string;
  fileId?: string;
  fileTicket?: string;
  fileName?: string;
  fileSize?: number;
  fileHash?: string;
  localUri?: string;
  bytesTransferred?: number;
  totalBytes?: number;
  reason?: string;
};
type NativeMigrationInboundModule = {
  createMigrationOfferFromLocalState(): Promise<string>;
  createMigrationOfferNative(ownerIdentityId: string, metadataJson: string): Promise<string>;
  refreshMigrationOfferNative(sessionId: string): Promise<string>;
  approveMigrationOfferNative(sessionId: string, peerIdentityId: string): Promise<void>;
  denyMigrationOfferNative(sessionId: string, peerIdentityId: string): Promise<void>;
  clearMigrationOfferSession(sessionId?: string | null): void;
  setMigrationOfferExportedIdentityIds(sessionId: string, idsJson: string): void;
  markMigrationOfferReady(sessionId: string): void;
  registerMigrationImportSession(sessionId: string, peerIdentityId: string): Promise<void>;
  clearMigrationImportSession(sessionId?: string | null): void;
  addListener(name: 'onNativeMigrationSignal', listener: (event: NativeMigrationSignal) => void): { remove(): void };
};
const nativeMigrationInbound = Platform.OS === 'android'
  ? requireNativeModule<NativeMigrationInboundModule>('ChatThread')
  : null;

export function hasNativeMigrationOfferFromLocalState(): boolean {
  return Platform.OS === 'android';
}

export function hasNativeMigrationOfferApproval(): boolean {
  return Platform.OS === 'android';
}

export async function approveNativeMigrationOffer(peerIdentityId: string): Promise<boolean> {
  const current = offer;
  if (!current || Platform.OS !== 'android') return false;
  await nativeMigrationInbound!.approveMigrationOfferNative(current.sessionId, peerIdentityId);
  if (offer === current) current.phase = 'transferring';
  return true;
}

export async function denyNativeMigrationOffer(peerIdentityId: string): Promise<boolean> {
  const current = offer;
  if (!current || Platform.OS !== 'android') return false;
  await nativeMigrationInbound!.denyMigrationOfferNative(current.sessionId, peerIdentityId);
  if (offer === current) current.phase = 'aborted';
  return true;
}

/** Android reads the authoritative active identity, local summary, and endpoint in native code. */
export async function beginNativeMigrationOfferFromLocalState(
  selfInstallationId: string,
): Promise<MigrationOfferPresentation | null> {
  if (Platform.OS !== 'android') return null;
  const result = JSON.parse(await nativeMigrationInbound!.createMigrationOfferFromLocalState()) as {
    sessionId: string;
    tokenExp: number;
    senderIdentityId: string;
    metadata: MigrationMetaSummary;
  };
  const meta = result.metadata;
  const countFields: ('identityCount' | 'contactCount' | 'groupCount' | 'messageCount' | 'attachmentCount' | 'unavailableAttachmentCount')[] = [
    'identityCount', 'contactCount', 'groupCount', 'messageCount', 'attachmentCount', 'unavailableAttachmentCount',
  ];
  const validCounts = countFields.every((field) => {
    const value = meta?.[field];
    return value === undefined || (typeof value === 'number' && Number.isSafeInteger(value) && value >= 0);
  });
  if (!/^[a-f0-9]{16}$/.test(result.sessionId) || !/^[a-f0-9]{32}$/.test(result.senderIdentityId) ||
      !Number.isFinite(result.tokenExp) || result.tokenExp <= Date.now() || !meta ||
      !validCounts ||
      !Array.isArray(meta.nicknameSample) || meta.nicknameSample.length > 3 ||
      !meta.nicknameSample.every((value) => typeof value === 'string' && value.length <= 40)) {
    throw new Error('Native migration offer state is invalid');
  }
  offer = {
    sessionId: result.sessionId,
    senderIdentityId: result.senderIdentityId,
    selfInstallationId,
    dhPrivateKey: null,
    dhPublicKey: '',
    token: '',
    tokenExp: result.tokenExp,
    tokenConsumed: false,
    peerIdentityId: null,
    peerReplyHost: null,
    peerReplyPort: null,
    aesKey: null,
    keyEstablished: false,
    phase: 'offering',
    meta,
    nativeQr: true,
    exportedIdentityIds: [],
  };
  return { kind: 'migration', v: 2, sessionId: result.sessionId, tokenExp: result.tokenExp,
    senderIdentityId: result.senderIdentityId, nativeQr: true };
}

export function hasNativeMigrationCrypto(): boolean {
  return nativeMigrationCrypto != null;
}

export async function sealNativeMigrationFile(sessionId: string, inputUri: string, outputUri: string) {
  if (!nativeMigrationCrypto) throw new Error('Native migration crypto is unavailable');
  return nativeMigrationCrypto.sealMigrationFile(sessionId, `mig-blob|${sessionId}`, inputUri, outputUri);
}

export async function openNativeMigrationFile(sessionId: string, inputUri: string, outputUri: string) {
  if (!nativeMigrationCrypto) throw new Error('Native migration crypto is unavailable');
  return nativeMigrationCrypto.openMigrationFile(sessionId, `mig-blob|${sessionId}`, inputUri, outputUri);
}

export const MIGRATION_TOKEN_TTL_MS = 120_000;

export type MigrationOfferQrV2 = {
  kind: 'migration';
  v: 2;
  sessionId: string;
  transPubKeyA: string;
  host: string;
  /** Legacy TCP listen port (routing hint). */
  port: number;
  /** MsQuic listen port — required for dial + file pull. */
  quicPort: number;
  /** SHA-256 hex of exporter ephemeral QUIC cert — pins the migration dial. */
  quicCertFp: string;
  token: string;
  tokenExp: number;
  senderIdentityId: string;
};

export type NativeMigrationOffer = {
  kind: 'migration';
  v: 2;
  sessionId: string;
  tokenExp: number;
  senderIdentityId: string;
  nativeQr: true;
};
export type MigrationOfferPresentation = MigrationOfferQrV2 | NativeMigrationOffer;

export type MigrationMetaSummary = {
  identityCount: number;
  contactCount: number;
  groupCount: number;
  messageCount: number;
  attachmentCount?: number;
  unavailableAttachmentCount?: number;
  nicknameSample: string[];
};

type OfferState = {
  sessionId: string;
  senderIdentityId: string;
  selfInstallationId: string;
  dhPrivateKey: string | null;
  dhPublicKey: string;
  token: string;
  tokenExp: number;
  tokenConsumed: boolean;
  peerIdentityId: string | null;
  /** Importer TCP listen endpoint (from migHello) for helloAck / migReady routing. */
  peerReplyHost: string | null;
  peerReplyPort: number | null;
  aesKey: Uint8Array | null;
  keyEstablished: boolean;
  phase: 'offering' | 'hello_ok' | 'await_confirm' | 'transferring' | 'done' | 'aborted';
  meta: MigrationMetaSummary | null;
  nativeQr?: boolean;
  exportedIdentityIds: string[];
  onPeerHello?: (peerId: string, meta: MigrationMetaSummary) => void;
  onConfirmRequest?: (peerId: string) => void;
  onSourceRetired?: () => void;
  onError?: (message: string) => void;
};

let offer: OfferState | null = null;

export function getMigrationOffer(): OfferState | null {
  return offer;
}

export function clearMigrationOffer(): void {
  if (offer && Platform.OS === 'android') nativeMigrationInbound!.clearMigrationOfferSession(offer.sessionId);
  if (offer && nativeMigrationCrypto) void nativeMigrationCrypto.clearMigrationCrypto(offer.sessionId).catch(() => undefined);
  nativeMigrationOfferSubscription?.remove();
  nativeMigrationOfferSubscription = null;
  offer = null;
}

export async function beginMigrationOffer(params: {
  senderIdentityId: string;
  selfInstallationId: string;
  host: string;
  port: number;
  quicPort: number;
  quicCertFp: string;
  meta: MigrationMetaSummary;
}): Promise<MigrationOfferPresentation> {
  if (Platform.OS === 'android') {
    const result = JSON.parse(await nativeMigrationInbound!.createMigrationOfferNative(params.senderIdentityId, JSON.stringify(params.meta))) as {
      sessionId: string; tokenExp: number; senderIdentityId: string;
    };
    offer = {
      sessionId: result.sessionId,
      senderIdentityId: result.senderIdentityId,
      selfInstallationId: params.selfInstallationId,
      dhPrivateKey: null,
      dhPublicKey: '',
      token: '',
      tokenExp: result.tokenExp,
      tokenConsumed: false,
      peerIdentityId: null,
      peerReplyHost: null,
      peerReplyPort: null,
      aesKey: null,
      keyEstablished: false,
      phase: 'offering',
      meta: params.meta,
      nativeQr: true,
      exportedIdentityIds: [],
    };
    return { kind: 'migration', v: 2, sessionId: result.sessionId, tokenExp: result.tokenExp,
      senderIdentityId: result.senderIdentityId, nativeQr: true };
  }
  const sessionId = await randomHex(8);
  const dh = nativeMigrationCrypto
    ? { publicKey: await nativeMigrationCrypto.beginMigrationCrypto(sessionId), privateKey: null }
    : await generateX25519KeyPair();
  const token = await randomHex(16);
  const tokenExp = Date.now() + MIGRATION_TOKEN_TTL_MS;
  offer = {
    sessionId,
    senderIdentityId: params.senderIdentityId,
    selfInstallationId: params.selfInstallationId,
    dhPrivateKey: dh.privateKey,
    dhPublicKey: dh.publicKey,
    token,
    tokenExp,
    tokenConsumed: false,
    peerIdentityId: null,
    peerReplyHost: null,
    peerReplyPort: null,
    aesKey: null,
    keyEstablished: false,
    phase: 'offering',
    meta: params.meta,
    exportedIdentityIds: [],
  };
  return {
    kind: 'migration',
    v: 2,
    sessionId,
    transPubKeyA: dh.publicKey,
    host: params.host,
    port: params.port,
    quicPort: params.quicPort,
    quicCertFp: params.quicCertFp,
    token,
    tokenExp,
    senderIdentityId: params.senderIdentityId,
  };
}

export async function refreshOfferQr(params: {
  host: string;
  port: number;
  quicPort: number;
  quicCertFp: string;
}): Promise<MigrationOfferPresentation | null> {
  if (!offer) return null;
  if (offer.nativeQr) {
    if (Platform.OS !== 'android') throw new Error('Native migration QR is available only on Android.');
    const result = JSON.parse(await nativeMigrationInbound!.refreshMigrationOfferNative(offer.sessionId)) as {
      sessionId: string; tokenExp: number; senderIdentityId: string;
    };
    offer.tokenExp = result.tokenExp;
    offer.tokenConsumed = offer.tokenConsumed || offer.phase !== 'offering';
    return { kind: 'migration', v: 2, sessionId: result.sessionId, tokenExp: result.tokenExp,
      senderIdentityId: result.senderIdentityId, nativeQr: true };
  }
  if (offer.tokenConsumed && offer.keyEstablished) {
    // Mid-handshake: keep QR frozen (token already spent).
    return {
      kind: 'migration',
      v: 2,
      sessionId: offer.sessionId,
      transPubKeyA: offer.dhPublicKey,
      host: params.host,
      port: params.port,
      quicPort: params.quicPort,
      quicCertFp: params.quicCertFp,
      token: offer.token,
      tokenExp: offer.tokenExp,
      senderIdentityId: offer.senderIdentityId,
    };
  }
  if (offer.tokenConsumed && nativeMigrationCrypto) {
    // A consumed hello whose ACK failed has already used the old private key.
    // Replace the ephemeral key before publishing a fresh one-shot token.
    offer.dhPublicKey = await nativeMigrationCrypto.beginMigrationCrypto(offer.sessionId);
    offer.peerIdentityId = null;
    offer.peerReplyHost = null;
    offer.peerReplyPort = null;
    offer.keyEstablished = false;
  }
  offer.token = await randomHex(16);
  offer.tokenExp = Date.now() + MIGRATION_TOKEN_TTL_MS;
  offer.tokenConsumed = false;
  return {
    kind: 'migration',
    v: 2,
    sessionId: offer.sessionId,
    transPubKeyA: offer.dhPublicKey,
    host: params.host,
    port: params.port,
    quicPort: params.quicPort,
    quicCertFp: params.quicCertFp,
    token: offer.token,
    tokenExp: offer.tokenExp,
    senderIdentityId: offer.senderIdentityId,
  };
}

export function setMigrationOfferListeners(params: {
  onPeerHello?: (peerId: string, meta: MigrationMetaSummary) => void;
  onConfirmRequest?: (peerId: string) => void;
  onSourceRetired?: () => void;
  onError?: (message: string) => void;
}): void {
  if (!offer) return;
  offer.onPeerHello = params.onPeerHello;
  offer.onConfirmRequest = params.onConfirmRequest;
  offer.onSourceRetired = params.onSourceRetired;
  offer.onError = params.onError;
  nativeMigrationOfferSubscription?.remove();
  nativeMigrationOfferSubscription = Platform.OS === 'android' ? nativeMigrationInbound!.addListener('onNativeMigrationSignal', (event) => {
    if (!offer || event.sessionId !== offer.sessionId) return;
    if (event.type === 'offer_hello' && event.peerIdentityId && event.metadata) {
      offer.peerIdentityId = event.peerIdentityId;
      offer.peerReplyHost = event.replyHost ?? null;
      offer.peerReplyPort = event.replyPort ?? null;
      offer.keyEstablished = true;
      offer.tokenConsumed = true;
      offer.phase = 'hello_ok';
      try { offer.onPeerHello?.(event.peerIdentityId, JSON.parse(event.metadata) as MigrationMetaSummary); } catch { /* UI projection only */ }
    } else if (event.type === 'offer_confirm' && event.peerIdentityId === offer.peerIdentityId) {
      offer.phase = 'await_confirm';
      offer.onConfirmRequest?.(event.peerIdentityId);
    } else if (event.type === 'offer_error') {
      offer.tokenConsumed = true;
      offer.peerIdentityId = event.peerIdentityId ?? offer.peerIdentityId;
      offer.onError?.(event.message ?? 'Migration handshake failed');
    } else if (event.type === 'offer_retired' && event.peerIdentityId === offer.peerIdentityId) {
      offer.onSourceRetired?.();
      if (nativeMigrationCrypto) void nativeMigrationCrypto.clearMigrationCrypto(offer.sessionId).catch(() => undefined);
      nativeMigrationOfferSubscription?.remove();
      nativeMigrationOfferSubscription = null;
      offer = null;
    }
  }) : null;
}

export function deriveMigrationAesKey(
  selfPrivateHex: string,
  peerPublicHex: string,
  sessionId: string
): Uint8Array {
  const shared = x25519SharedSecret(selfPrivateHex, peerPublicHex);
  return hkdfSha256(shared, `lanlocalchat-migration-v2|${sessionId}`, 32);
}

export async function beginMigrationImportCrypto(sessionId: string, exporterPublicKey: string, peerIdentityId: string): Promise<{ publicKey: string; aesKey: Uint8Array | null }> {
  if (Platform.OS === 'android') {
    const publicKey = await nativeMigrationCrypto!.beginMigrationCrypto(sessionId);
    await nativeMigrationCrypto!.deriveMigrationCrypto(sessionId, exporterPublicKey);
    await nativeMigrationInbound!.registerMigrationImportSession(sessionId, peerIdentityId);
    return { publicKey, aesKey: null };
  }
  const pair = await generateX25519KeyPair();
  return { publicKey: pair.publicKey, aesKey: deriveMigrationAesKey(pair.privateKey, exporterPublicKey, sessionId) };
}

export function getMigrationPeerEndpoint(): { host: string; port: number } | null {
  if (!offer?.peerReplyHost || !(offer.peerReplyPort != null && offer.peerReplyPort > 0)) {
    return null;
  }
  return { host: offer.peerReplyHost, port: offer.peerReplyPort };
}

export async function handleMigrationHello(params: {
  sessionId: string;
  token: string;
  transPubKeyB: string;
  peerIdentityId: string;
  replyHost?: string;
  replyPort?: number;
}): Promise<{ ok: true; sealedMeta: string } | { ok: false; reason: string }> {
  if (!offer || offer.sessionId !== params.sessionId) {
    return { ok: false, reason: 'no_active_offer' };
  }
  if (offer.tokenConsumed) {
    return { ok: false, reason: 'token_used' };
  }
  if (Date.now() > offer.tokenExp) {
    return { ok: false, reason: 'token_expired' };
  }
  if (params.token !== offer.token) {
    return { ok: false, reason: 'token_mismatch' };
  }
  offer.tokenConsumed = true;
  offer.peerIdentityId = params.peerIdentityId;
  if (params.replyHost?.trim() && typeof params.replyPort === 'number' && params.replyPort > 0) {
    offer.peerReplyHost = params.replyHost.trim();
    offer.peerReplyPort = params.replyPort;
  }
  if (nativeMigrationCrypto) {
    await nativeMigrationCrypto.deriveMigrationCrypto(offer.sessionId, params.transPubKeyB);
    offer.aesKey = null;
  } else {
    if (!offer.dhPrivateKey) return { ok: false, reason: 'missing_private_key' };
    offer.aesKey = deriveMigrationAesKey(offer.dhPrivateKey, params.transPubKeyB, offer.sessionId);
  }
  offer.keyEstablished = true;
  offer.phase = 'hello_ok';
  const meta = offer.meta ?? {
    identityCount: 0,
    contactCount: 0,
    groupCount: 0,
    messageCount: 0,
    nicknameSample: [],
  };
  const sealedMeta = nativeMigrationCrypto
    ? await nativeMigrationCrypto.sealMigrationCrypto(offer.sessionId, `mig-meta|${offer.sessionId}`, JSON.stringify(meta))
    : await aeadEncrypt(offer.aesKey!, utf8Encode(JSON.stringify(meta)), utf8Encode(`mig-meta|${offer.sessionId}`));
  offer.onPeerHello?.(params.peerIdentityId, meta);
  return { ok: true, sealedMeta };
}

export function noteMigrationConfirmRequest(peerIdentityId: string): boolean {
  if (!offer || offer.peerIdentityId !== peerIdentityId) return false;
  if (!offer.keyEstablished) return false;
  offer.phase = 'await_confirm';
  offer.onConfirmRequest?.(peerIdentityId);
  return true;
}

export function getOfferAesKey(): Uint8Array | null {
  return offer?.aesKey ?? null;
}

export function hasOfferMigrationKey(): boolean {
  return !!offer?.keyEstablished;
}

export function markOfferTransferring(): void {
  if (offer) offer.phase = 'transferring';
}

export async function markOfferDone(): Promise<void> {
  if (!offer) return;
  offer.phase = 'done';
  if (Platform.OS === 'android') nativeMigrationInbound!.markMigrationOfferReady(offer.sessionId);
}

export async function setOfferExportedIdentityIds(ids: string[]): Promise<void> {
  if (!offer) return;
  offer.exportedIdentityIds = ids;
  if (Platform.OS === 'android') nativeMigrationInbound!.setMigrationOfferExportedIdentityIds(offer.sessionId, JSON.stringify(ids));
}

/** Commit is authenticated with the migration-only AES key, not a public sessionId. */
export async function sealMigrationImported(key: Uint8Array | null, sessionId: string): Promise<string> {
  if (!key && nativeMigrationCrypto) return nativeMigrationCrypto.sealMigrationCrypto(sessionId, `mig-commit|${sessionId}`, 'imported');
  if (!key) throw new Error('Migration key unavailable');
  return aeadEncrypt(key, utf8Encode('imported'), utf8Encode(`mig-commit|${sessionId}`));
}

export async function sealMigrationRetired(key: Uint8Array | null, sessionId: string): Promise<string> {
  if (!key && nativeMigrationCrypto) return nativeMigrationCrypto.sealMigrationCrypto(sessionId, `mig-retired|${sessionId}`, 'retired');
  if (!key) throw new Error('Migration key unavailable');
  return aeadEncrypt(key, utf8Encode('retired'), utf8Encode(`mig-retired|${sessionId}`));
}

export async function acceptMigrationImported(params: {
  sessionId: string;
  peerIdentityId: string;
  sealedProof: string;
}): Promise<string[] | null> {
  if (!offer || offer.sessionId !== params.sessionId ||
      offer.peerIdentityId !== params.peerIdentityId || !hasOfferMigrationKey() ||
      offer.phase !== 'done') return null;
  try {
    const plain = offer.aesKey
      ? utf8Decode(aeadDecrypt(offer.aesKey, params.sealedProof, utf8Encode(`mig-commit|${params.sessionId}`)))
      : await nativeMigrationCrypto!.openMigrationCrypto(params.sessionId, `mig-commit|${params.sessionId}`, params.sealedProof);
    if (plain !== 'imported') return null;
    return [...offer.exportedIdentityIds];
  } catch {
    return null;
  }
}

export function noteMigrationSourceRetired(): void {
  offer?.onSourceRetired?.();
  if (offer && nativeMigrationCrypto) void nativeMigrationCrypto.clearMigrationCrypto(offer.sessionId).catch(() => undefined);
}

export async function sealMigrationBytes(
  key: Uint8Array | null,
  plaintext: Uint8Array,
  sessionId: string
): Promise<Uint8Array> {
  const sealedHex = key
    ? await aeadEncrypt(key, plaintext, utf8Encode(`mig-blob|${sessionId}`))
    : await nativeMigrationCrypto!.sealMigrationCrypto(sessionId, `mig-blob|${sessionId}`, utf8Decode(plaintext));
  // Store as utf8 hex for file transport simplicity.
  return utf8Encode(sealedHex);
}

export async function openMigrationBytes(
  key: Uint8Array | null,
  sealedFileBytes: Uint8Array,
  sessionId: string
): Promise<Uint8Array> {
  const sealedHex = utf8Decode(sealedFileBytes);
  if (!key) return utf8Encode(await nativeMigrationCrypto!.openMigrationCrypto(sessionId, `mig-blob|${sessionId}`, sealedHex));
  return aeadDecrypt(key, sealedHex, utf8Encode(`mig-blob|${sessionId}`));
}

export async function openSealedMeta(
  key: Uint8Array | null,
  sealedMeta: string,
  sessionId: string
): Promise<MigrationMetaSummary> {
  const plain = key
    ? utf8Decode(aeadDecrypt(key, sealedMeta, utf8Encode(`mig-meta|${sessionId}`)))
    : await nativeMigrationCrypto!.openMigrationCrypto(sessionId, `mig-meta|${sessionId}`, sealedMeta);
  return JSON.parse(plain) as MigrationMetaSummary;
}

/** Importer (device B) waiters for ack / ready / abort. */
type ImportWaiters = {
  onHelloAck?: (helloAck: string, isNativeSummary?: boolean) => void;
  onConfirmAck?: () => void;
  onPullStarted?: () => void;
  onReady?: (ticket: {
    fileId: string;
    fileTicket?: string;
    fileName: string;
    fileSize: number;
    fileHash: string;
    localUri?: string;
  }) => void;
  onProgress?: (bytesTransferred: number, totalBytes: number) => void;
  onAbort?: (reason: string) => void;
  onRetired?: () => void;
};

let importWaiters: ImportWaiters = {};
let importAesKey: Uint8Array | null = null;
let importSessionId: string | null = null;
let importPeerIdentityId: string | null = null;
let nativeMigrationSignalSubscription: { remove(): void } | null = null;
let nativeMigrationOfferSubscription: { remove(): void } | null = null;

export function setImportSession(params: {
  sessionId: string;
  aesKey: Uint8Array | null;
  peerIdentityId: string;
  waiters: ImportWaiters;
}): void {
  importSessionId = params.sessionId;
  importAesKey = params.aesKey;
  importPeerIdentityId = params.peerIdentityId;
  importWaiters = params.waiters;
  nativeMigrationSignalSubscription?.remove();
  nativeMigrationSignalSubscription = Platform.OS === 'android' ? nativeMigrationInbound!.addListener('onNativeMigrationSignal', (event) => {
    if (event.sessionId !== importSessionId) return;
    switch (event.type) {
      case 'hello_ack':
        if (event.metadataJson) importWaiters.onHelloAck?.(event.metadataJson, true);
        else if (event.sealedMeta) importWaiters.onHelloAck?.(event.sealedMeta, false);
        break;
      case 'confirm_ack':
        importWaiters.onConfirmAck?.();
        break;
      case 'ready':
        if (event.fileId && event.fileName && event.fileSize && event.fileHash && (event.localUri || event.fileTicket)) {
          importWaiters.onReady?.({ fileId: event.fileId, fileTicket: event.fileTicket, fileName: event.fileName, fileSize: event.fileSize, fileHash: event.fileHash, localUri: event.localUri });
        }
        break;
      case 'pull_progress':
        if (typeof event.bytesTransferred === 'number' && typeof event.totalBytes === 'number') {
          importWaiters.onProgress?.(event.bytesTransferred, event.totalBytes);
        }
        break;
      case 'pull_started':
        importWaiters.onPullStarted?.();
        break;
      case 'abort':
        importWaiters.onAbort?.(event.reason ?? 'aborted');
        break;
      case 'retired':
        importWaiters.onRetired?.();
        clearImportSession();
        break;
    }
  }) : null;
}

export function clearImportSession(): void {
  nativeMigrationSignalSubscription?.remove();
  nativeMigrationSignalSubscription = null;
  if (importSessionId && Platform.OS === 'android') {
    nativeMigrationInbound!.clearMigrationImportSession(importSessionId);
  } else if (importSessionId && nativeMigrationCrypto) {
    void nativeMigrationCrypto.clearMigrationCrypto(importSessionId).catch(() => undefined);
  }
  importSessionId = null;
  importAesKey = null;
  importPeerIdentityId = null;
  importWaiters = {};
}

export function getImportAesKey(): Uint8Array | null {
  return importAesKey;
}

export function getImportSessionId(): string | null {
  return importSessionId;
}

export function dispatchImportHelloAck(sessionId: string, sealedMeta: string): boolean {
  if (importSessionId !== sessionId) return false;
  importWaiters.onHelloAck?.(sealedMeta, false);
  return true;
}

export function dispatchImportConfirmAck(sessionId: string): boolean {
  if (importSessionId !== sessionId) return false;
  importWaiters.onConfirmAck?.();
  return true;
}

export function dispatchImportReady(
  sessionId: string,
  ticket: {
    fileId: string;
    fileTicket: string;
    fileName: string;
    fileSize: number;
    fileHash: string;
  }
): boolean {
  if (importSessionId !== sessionId) return false;
  importWaiters.onReady?.(ticket);
  return true;
}

export function dispatchImportAbort(sessionId: string, reason: string): boolean {
  if (importSessionId && importSessionId !== sessionId) return false;
  importWaiters.onAbort?.(reason);
  return true;
}

export async function dispatchImportRetired(
  sessionId: string,
  senderIdentityId: string,
  sealedProof: string
): Promise<boolean> {
  if (importSessionId !== sessionId || importPeerIdentityId !== senderIdentityId ||
      (!importAesKey && !nativeMigrationCrypto)) return false;
  try {
    const plain = importAesKey
      ? utf8Decode(aeadDecrypt(importAesKey, sealedProof, utf8Encode(`mig-retired|${sessionId}`)))
      : await nativeMigrationCrypto!.openMigrationCrypto(sessionId, `mig-retired|${sessionId}`, sealedProof);
    if (plain !== 'retired') return false;
  } catch {
    return false;
  }
  importWaiters.onRetired?.();
  if (nativeMigrationCrypto) void nativeMigrationCrypto.clearMigrationCrypto(sessionId).catch(() => undefined);
  return true;
}
