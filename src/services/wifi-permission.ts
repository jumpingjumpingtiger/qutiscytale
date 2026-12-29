import { AppAlert as Alert } from '@/components/app-alert';
import {Linking, Platform} from 'react-native';
import * as Location from 'expo-location';
import { lanTransport } from '@/services/lan-transport';

/**
 * LAN-bound groups need Wi‑Fi BSSID. On Android that requires foreground
 * location permission (and often Location services enabled).
 */
export async function ensureLanBoundPermissions(): Promise<{
  granted: boolean;
  canAskAgain: boolean;
}> {
  if (Platform.OS === 'android') {
    const native = await lanTransport.discoveryLocationState(false);
    if (native) return { granted: native.granted, canAskAgain: native.canAskAgain };
  }
  const current = await Location.getForegroundPermissionsAsync();
  if (current.granted) {
    return { granted: true, canAskAgain: current.canAskAgain };
  }

  const nativeRequested = Platform.OS === 'android'
    ? await lanTransport.discoveryLocationState(true)
    : null;
  if (nativeRequested) {
    return { granted: nativeRequested.granted, canAskAgain: nativeRequested.canAskAgain };
  }
  const requested = await Location.requestForegroundPermissionsAsync();
  return {
    granted: requested.granted,
    canAskAgain: requested.canAskAgain,
  };
}

export function explainLanBoundPermission(): Promise<boolean> {
  return new Promise((resolve) => {
    Alert.alert(
      'Location permission required',
      [
        'LAN-bound groups are tied to this Wi‑Fi access point (BSSID).',
        '',
        'Android only exposes the BSSID when Location permission is granted and Location is on. LanLocalChat uses it solely to fingerprint the local Wi‑Fi — not to track GPS.',
        '',
        'Without this permission, create/join for LAN-bound groups cannot verify you are on the same physical network.',
      ].join('\n'),
      [
        { text: 'Not now', style: 'cancel', onPress: () => resolve(false) },
        {
          text: 'Continue',
          onPress: () => resolve(true),
        },
      ]
    );
  });
}

export function promptOpenSettingsForLanBound(): void {
  Alert.alert(
    'Enable Location for Wi‑Fi BSSID',
    [
      '1. Open system Settings for LanLocalChat.',
      '2. Allow Location (While using the app).',
      '3. Turn on device Location / Wi‑Fi scanning if prompted.',
      '',
      'Then return here and retry create or join.',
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

/** Full gate used by create/join LAN-bound flows. */
export async function requireLanBoundAccess(): Promise<boolean> {
  const ok = await explainLanBoundPermission();
  if (!ok) return false;

  const { granted, canAskAgain } = await ensureLanBoundPermissions();
  if (granted) return true;

  if (!canAskAgain) {
    promptOpenSettingsForLanBound();
  } else {
    Alert.alert(
      'Permission denied',
      'Location is required to read the Wi‑Fi BSSID for LAN-bound groups.'
    );
  }
  return false;
}
