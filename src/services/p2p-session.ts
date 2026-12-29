/**
 * P2P Double Ratchet (agent.14 §7.1 / agent.19).
 *
 * Root = HKDF(X25519(self_enc, peer_enc)).
 * Send path only steps the chain (n++); never rotates DH alone.
 * Recv path: first theirDhPub is learned; later DH changes trigger a full
 * Signal-style ratchet step (recv + send). Android delegates ratchet secrets,
 * counters, and durable state to LanTransport's native Keystore vault. The
 * SecureStore + SQLite implementation below remains the non-Android fallback
 * and the one-time legacy-state import source for Android.
 */

import { requireNativeModule } from 'expo';
import { Platform } from 'react-native';

import type { SQLiteDatabase } from 'expo-sqlite';
import * as SecureStore from 'expo-secure-store';
import { repo } from '@/db/repository';
import { loadEncPrivateKey } from '@/db/secure-keys';

import {
  aeadDecryptUtf8,
  aeadEncryptUtf8,
  generateX25519KeyPair,
  hkdfSha256,
  x25519SharedSecret,
} from '@/utils/aead';
import { toHex } from '@/utils/crypto';

type NativeSessionMetadata = {
  sendN: number; recvN: number; prevSendN: number;
  ourDhPub: string; theirDhPub: string | null; fingerprint: string;
};
type NativeSessionOwner = {
  ensureP2pSession(self: string, peer: string, publicKey: string, legacy: string | null): Promise<NativeSessionMetadata>;
  ensureP2pSessionFromDirectory(self: string, peer: string, legacy: string | null): Promise<NativeSessionMetadata>;
  ensureP2pSessionFromSecureStore(self: string, peer: string): Promise<NativeSessionMetadata>;
  sealP2pSession(self: string, peer: string, plain: string, aad: string): Promise<NativeSessionMetadata & { sealed: string; dhPub: string; n: number; pn: number }>;
  sealP2pContentWire(self: string, peer: string, messageId: string, conversationId: string, plaintext: string): Promise<NativeSessionMetadata & { ciphertext: string; protocolVersion: number; sealed: string; n: number; pn: number }>;
  openP2pSession(self: string, peer: string, sealed: string, dh: string | null, n: number, pn: number | null, aad: string): Promise<NativeSessionMetadata & { plaintext: string }>;
  clearP2pSession(self: string, peer: string): Promise<void>;
  clearP2pSessionMemory(peer: string | null): void;
};
const nativeSessions = Platform.OS === 'android'
  ? requireNativeModule<NativeSessionOwner>('LanTransport') : null;

const MAX_SKIP = 64;
const STORE_PREFIX = 'qc.p2p.sess.';

type Session = {
  nativeOwner?: boolean;
  nativeFingerprint?: string;
  peerId: string;
  selfId: string;
  rootKey: Uint8Array;
  sendChain: Uint8Array;
  recvChain: Uint8Array;
  sendN: number;
  recvN: number;
  prevSendN: number;
  ourDhPriv: string;
  ourDhPub: string;
  theirDhPub: string | null;
  skipped: Map<string, Uint8Array>;
};

type StoredSession = {
  v: 1;
  rootKey: string;
  sendChain: string;
  recvChain: string;
  sendN: number;
  recvN: number;
  prevSendN: number;
  ourDhPriv: string;
  ourDhPub: string;
  theirDhPub: string | null;
  skipped: [string, string][];
};

const sessions = new Map<string, Session>();

function memKey(selfId: string, peerId: string): string {
  return `${selfId}|${peerId}`;
}

function storeKey(selfId: string, peerId: string): string {
  return `${STORE_PREFIX}${selfId}.${peerId}`;
}

function kdfCk(chain: Uint8Array): { next: Uint8Array; messageKey: Uint8Array } {
  return {
    messageKey: hkdfSha256(chain, 'qc-dr-msg-v1'),
    next: hkdfSha256(chain, 'qc-dr-chain-v1'),
  };
}

