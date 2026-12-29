import { Platform } from 'react-native';
import { LanTransportNative } from 'lan-transport';

export type PlayIntegrityState = 'unavailable' | 'pass' | 'fail';

export type PlayIntegrityStatus = {
  state: PlayIntegrityState;
  reason: string;
  checkedAtMs: number;
  raiseBar: boolean;
  blockLan: boolean;
};

/**
 * agent.30 Phase B — opportunistic Play Integrity from JS.
 *
 * Configure once (optional). If cloud project / decode URL missing → always
 * `unavailable` and LAN stays TEE-only (raise bar skipped).
 */
export async function configurePlayIntegrity(options: {
  cloudProjectNumber?: number;
  decodeUrl?: string;
  rejectOnFail?: boolean;
  allowSoftwareQuicCert?: boolean;
}): Promise<void> {
  if (Platform.OS !== 'android' || !LanTransportNative?.configurePlayIntegrity) return;
  await LanTransportNative.configurePlayIntegrity(options);
}

export async function refreshPlayIntegrity(nonce?: string): Promise<PlayIntegrityStatus | null> {
  if (Platform.OS !== 'android' || !LanTransportNative?.refreshPlayIntegrity) return null;
  return (await LanTransportNative.refreshPlayIntegrity(
    nonce ? { nonce } : {},
  )) as PlayIntegrityStatus;
}

export async function getPlayIntegrityStatus(): Promise<PlayIntegrityStatus | null> {
  if (Platform.OS !== 'android' || !LanTransportNative?.getPlayIntegrityStatus) return null;
  return (await LanTransportNative.getPlayIntegrityStatus()) as PlayIntegrityStatus;
}

/**
 * Call when app is foreground + network may be available.
 * Failures / unavailable never throw to callers — TEE path remains valid.
 */
export async function maybeRefreshPlayIntegrity(): Promise<PlayIntegrityStatus | null> {
  try {
    return await refreshPlayIntegrity();
  } catch {
    return null;
  }
}
