/**
 * agent.25 — optional user-layer room passphrase mixed into LanShell IKM.
 * Default off uses placeholder `000000` in KDF → same cohort as today.
 */

import * as SecureStore from 'expo-secure-store';
import * as Crypto from 'expo-crypto';
import { LanTransportNative } from 'lan-transport';
import { Platform } from 'react-native';

import { hkdfSha256, randomBytes } from '@/utils/aead';
import { toHex, utf8Encode } from '@/utils/crypto';
import type { RoomPassphraseQrPayload } from '@/types/models';

export type { RoomPassphraseQrPayload } from '@/types/models';

const STORE_KEY = 'qc.roomPassphrase.v1';
const nativeRoomAvailable = () => Platform.OS === 'android';
let nativeRoomReady: Promise<void> | null = null;
async function ensureNativeRoom(): Promise<void> {
  if (!nativeRoomReady) {
    nativeRoomReady = (async () => {
      if (!LanTransportNative) throw new Error('Android LanTransport is required for Room state.');
      // Android adopts legacy SecureStore values inside LanTransport and
      // deletes them only after the encrypted native vault write succeeds.
      await LanTransportNative.ensureRoomStateLoaded();
    })().catch((error) => { nativeRoomReady = null; throw error; });
  }
  await nativeRoomReady;
}
export const PLACEHOLDER_SECRET = '000000';
export const PIN_CHARSET = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789';
export const EXPIRY_PRESETS_HOURS = [1, 6, 12, 24] as const;
export const DEFAULT_EXPIRY_HOURS = 24;
export type ExpiryUnit = 'min' | 'hour' | 'day';
export const DEFAULT_EXPIRY_AMOUNT_BY_UNIT: Record<ExpiryUnit, number> = {
  min: 60,
  hour: 12,
  day: 7,
};
export const DEFAULT_EXPIRY_UNIT: ExpiryUnit = 'hour';
export const DEFAULT_EXPIRY_AMOUNT = DEFAULT_EXPIRY_AMOUNT_BY_UNIT[DEFAULT_EXPIRY_UNIT];
export const MAX_EXPIRY_HOURS = 168;

export function defaultExpiryAmountForUnit(unit: ExpiryUnit): number {
  return DEFAULT_EXPIRY_AMOUNT_BY_UNIT[unit];
}

const PHRASE_WORDS = [
  'amber',
  'anchor',
  'atlas',
  'beacon',
  'bridge',
  'cedar',
  'cipher',
  'coral',
  'delta',
  'ember',
  'falcon',
  'forest',
  'garden',
  'harbor',
  'ivory',
  'jade',
  'kernel',
  'lantern',
  'meadow',
  'mirror',
  'nebula',
  'orbit',
  'pilot',
  'prism',
  'quartz',
  'river',
  'signal',
  'summit',
  'tunnel',
  'vertex',
  'willow',
  'zenith',
] as const;

export type RoomPassphraseMode = 'pin6' | 'phrase';
export type RoomPassphraseOrigin = 'local' | 'imported';

export interface RoomPassphraseRecord {
  enabled: boolean;
  mode: RoomPassphraseMode;
  secret: string;
  expiresAt: number;
  createdAt: number;
  origin: RoomPassphraseOrigin;
}

export type RoomPassphraseUiState = 'off' | 'active_local' | 'active_imported' | 'expired';

const listeners = new Set<() => void>();

function notifyListeners() {
  listeners.forEach((fn) => fn());
}

export function subscribeRoomPassphrase(cb: () => void): () => void {
  listeners.add(cb);
  const nativeSubscription = nativeRoomAvailable()
    ? LanTransportNative!.addListener('onRoomStateChanged', cb)
    : null;
  return () => {
    listeners.delete(cb);
    nativeSubscription?.remove();
  };
}

export function normalizeRoomSecret(secret: string): string {
  return secret.trim();
}

export function deriveRoomSecretHex(sourceSecret: string): Uint8Array {
  return hkdfSha256(
    utf8Encode(normalizeRoomSecret(sourceSecret)),
    'shell-user-cohort',
    32,
    utf8Encode('lanlocalchat-room-v1')
  );
}

export function deriveRoomSecretHexString(sourceSecret: string): string {
  return toHex(deriveRoomSecretHex(sourceSecret));
}

export function getEffectiveSourceSecret(
  record: RoomPassphraseRecord | null,
  now = Date.now()
): string {
  if (!record?.enabled) return PLACEHOLDER_SECRET;
  if (record.expiresAt <= now) return PLACEHOLDER_SECRET;
  return record.secret;
}