function kdfRk(
  root: Uint8Array,
  dhOut: Uint8Array
): { rootKey: Uint8Array; chainKey: Uint8Array } {
  const mixed = new Uint8Array(root.length + dhOut.length);
  mixed.set(root, 0);
  mixed.set(dhOut, root.length);
  return {
    rootKey: hkdfSha256(mixed, 'qc-dr-root-v1'),
    chainKey: hkdfSha256(mixed, 'qc-dr-chain-init-v1'),
  };
}

function skipKeyId(dhPub: string, n: number): string {
  return `${dhPub}|${n}`;
}

function fromHexKey(hex: string): Uint8Array {
  const clean = hex.replace(/^0x/i, '');
  const out = new Uint8Array(clean.length / 2);
  for (let i = 0; i < out.length; i++) {
    out[i] = parseInt(clean.slice(i * 2, i * 2 + 2), 16);
  }
  return out;
}

function cloneSession(s: Session): Session {
  return {
    ...s,
    rootKey: new Uint8Array(s.rootKey),
    sendChain: new Uint8Array(s.sendChain),
    recvChain: new Uint8Array(s.recvChain),
    skipped: new Map(s.skipped),
  };
}

function restoreSession(target: Session, snap: Session): void {
  target.rootKey = snap.rootKey;
  target.sendChain = snap.sendChain;
  target.recvChain = snap.recvChain;
  target.sendN = snap.sendN;
  target.recvN = snap.recvN;
  target.prevSendN = snap.prevSendN;
  target.ourDhPriv = snap.ourDhPriv;
  target.ourDhPub = snap.ourDhPub;
  target.theirDhPub = snap.theirDhPub;
  target.skipped = snap.skipped;
}

function serialize(s: Session): StoredSession {
  return {
    v: 1,
    rootKey: toHex(s.rootKey),
    sendChain: toHex(s.sendChain),
    recvChain: toHex(s.recvChain),
    sendN: s.sendN,
    recvN: s.recvN,
    prevSendN: s.prevSendN,
    ourDhPriv: s.ourDhPriv,
    ourDhPub: s.ourDhPub,
    theirDhPub: s.theirDhPub,
    skipped: [...s.skipped.entries()].map(([k, v]) => [k, toHex(v)]),
  };
}

function deserialize(peerId: string, selfId: string, raw: StoredSession): Session {
  return {
    peerId,
    selfId,
    rootKey: fromHexKey(raw.rootKey),
    sendChain: fromHexKey(raw.sendChain),
    recvChain: fromHexKey(raw.recvChain),
    sendN: raw.sendN,
    recvN: raw.recvN,
    prevSendN: raw.prevSendN,
    ourDhPriv: raw.ourDhPriv,
    ourDhPub: raw.ourDhPub,
    theirDhPub: raw.theirDhPub,
    skipped: new Map(raw.skipped.map(([k, v]) => [k, fromHexKey(v)])),
  };
}

function updateNativeMetadata(s: Session, meta: NativeSessionMetadata): void {
  // Secrets and authoritative counters stay in the native vault. Do not mirror
  // these counters into SQLite: there are no readers, and that second native
  // module call would add a bridge hop and a writer transaction per message.
  s.sendN = meta.sendN; s.recvN = meta.recvN; s.prevSendN = meta.prevSendN;
  s.ourDhPub = meta.ourDhPub; s.theirDhPub = meta.theirDhPub;
  s.nativeFingerprint = meta.fingerprint;
}

async function persistSession(db: SQLiteDatabase, s: Session): Promise<void> {
  sessions.set(memKey(s.selfId, s.peerId), s);
  try {
    await SecureStore.setItemAsync(storeKey(s.selfId, s.peerId), JSON.stringify(serialize(s)), {
      keychainAccessible: SecureStore.WHEN_UNLOCKED_THIS_DEVICE_ONLY,
    });
  } catch (e) {
    console.warn('[p2p-session] SecureStore persist failed', s.peerId, e);
  }
  try {
    await db.runAsync(
      `INSERT OR REPLACE INTO p2p_session_meta
        (peer_identity_id, send_n, recv_n, their_dh_pub, our_dh_pub, updated_at)
       VALUES (?, ?, ?, ?, ?, ?)`,
      s.peerId,
      s.sendN,
      s.recvN,
      s.theirDhPub,
      s.ourDhPub,
      Date.now()
    );
  } catch (e) {
    console.warn('[p2p-session] meta persist failed', s.peerId, e);
  }
}

