import './crypto-polyfill';

import * as ed from '@noble/ed25519';
import { sha256 as nobleSha256, sha512 as nobleSha512 } from '@noble/hashes/sha2.js';
import { bytesToHex, hexToBytes, utf8ToBytes } from '@noble/hashes/utils.js';
import * as Crypto from 'expo-crypto';
import { requireNativeModule } from 'expo';
import { Platform } from 'react-native';

const nativeMessageCrypto = Platform.OS === 'android' ? requireNativeModule<{
  signMessage(message: string, privateKey: string): Promise<string>;
  verifyMessage(message: string, signature: string, publicKey: string): Promise<boolean>;
}>('LanTransport') : null;

/**
 * Prefer sync noble APIs on React Native:
 * async paths depend on crypto.subtle, which is also missing in Hermes.
 */
ed.hashes.sha512 = (...messages: Uint8Array[]) => nobleSha512(ed.etc.concatBytes(...messages));

export function toHex(bytes: Uint8Array): string {
  return bytesToHex(bytes);
}

export function fromHex(hex: string): Uint8Array {
  return hexToBytes(hex);
}

export async function randomHex(byteLength: number): Promise<string> {
  const bytes = await Crypto.getRandomBytesAsync(byteLength);
  return toHex(bytes);
}

export function sha256Hex(input: string | Uint8Array): string {
  const data = typeof input === 'string' ? utf8ToBytes(input) : input;
  return toHex(nobleSha256(data));
}

/** Short display id: first 8 hex of SHA-256(entityId). */
export function shortShaId(entityId: string): string {
  return sha256Hex(entityId).slice(0, 8);
}

/** identityId = first 32 hex chars of sha256(publicKey). */
export function deriveIdentityId(publicKeyHex: string): string {
  return sha256Hex(publicKeyHex).slice(0, 32);
}

export async function generateKeyPair(): Promise<{
  publicKey: string;
  privateKey: string;
}> {
  // Pass an explicit seed so we never rely on WebCrypto CSPRNG internals.
  const seed = await Crypto.getRandomBytesAsync(32);
  const { secretKey, publicKey } = ed.keygen(seed);
  return {
    publicKey: toHex(publicKey),
    privateKey: toHex(secretKey),
  };
}

export async function signMessage(message: string, privateKeyHex: string): Promise<string> {
  if (Platform.OS === 'android') return nativeMessageCrypto!.signMessage(message, privateKeyHex);
  const signature = ed.sign(utf8ToBytes(message), fromHex(privateKeyHex));
  return toHex(signature);
}

export async function verifySignature(
  message: string,
  signatureHex: string,
  publicKeyHex: string
): Promise<boolean> {
  try {
    if (Platform.OS === 'android') return await nativeMessageCrypto!.verifyMessage(message, signatureHex, publicKeyHex);
    return ed.verify(fromHex(signatureHex), utf8ToBytes(message), fromHex(publicKeyHex));
  } catch {
    return false;
  }
}

export async function generateJoinToken(): Promise<string> {
  return randomHex(16);
}

/** Short-lived LAN migration wrap: XOR stream keyed by wrapKey (not for long-term storage). */
export function wrapBytes(plaintext: Uint8Array, wrapKeyHex: string): Uint8Array {
  const key = nobleSha256(fromHex(wrapKeyHex));
  const out = new Uint8Array(plaintext.length);
  for (let i = 0; i < plaintext.length; i += 1) {
    out[i] = plaintext[i]! ^ key[i % key.length]!;
  }
  return out;
}

export function unwrapBytes(ciphertext: Uint8Array, wrapKeyHex: string): Uint8Array {
  return wrapBytes(ciphertext, wrapKeyHex);
}

export function utf8Encode(text: string): Uint8Array {
  return utf8ToBytes(text);
}

export function utf8Decode(bytes: Uint8Array): string {
  return new TextDecoder().decode(bytes);
}