export function getUiState(
  record: RoomPassphraseRecord | null,
  now = Date.now()
): RoomPassphraseUiState {
  if (!record?.enabled) return 'off';
  if (record.expiresAt <= now) return 'expired';
  return record.origin === 'imported' ? 'active_imported' : 'active_local';
}

export function formatExpiry(ts: number): string {
  return new Date(ts).toLocaleString();
}

export function hoursToExpiresAt(hours: number): number {
  return Date.now() + Math.max(1, hours) * 60 * 60 * 1000;
}

export function durationToExpiresAt(amount: number, unit: ExpiryUnit): number {
  const ms =
    unit === 'min'
      ? amount * 60 * 1000
      : unit === 'hour'
        ? amount * 60 * 60 * 1000
        : amount * 24 * 60 * 60 * 1000;
  const minMs = unit === 'min' ? 60_000 : unit === 'hour' ? 3_600_000 : 86_400_000;
  return Date.now() + Math.max(minMs, ms);
}

export function validateExpiryDuration(amount: number, unit: ExpiryUnit): string | null {
  if (!Number.isFinite(amount) || amount < 1 || !Number.isInteger(amount)) {
    return 'Enter a whole number of at least 1.';
  }
  const hours = unit === 'min' ? amount / 60 : unit === 'hour' ? amount : amount * 24;
  if (hours > MAX_EXPIRY_HOURS) {
    return `Expiry must be at most ${MAX_EXPIRY_HOURS} hours (7 days).`;
  }
  return null;
}

export function buildRoomPassphraseQrPayload(
  record: RoomPassphraseRecord
): RoomPassphraseQrPayload {
  return {
    v: 1,
    kind: 'room_passphrase',
    mode: record.mode,
    secret: record.secret,
    expiresAt: record.expiresAt,
  };
}

export function buildRoomPassphraseQrJson(record: RoomPassphraseRecord): string {
  return JSON.stringify(buildRoomPassphraseQrPayload(record));
}

export function isValidPin6(value: string): boolean {
  const trimmed = normalizeRoomSecret(value);
  if (trimmed.length !== 6) return false;
  for (const ch of trimmed) {
    if (!PIN_CHARSET.includes(ch)) return false;
  }
  return true;
}

export function isValidPhrase(value: string): boolean {
  return normalizeRoomSecret(value).length >= 4;
}

export async function randomPin6(): Promise<string> {
  if (nativeRoomAvailable()) {
    if (!LanTransportNative) throw new Error('Android LanTransport is required for Room secret generation.');
    return LanTransportNative.generateRoomPassphrase('pin6');
  }
  const bytes = await randomBytes(6);
  let out = '';
  for (let i = 0; i < 6; i++) {
    out += PIN_CHARSET[bytes[i]! % PIN_CHARSET.length]!;
  }
  return out;
}

export const PHRASE_WORD_COUNT_MIN = 6;
export const PHRASE_WORD_COUNT_MAX = 12;

export async function randomPhrase(wordCount?: number): Promise<string> {
  if (nativeRoomAvailable()) {
    if (!LanTransportNative) throw new Error('Android LanTransport is required for Room secret generation.');
    return LanTransportNative.generateRoomPassphrase('phrase', wordCount);
  }
  let count = wordCount;
  if (count === undefined) {
    const [byte] = await randomBytes(1);
    count =
      PHRASE_WORD_COUNT_MIN +
      (byte! % (PHRASE_WORD_COUNT_MAX - PHRASE_WORD_COUNT_MIN + 1));
  }
  const bytes = await randomBytes(count);
  const words: string[] = [];
  for (let i = 0; i < count; i++) {
    words.push(PHRASE_WORDS[bytes[i]! % PHRASE_WORDS.length]!);
  }
  return words.join(' ');
}

export async function loadRoomPassphrase(): Promise<RoomPassphraseRecord | null> {
  if (nativeRoomAvailable()) {
    await ensureNativeRoom();
    const summary = await LanTransportNative!.getRoomPassphraseSummary();
    return summary ? { ...(JSON.parse(summary) as Omit<RoomPassphraseRecord, 'secret'>), secret: '' } : null;
  }
  try {
    const raw = await SecureStore.getItemAsync(STORE_KEY);
    if (!raw) return null;
    const parsed = JSON.parse(raw) as RoomPassphraseRecord;
    if (!parsed || typeof parsed !== 'object' || !parsed.enabled) return null;
    return parsed;
  } catch {
    return null;
  }
}