async function loadStoredSession(selfId: string, peerId: string): Promise<Session | null> {
  try {
    const raw = await SecureStore.getItemAsync(storeKey(selfId, peerId));
    if (!raw) return null;
    const parsed = JSON.parse(raw) as StoredSession;
    if (parsed?.v !== 1 || !parsed.rootKey) return null;
    return deserialize(peerId, selfId, parsed);
  } catch {
    return null;
  }
}

function createFreshSession(params: {
  selfIdentityId: string;
  peerIdentityId: string;
  selfEncPrivateKey: string;
  peerEncPublicKey: string;
  ourDhPriv: string;
  ourDhPub: string;
}): Session {
  const shared = x25519SharedSecret(params.selfEncPrivateKey, params.peerEncPublicKey);
  const rootKey = hkdfSha256(shared, 'qc-dr-init-v1');
  return {
    peerId: params.peerIdentityId,
    selfId: params.selfIdentityId,
    rootKey,
    sendChain: hkdfSha256(
      rootKey,
      `qc-dr-dir-v1|${params.selfIdentityId}|${params.peerIdentityId}`
    ),
    recvChain: hkdfSha256(
      rootKey,
      `qc-dr-dir-v1|${params.peerIdentityId}|${params.selfIdentityId}`
    ),
    sendN: 0,
    recvN: 0,
    prevSendN: 0,
    ourDhPriv: params.ourDhPriv,
    ourDhPub: params.ourDhPub,
    theirDhPub: null,
    skipped: new Map(),
  };
}

export async function ensureP2pSession(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  selfEncPrivateKey?: string;
  peerIdentityId: string;
  peerEncPublicKey?: string;
}): Promise<Session> {
  const mk = memKey(params.selfIdentityId, params.peerIdentityId);
  const existing = sessions.get(mk);
  if (existing) return existing;

  if (Platform.OS === 'android') {
    const meta = await nativeSessions!.ensureP2pSessionFromSecureStore(
      params.selfIdentityId,
      params.peerIdentityId
    );
    const session: Session = {
      nativeOwner: true, peerId: params.peerIdentityId, selfId: params.selfIdentityId,
      rootKey: new Uint8Array(), sendChain: new Uint8Array(), recvChain: new Uint8Array(),
      sendN: meta.sendN, recvN: meta.recvN, prevSendN: meta.prevSendN,
      ourDhPriv: '', ourDhPub: meta.ourDhPub, theirDhPub: meta.theirDhPub,
      nativeFingerprint: meta.fingerprint, skipped: new Map(),
    };
    sessions.set(mk, session);
    updateNativeMetadata(session, meta);
    return session;
  }

  const peerEncPublicKey = params.peerEncPublicKey ??
    (await repo.getContact(params.db, params.peerIdentityId))?.encPublicKey ?? undefined;

  const stored = await loadStoredSession(params.selfIdentityId, params.peerIdentityId);
  if (stored) {
    sessions.set(mk, stored);
    return stored;
  }

  const dh = await generateX25519KeyPair();
  const selfEncPrivateKey = params.selfEncPrivateKey ?? await loadEncPrivateKey(params.selfIdentityId);
  if (!selfEncPrivateKey) throw new Error('Missing encryption private key for active identity');
  if (!peerEncPublicKey) throw new Error('Peer encryption public key is unavailable');
  const session = createFreshSession({
    ...params,
    peerEncPublicKey,
    selfEncPrivateKey,
    ourDhPriv: dh.privateKey,
    ourDhPub: dh.publicKey,
  });
  await persistSession(params.db, session);
  return session;
}

/**
 * Encrypt with current send chain only. Header advertises stable ourDhPub until
 * a recv-side ratchet rotates it.
 */
