/**
 * Me sponsored banner hide-until-EOD (agent.24).
 * Reward from a rewarded ad grants hide until local 23:59:59.999 today.
 */

import * as SecureStore from 'expo-secure-store';
import { requireNativeModule } from 'expo';
import { Platform } from 'react-native';
import ChatThreadModule from 'chat-thread';

const HIDE_UNTIL_KEY = 'qc.meBannerHideUntil.v1';
const NativeSettings = Platform.OS === 'android'
  ? requireNativeModule<{ getAppSetting(key: string): Promise<string | null>; setAppSetting(key: string, value: string): Promise<void> }>('ChatThread')
  : null;
let settingsMigration: Promise<void> | null = null;

async function readHideUntilSetting(): Promise<string | null> {
  if (Platform.OS !== 'android') return SecureStore.getItemAsync(HIDE_UNTIL_KEY);
  if (!NativeSettings) throw new Error('Android native settings storage is unavailable.');
  if (!settingsMigration) {
    settingsMigration = (async () => {
      const legacy = await SecureStore.getItemAsync(HIDE_UNTIL_KEY);
      if (legacy !== null && await NativeSettings.getAppSetting(HIDE_UNTIL_KEY) === null) {
        await NativeSettings.setAppSetting(HIDE_UNTIL_KEY, legacy);
      }
      if (legacy !== null) await SecureStore.deleteItemAsync(HIDE_UNTIL_KEY).catch(() => undefined);
    })().catch((error) => { settingsMigration = null; throw error; });
  }
  await settingsMigration;
  return NativeSettings.getAppSetting(HIDE_UNTIL_KEY);
}

async function writeHideUntilSetting(value: string): Promise<void> {
  if (Platform.OS !== 'android') return SecureStore.setItemAsync(HIDE_UNTIL_KEY, value);
  if (!NativeSettings) throw new Error('Android native settings storage is unavailable.');
  await NativeSettings.setAppSetting(HIDE_UNTIL_KEY, value);
  await SecureStore.deleteItemAsync(HIDE_UNTIL_KEY).catch(() => undefined);
}

const listeners = new Set<() => void>();

let cachedUntil: number | null | undefined;

function endOfLocalDayMs(from = new Date()): number {
  return new Date(from.getFullYear(), from.getMonth(), from.getDate(), 23, 59, 59, 999).getTime();
}

function notify(): void {
  listeners.forEach((listener) => {
    try {
      listener();
    } catch (e) {
      console.warn('[banner-hide] listener error', e);
    }
  });
}

export function subscribeBannerHide(listener: () => void): () => void {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

export async function getBannerHideUntilMs(): Promise<number | null> {
  if (cachedUntil !== undefined) {
    if (cachedUntil != null && cachedUntil <= Date.now()) {
      cachedUntil = null;
      void writeHideUntilSetting('0').catch(() => undefined);
    }
    return cachedUntil;
  }
  try {
    if (Platform.OS === 'android') {
      await readHideUntilSetting(); // One-time legacy SecureStore migration.
      const nativeUntil = await ChatThreadModule.getMeBannerHideUntilMs();
      cachedUntil = nativeUntil != null && nativeUntil > Date.now() ? nativeUntil : null;
      return cachedUntil;
    }
    const raw = await readHideUntilSetting();
    const n = raw ? Number(raw) : NaN;
    if (!Number.isFinite(n) || n <= Date.now()) {
      cachedUntil = null;
      if (raw) void writeHideUntilSetting('0').catch(() => undefined);
      return null;
    }
    cachedUntil = n;
    return n;
  } catch {
    cachedUntil = null;
    return null;
  }
}

export async function isMeBannerHidden(): Promise<boolean> {
  const until = await getBannerHideUntilMs();
  return until != null && until > Date.now();
}

/** Grant hide until local end of today after a successful rewarded view. */
export async function grantMeBannerHideUntilEndOfDay(): Promise<number> {
  const until = Platform.OS === 'android'
    ? await ChatThreadModule.grantMeBannerHideUntilEndOfLocalDay()
    : endOfLocalDayMs();
  cachedUntil = until;
  try {
    if (Platform.OS !== 'android') {
      await writeHideUntilSetting(String(until));
    } else {
      await SecureStore.deleteItemAsync(HIDE_UNTIL_KEY).catch(() => undefined);
    }
  } catch (e) {
    console.warn('[banner-hide] save failed', e);
  }
  notify();
  return until;
}

/** Native rewarded playback already persisted the grant. Publish it to a
 * retained Me root without performing a second grant or a storage write. */
export function publishBannerHide(until: number) {
  cachedUntil = until;
  notify();
}

export function formatBannerHideUntilLabel(untilMs: number): string {
  const d = new Date(untilMs);
  const hh = String(d.getHours()).padStart(2, '0');
  const mm = String(d.getMinutes()).padStart(2, '0');
  return `${hh}:${mm}`;
}