export async function loadRoomPassphraseSummary(): Promise<RoomPassphraseRecord | null> {
  if (nativeRoomAvailable()) {
    if (!LanTransportNative) throw new Error('Android LanTransport is required for Room state.');
    await ensureNativeRoom();
    const raw = await LanTransportNative.getRoomPassphraseSummary();
    return raw ? { ...(JSON.parse(raw) as Omit<RoomPassphraseRecord, 'secret'>), secret: '' } : null;
  }
  return loadRoomPassphrase();
}

/** Return the small label shown in Me without loading Room secret material into JS on Android. */
export async function getRoomPassphrasePrefix(): Promise<string> {
  if (nativeRoomAvailable()) {
    if (!LanTransportNative) throw new Error('Android LanTransport is required for Room state.');
    await ensureNativeRoom();
    return LanTransportNative.getRoomPassphrasePrefix();
  }
  const record = await loadRoomPassphrase();
  if (!record?.enabled || record.expiresAt <= Date.now()) return '—';
  const hash = await Crypto.digestStringAsync(Crypto.CryptoDigestAlgorithm.MD5, record.secret);
  return `${hash.slice(0, 8)}…`;
}

async function saveRoomPassphrase(record: RoomPassphraseRecord | null): Promise<void> {
  if (nativeRoomAvailable()) {
    await ensureNativeRoom();
    await LanTransportNative!.saveRoomState(record ? JSON.stringify(record) : null);
    return;
  }
  if (!record) {
    await SecureStore.deleteItemAsync(STORE_KEY);
    return;
  }
  await SecureStore.setItemAsync(STORE_KEY, JSON.stringify(record), {
    keychainAccessible: SecureStore.WHEN_UNLOCKED_THIS_DEVICE_ONLY,
  });
}

export async function applyRoomPassphraseToNative(
  record?: RoomPassphraseRecord | null
): Promise<void> {
  if (nativeRoomAvailable()) {
    await ensureNativeRoom();
    return;
  }
  const rec = record === undefined ? await loadRoomPassphrase() : record;
  const source = getEffectiveSourceSecret(rec);
  const hex = deriveRoomSecretHexString(source);
  try {
    if (!LanTransportNative) throw new Error('Android LanTransport is required to apply Room state.');
    await LanTransportNative.setShellRoomSecret(hex);
  } catch {
    // native unavailable (web / Expo Go)
  }
}

export async function restoreRoomPassphraseToNative(): Promise<void> {
  await applyRoomPassphraseToNative();
}

export async function saveAndApplyRoomPassphrase(record: RoomPassphraseRecord): Promise<void> {
  await saveRoomPassphrase(record);
  await applyRoomPassphraseToNative(record);
  notifyListeners();
}

export async function disableRoomPassphrase(): Promise<void> {
  await saveRoomPassphrase(null);
  await applyRoomPassphraseToNative(null);
  notifyListeners();
}

export async function createLocalRoomPassphrase(opts: {
  mode: RoomPassphraseMode;
  secret: string;
  expiresAt: number;
}): Promise<RoomPassphraseRecord> {
  const record: RoomPassphraseRecord = {
    enabled: true,
    mode: opts.mode,
    secret: normalizeRoomSecret(opts.secret),
    expiresAt: opts.expiresAt,
    createdAt: Date.now(),
    origin: 'local',
  };
  await saveAndApplyRoomPassphrase(record);
  return record;
}

export async function importRoomPassphraseFromQr(
  payload: RoomPassphraseQrPayload
): Promise<boolean> {
  if (nativeRoomAvailable()) {
    if (!LanTransportNative) throw new Error('Android LanTransport is required to import Room state.');
    await ensureNativeRoom();
    await LanTransportNative.importRoomPassphraseQr(JSON.stringify(payload));
    notifyListeners();
    // NativeRoomState applies the new KDF secret and resets the cohort itself.
    return true;
  }
  if (payload.expiresAt <= Date.now()) {
    throw new Error('This room passphrase QR has expired.');
  }
  await saveAndApplyRoomPassphrase({
    enabled: true,
    mode: payload.mode,
    secret: payload.secret,
    expiresAt: payload.expiresAt,
    createdAt: Date.now(),
    origin: 'imported',
  });
  return false;
}