export async function sessionSeal(params: {
  db: SQLiteDatabase;
  session: Session;
  plaintext: string;
  aad?: string;
}): Promise<{ sealed: string; dhPub: string; n: number; pn: number }> {
  const s = params.session;
  if (Platform.OS === 'android') {
    const result = await nativeSessions!.sealP2pSession(s.selfId, s.peerId, params.plaintext, params.aad ?? '');
    updateNativeMetadata(s, result);
    return { sealed: result.sealed, dhPub: result.dhPub, n: result.n, pn: result.pn };
  }

  const dhPub = s.ourDhPub;
  const n = s.sendN;
  const pn = s.prevSendN;
  const { next, messageKey } = kdfCk(s.sendChain);
  s.sendChain = next;
  s.sendN += 1;
  const sealed = await aeadEncryptUtf8(messageKey, params.plaintext, params.aad);
  await persistSession(params.db, s);
  return { sealed, dhPub, n, pn };
}

/** Android seals and assembles the v2 P2P wire in one native ratchet call. */
export async function sessionSealP2pContentWire(params: {
  db: SQLiteDatabase;
  session: Session;
  messageId: string;
  conversationId: string;
  plaintext: string;
}): Promise<{ ciphertext: string; protocolVersion: number; n: number; pn: number; sealedLength: number } | null> {
  const session = params.session;
  if (Platform.OS !== 'android') return null;
  if (!session.nativeOwner) throw new Error('Android P2P ratchet session is not owned by LanTransport.');
  const result = await nativeSessions!.sealP2pContentWire(
    session.selfId,
    session.peerId,
    params.messageId,
    params.conversationId,
    params.plaintext
  );
  updateNativeMetadata(session, result);
  return { ciphertext: result.ciphertext, protocolVersion: result.protocolVersion,
    n: result.n, pn: result.pn, sealedLength: result.sealed.length };
}

function skipMessageKeys(session: Session, until: number, theirDhPub: string): void {
  if (until - session.recvN > MAX_SKIP) {
    throw new Error(
      `Too many skipped keys (n=${until} recvN=${session.recvN} gap=${until - session.recvN})`
    );
  }
  while (session.recvN < until) {
    const { next, messageKey } = kdfCk(session.recvChain);
    session.skipped.set(skipKeyId(theirDhPub, session.recvN), messageKey);
    if (session.skipped.size > MAX_SKIP) {
      const oldest = session.skipped.keys().next().value;
      if (oldest) session.skipped.delete(oldest);
    }
    session.recvChain = next;
    session.recvN += 1;
  }
}

/** Full ratchet step when peer advertises a new DH public key. */
function dhRatchetStep(session: Session, theirNewDhPub: string): void {
  const dhOutRecv = x25519SharedSecret(session.ourDhPriv, theirNewDhPub);
  const recvDerived = kdfRk(session.rootKey, dhOutRecv);
  session.rootKey = recvDerived.rootKey;
  session.recvChain = recvDerived.chainKey;
  session.recvN = 0;
  session.theirDhPub = theirNewDhPub;
}

async function dhRatchetStepWithSendRotate(
  session: Session,
  theirNewDhPub: string
): Promise<void> {
  dhRatchetStep(session, theirNewDhPub);
  const newDh = await generateX25519KeyPair();
  const dhOutSend = x25519SharedSecret(newDh.privateKey, theirNewDhPub);
  const sendDerived = kdfRk(session.rootKey, dhOutSend);
  session.rootKey = sendDerived.rootKey;
  session.sendChain = sendDerived.chainKey;
  session.prevSendN = session.sendN;
  session.sendN = 0;
  session.ourDhPriv = newDh.privateKey;
  session.ourDhPub = newDh.publicKey;
}

