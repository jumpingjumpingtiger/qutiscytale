import { AppAlert as Alert } from '@/components/app-alert';
/**
 * Discover → FindMoreWithBSSID
 *
 * When enabled (+ Android precise location), shell material includes Wi‑Fi
 * SSID + BSSID so peers fingerprint the access point.
 * When disabled (or location denied → empty SSID/BSSID), material is
 * gateway-only — those cohorts do not mutually discover (expected).
 */

import * as SecureStore from 'expo-secure-store';
import {Linking, Platform} from 'react-native';
import * as Location from 'expo-location';

import { LanTransportNative } from 'lan-transport';
import { lanTransport } from '@/services/lan-transport';
import { hasNativeDiscoveryPreferences, loadNativeDiscoveryPreference, saveNativeDiscoveryPreference } from './native-discovery-preferences';

const PREF_KEY = 'qc.findMoreWithBssid.v1';
export async function getBssidLocationState(request = false): Promise<{ granted: boolean; canAskAgain: boolean; services: boolean }> {
  if (Platform.OS === 'android') {
    const nativeState = await lanTransport.discoveryLocationState(request);
    if (nativeState) return nativeState;
  }
  const permission = request ? await Location.requestForegroundPermissionsAsync() : await Location.getForegroundPermissionsAsync();
  return { granted: permission.granted, canAskAgain: permission.canAskAgain, services: await Location.hasServicesEnabledAsync() };
}

export async function loadFindMoreWithBssidPref(): Promise<boolean> {
  if (hasNativeDiscoveryPreferences()) return loadNativeDiscoveryPreference('bssid', PREF_KEY);
  try {
    return (await SecureStore.getItemAsync(PREF_KEY)) === '1';
  } catch {
    return false;
  }
}

async function saveFindMoreWithBssidPref(enabled: boolean): Promise<void> {
  if (hasNativeDiscoveryPreferences()) return saveNativeDiscoveryPreference('bssid', PREF_KEY, enabled);
  try {
    await SecureStore.setItemAsync(PREF_KEY, enabled ? '1' : '0');
  } catch {
    // ignore
  }
}

export async function applyFindMoreWithBssid(enabled: boolean): Promise<void> {
  await saveFindMoreWithBssidPref(enabled);
  if (hasNativeDiscoveryPreferences()) return;
  try {
    if (LanTransportNative?.setFindMoreWithBssid) {
      await LanTransportNative.setFindMoreWithBssid(enabled);
    }
  } catch {
    // native unavailable
  }
}

/** Restore saved preference into native at boot (before / with LAN start). */
export async function restoreFindMoreWithBssidToNative(): Promise<boolean> {
  const enabled = await loadFindMoreWithBssidPref();
  await applyFindMoreWithBssid(enabled);
  return enabled;
}

/**
 * User toggles FindMoreWithBSSID on Discover.
 * Enabling prompts for precise location so SSID/BSSID can be read.
 */
export async function enableFindMoreWithBssidFlow(): Promise<{
  enabled: boolean;
  note: string;
}> {
  const proceed = await new Promise<boolean>((resolve) => {
    Alert.alert(
      'Find more with BSSID',
      [
        'This uses your Wi‑Fi name (SSID) and access-point address (BSSID) so peers on the same AP can find each other more precisely.',
        '',
        'Android only exposes SSID/BSSID when Location (precise) is allowed and Location is on. LanLocalChat does not use GPS tracking.',
        '',
        'If you leave this off (or deny location), you stay in the gateway-only cohort and will not discover peers who turned Find more with BSSID on — that is expected.',
      ].join('\n'),
      [
        { text: 'Not now', style: 'cancel', onPress: () => resolve(false) },
        { text: 'Enable', onPress: () => resolve(true) },
      ]
    );
  });

  if (!proceed) {
    return { enabled: false, note: 'Find more with BSSID left off.' };
  }

  const current = await getBssidLocationState();
  let granted = current.granted;
  if (!granted) {
    const requested = await getBssidLocationState(true);
    granted = requested.granted;
    if (!granted) {
      await applyFindMoreWithBssid(false);
      if (!requested.canAskAgain) {
        Alert.alert(
          'Precise location needed',
          [
            'Open system Settings → LanLocalChat → Location → Allow while using the app (precise).',
            'Then return and turn on Find more with BSSID again.',
          ].join('\n'),
          [
            { text: 'Cancel', style: 'cancel' },
            {
              text: 'Open Settings',
              onPress: () => {
                if (Platform.OS === 'ios') {
                  void Linking.openURL('app-settings:');
                } else {
                  void Linking.openSettings();
                }
              },
            },
          ]
        );
      }
      return {
        enabled: false,
        note: 'Location denied — staying in gateway-only discovery.',
      };
    }
  }

  const { services } = await getBssidLocationState();
  if (!services) {
    Alert.alert(
      'Turn on Location',
      'Device Location services must be on for Android to expose Wi‑Fi SSID/BSSID.'
    );
  }

  await applyFindMoreWithBssid(true);
  return {
    enabled: true,
    note: services
      ? 'Find more with BSSID on — SSID/BSSID included when readable.'
      : 'Find more with BSSID on, but Location services look off — SSID/BSSID may stay empty.',
  };
}

export async function disableFindMoreWithBssid(): Promise<void> {
  await applyFindMoreWithBssid(false);
}
