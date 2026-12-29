import * as Network from 'expo-network';
import { Platform } from 'react-native';

import { lanTransport } from '@/services/lan-transport';

/** Prefer Wi‑Fi BSSID; always attach /24 subnet so fallback compares still work. */
export async function getLanBoundHint(): Promise<string | null> {
  if (Platform.OS === 'android') {
    const nativeHint = await lanTransport.getLanBoundHint();
    if (nativeHint !== null) return nativeHint;
  }
  const subnet = await subnetHint();
  try {
    const bssid = await lanTransport.getWifiBssid();
    if (bssid) {
      return subnet ? `bssid:${bssid}|${subnet}` : `bssid:${bssid}`;
    }
  } catch {
    // Native may be unavailable until a custom build is installed.
  }
  return subnet;
}

async function subnetHint(): Promise<string | null> {
  const ip = Platform.OS === 'android'
    ? await lanTransport.getWifiIpv4()
    : await Network.getIpAddressAsync().catch(() => null);
  if (!ip || ip === '0.0.0.0') return null;
  const parts = ip.split('.');
  if (parts.length !== 4) return `ip:${ip}`;
  return `subnet:${parts[0]}.${parts[1]}.${parts[2]}.0/24`;
}

function parseHintParts(hint: string): { bssid?: string; subnet?: string; ip?: string } {
  const out: { bssid?: string; subnet?: string; ip?: string } = {};
  for (const part of hint.split('|')) {
    if (part.startsWith('bssid:')) out.bssid = part.slice('bssid:'.length);
    else if (part.startsWith('subnet:')) out.subnet = part;
    else if (part.startsWith('ip:')) out.ip = part;
  }
  return out;
}

/**
 * Whether the device is still on the LAN this lan_bound group was created on.
 * When the bound hint includes a BSSID, only an exact BSSID match counts —
 * matching /24 subnets on different APs (common 192.168.1.x) must not read as online.
 */
export function lanBoundHintsCompatible(
  bound: string | null | undefined,
  current: string | null
): boolean {
  if (!bound) return true;
  if (!current) return false;
  if (bound === current) return true;

  const a = parseHintParts(bound);
  const b = parseHintParts(current);

  if (a.bssid) {
    if (!b.bssid) return false;
    return a.bssid.toLowerCase() === b.bssid.toLowerCase();
  }

  // Legacy subnet/ip-only hints (no BSSID stored at group creation).
  if (a.subnet && b.subnet && a.subnet === b.subnet) return true;
  if (a.ip && b.ip && a.ip === b.ip) return true;
  return false;
}

/** Short label for LAN-bound UI (Groups / Chats / banner). */
export function formatLanBoundLabel(hint: string | null | undefined, maxLen = 18): string {
  if (!hint) return 'LAN';
  const parts = parseHintParts(hint);
  const raw = parts.bssid
    ? parts.bssid.replace(/:/g, '').slice(-8)
    : parts.subnet?.replace(/^subnet:/, '') ?? parts.ip?.replace(/^ip:/, '') ?? hint;
  const compact = raw.length > maxLen ? `${raw.slice(0, maxLen - 1)}…` : raw;
  return `LAN ${compact}`;
}