export async function sessionOpen(params: {
  db: SQLiteDatabase;
  session: Session;
  sealed: string;
  theirDhPub?: string;
  n: number;
  pn?: number;
  aad?: string;
}): Promise<string> {
  const s = params.session;
  if (Platform.OS === 'android') {
    if (!Number.isSafeInteger(params.n) || params.n < 0 ||
      (params.pn != null && (!Number.isSafeInteger(params.pn) || params.pn < 0))) throw new Error('Invalid ratchet counter');
    const result = await nativeSessions!.openP2pSession(s.selfId, s.peerId, params.sealed,
      params.theirDhPub ?? null, params.n, params.pn ?? null, params.aad ?? '');
    updateNativeMetadata(s, result);
    return result.plaintext;
  }

  const snap = cloneSession(s);
  try {
    const theirDh = params.theirDhPub || s.theirDhPub || '';

    if (theirDh) {
      const skipped = s.skipped.get(skipKeyId(theirDh, params.n));
      if (skipped) {
        s.skipped.delete(skipKeyId(theirDh, params.n));
        const plain = aeadDecryptUtf8(skipped, params.sealed, params.aad);
        await persistSession(params.db, s);
        return plain;
      }
    }

    if (theirDh && s.theirDhPub && theirDh !== s.theirDhPub) {
      if (params.pn != null && params.pn > s.recvN) {
        skipMessageKeys(s, params.pn, s.theirDhPub);
      }
      await dhRatchetStepWithSendRotate(s, theirDh);
    } else if (theirDh && !s.theirDhPub) {
      // Bootstrap: learn peer ratchet DH; keep directional chains from static root.
      s.theirDhPub = theirDh;
    }

    if (params.n > s.recvN) {
      skipMessageKeys(s, params.n, theirDh || 'legacy');
    }
    if (params.n < s.recvN) {
      throw new Error(`Replay or stale ratchet n=${params.n} recvN=${s.recvN}`);
    }

    const { next, messageKey } = kdfCk(s.recvChain);
    const plaintext = aeadDecryptUtf8(messageKey, params.sealed, params.aad);
    s.recvChain = next;
    s.recvN = params.n + 1;
    await persistSession(params.db, s);
    return plaintext;
  } catch (e) {
    restoreSession(s, snap);
    throw e;
  }
}

export async function clearP2pSession(
  peerIdentityId: string,
  selfIdentityId?: string,
  db?: SQLiteDatabase
): Promise<void> {
  if (selfIdentityId) {
    if (Platform.OS === 'android') await nativeSessions!.clearP2pSession(selfIdentityId, peerIdentityId);
    sessions.delete(memKey(selfIdentityId, peerIdentityId));
    try {
      await SecureStore.deleteItemAsync(storeKey(selfIdentityId, peerIdentityId));
    } catch {
      // ignore
    }
    if (db) {
      try {
        await repo.deleteP2pSessionMeta(db, peerIdentityId);
      } catch {
        // ignore
      }
    }
    return;
  }
  if (Platform.OS === 'android') nativeSessions!.clearP2pSessionMemory(peerIdentityId);
  for (const k of [...sessions.keys()]) {
    if (k.endsWith(`|${peerIdentityId}`)) sessions.delete(k);
  }
}

/**
 * Finish JS-only cleanup after an Android native transaction has already reset
 * the ratchet vault and deleted its SQLite metadata. Avoids issuing a second
 * native reset across the bridge while still dropping legacy process/storage
 * copies.
 */
export async function clearP2pSessionAfterNativeReset(
  peerIdentityId: string,
  selfIdentityId: string,
): Promise<void> {
  sessions.delete(memKey(selfIdentityId, peerIdentityId));
  try {
    await SecureStore.deleteItemAsync(storeKey(selfIdentityId, peerIdentityId));
  } catch {
    // Legacy SecureStore cleanup is best-effort after the native commit.
  }
}

export function getP2pSession(peerIdentityId: string, selfIdentityId?: string): Session | undefined {
  if (selfIdentityId) return sessions.get(memKey(selfIdentityId, peerIdentityId));
  for (const [k, s] of sessions) {
    if (k.endsWith(`|${peerIdentityId}`)) return s;
  }
  return undefined;
}

export function clearAllP2pSessions(): void {
  if (Platform.OS === 'android') nativeSessions!.clearP2pSessionMemory(null);
  sessions.clear();
}

export function sessionRootFingerprint(session: Session): string {
  return session.nativeFingerprint ?? toHex(session.rootKey).slice(0, 16);
}
