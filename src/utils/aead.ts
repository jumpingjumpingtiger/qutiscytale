import './crypto-polyfill';

import { gcm } from '@noble/ciphers/aes.js';
import { x25519 } from '@noble/curves/ed25519.js';
import { hkdf } from '@noble/hashes/hkdf.js';
import { sha256 } from '@noble/hashes/sha2.js';
import * as Crypto from 'expo-crypto';
import { requireNativeModule } from 'expo';
import { Platform } from 'react-native';
import { fromHex, toHex, utf8Decode, utf8Encode } from '@/utils/crypto';

const nativeMessageCrypto = Platform.OS === 'android' ? requireNativeModule<{
  sealPrekey(publicKey: string, plain: string, aad: string): Promise<{ ephPublicKey: string; sealed: string }>;
  openPrekey(privateKey: string, ephemeral: string, sealed: string, aad: string): Promise<string>;
}>('LanTransport') : null;

export async function randomBytes(byteLength: number): Promise<Uint8Array> {
  return Crypto.getRandomBytesAsync(byteLength);
}

export async function generateX25519KeyPair(): Promise<{
  publicKey: string;
  privateKey: string;
}> {
  const privateKey = await randomBytes(32);
  const publicKey = x25519.getPublicKey(privateKey);
  return { publicKey: toHex(publicKey), privateKey: toHex(privateKey) };
}

export function x25519SharedSecret(
  privateKeyHex: string,
  peerPublicKeyHex: string
): Uint8Array {
  return x25519.getSharedSecret(fromHex(privateKeyHex), fromHex(peerPublicKeyHex));
}

export function hkdfSha256(
  ikm: Uint8Array,
  info: string,
  length = 32,
  salt?: Uint8Array
): Uint8Array {
  return hkdf(sha256, ikm, salt, utf8Encode(info), length);
}

function concatBytes(...parts: Uint8Array[]): Uint8Array {
  const len = parts.reduce((n, p) => n + p.length, 0);
  const out = new Uint8Array(len);
  let o = 0;
  for (const p of parts) {
    out.set(p, o);
    o += p.length;
  }
  return out;
}

/** AES-256-GCM; returns nonce||ciphertext||tag as hex (nonce 12 bytes). */
export async function aeadEncrypt(
  key: Uint8Array,
  plaintext: Uint8Array,
  aad?: Uint8Array
): Promise<string> {
  if (key.length !== 32) throw new Error('AEAD key must be 32 bytes');
  const nonce = await randomBytes(12);
  const aes = gcm(key, nonce, aad);
  const sealed = aes.encrypt(plaintext);
  return toHex(concatBytes(nonce, sealed));
}

export function aeadDecrypt(key: Uint8Array, sealedHex: string, aad?: Uint8Array): Uint8Array {
  if (key.length !== 32) throw new Error('AEAD key must be 32 bytes');
  const sealed = fromHex(sealedHex);
  if (sealed.length < 12 + 16) throw new Error('AEAD ciphertext too short');
  const nonce = sealed.slice(0, 12);
  const body = sealed.slice(12);
  const aes = gcm(key, nonce, aad);
  return aes.decrypt(body);
}

export async function aeadEncryptUtf8(
  key: Uint8Array,
  text: string,
  aad?: string
): Promise<string> {
  return aeadEncrypt(key, utf8Encode(text), aad ? utf8Encode(aad) : undefined);
}

export function aeadDecryptUtf8(key: Uint8Array, sealedHex: string, aad?: string): string {
  return utf8Decode(aeadDecrypt(key, sealedHex, aad ? utf8Encode(aad) : undefined));
}

/** Derive a one-shot message key via ephemeral X25519 + HKDF (prekey_sealed). */
export async function sealToEncPublicKey(params: {
  recipientEncPublicKey: string;
  plaintext: string;
  aad?: string;
}): Promise<{ ephPublicKey: string; sealed: string }> {
  if (Platform.OS === 'android') return nativeMessageCrypto!.sealPrekey(params.recipientEncPublicKey, params.plaintext, params.aad ?? '');
  const eph = await generateX25519KeyPair();
  const shared = x25519SharedSecret(eph.privateKey, params.recipientEncPublicKey);
  const key = hkdfSha256(shared, 'qc-p2p-prekey-v1');
  const sealed = await aeadEncryptUtf8(key, params.plaintext, params.aad);
  return { ephPublicKey: eph.publicKey, sealed };
}

export async function openFromEncPrivateKey(params: {
  recipientEncPrivateKey: string;
  ephPublicKey: string;
  sealed: string;
  aad?: string;
}): Promise<string> {
  if (Platform.OS === 'android') return nativeMessageCrypto!.openPrekey(params.recipientEncPrivateKey, params.ephPublicKey, params.sealed, params.aad ?? '');
  const shared = x25519SharedSecret(params.recipientEncPrivateKey, params.ephPublicKey);
  const key = hkdfSha256(shared, 'qc-p2p-prekey-v1');
  return aeadDecryptUtf8(key, params.sealed, params.aad);
}
