/**
 * agent.14 §7.7 transport shell bridge.
 * Full packageSeed / K(slot) stay in native (7.7.1).
 */

import Constants from 'expo-constants';
import { LanTransportNative } from 'lan-transport';

export type ShellPublicInfo = {
  appVer: string;
  packageName?: string;
  versionCode?: number;
  firstInstallTime?: number;
  installerPackage?: string;
  deviceSdkInt?: number;
  targetSdkInt?: number;
  signingCertShort?: string;
  gateway: string;
  ssid: string;
  /** Native already truncates this to the first three BSSID octets. */
  bssidPrefix: string;
  /** Current-slot magic (hex of K[0:5]). */
  magicShort: string;
  /** Previous / next slot magics for the Me Dynamic Cohort UI. */
  magicPrev: string;
  magicNext: string;
  /** ok | poison | dev_unpinned */
  pinStatus?: string;
  hermesReady?: boolean;
  slot?: number;
  findMoreWithBssid?: boolean;
};

export type ShellOpenResult =
  | { ok: true; envelope: string }
  | {
      ok: false;
      code:
        | 'VERSION_MISMATCH'
        | 'FINGERPRINT_MISMATCH'
        | 'MAGIC_MISMATCH'
        | 'NOT_SHELL'
        | 'DECRYPT_FAILED'
        | 'UNAVAILABLE';
    };

function localAppVer(): string {
  return Constants.expoConfig?.version ?? '1.0.0';
}

export async function getShellPublicInfo(): Promise<ShellPublicInfo> {
  try {
    if (LanTransportNative?.getShellPublicInfo) {
      const info = await LanTransportNative.getShellPublicInfo();
      const current = info.magicShort ?? '-----';
      return {
        appVer: info.appVer ?? localAppVer(),
        packageName: info.packageName,
        versionCode: info.versionCode,
        firstInstallTime: info.firstInstallTime,
        installerPackage: info.installerPackage,
        deviceSdkInt: info.deviceSdkInt,
        targetSdkInt: info.targetSdkInt,
        signingCertShort: info.signingCertShort,
        gateway: info.gateway ?? '',
        ssid: info.ssid ?? '',
        bssidPrefix: info.bssidPrefix ?? '',
        magicShort: current,
        magicPrev: info.magicPrev ?? current,
        magicNext: info.magicNext ?? current,
        pinStatus: info.pinStatus,
        hermesReady: info.hermesReady,
        slot: info.slot,
        findMoreWithBssid: info.findMoreWithBssid,
      };
    }
  } catch {
    // fall through
  }
  return {
    appVer: localAppVer(),
    hermesReady: false,
    gateway: '',
    ssid: '',
    bssidPrefix: '',
    magicShort: '-----',
    magicPrev: '-----',
    magicNext: '-----',
  };
}

/** Refresh cached SSID/BSSID after a permission or Android Settings change. */
export async function refreshShellNetworkMaterial(): Promise<void> {
  try {
    await LanTransportNative?.refreshShellNetworkMaterial?.();
  } catch {
    // Native refresh is best-effort; the next shell read still retries.
  }
}

export async function sealApplicationEnvelope(applicationEnvelope: string): Promise<string> {
  try {
    if (LanTransportNative?.sealShell) {
      return await LanTransportNative.sealShell(applicationEnvelope);
    }
  } catch {
    // fall through
  }
  return applicationEnvelope;
}

export async function openApplicationEnvelope(wire: string): Promise<ShellOpenResult> {
  try {
    if (LanTransportNative?.openShell) {
      const result = await LanTransportNative.openShell(wire);
      if (result?.ok && typeof result.envelope === 'string') {
        return { ok: true, envelope: result.envelope };
      }
      const code = result?.code;
      if (
        code === 'VERSION_MISMATCH' ||
        code === 'FINGERPRINT_MISMATCH' ||
        code === 'MAGIC_MISMATCH' ||
        code === 'NOT_SHELL' ||
        code === 'DECRYPT_FAILED'
      ) {
        return { ok: false, code };
      }
      return { ok: false, code: 'DECRYPT_FAILED' };
    }
  } catch {
    // fall through
  }
  return { ok: true, envelope: wire };
}
