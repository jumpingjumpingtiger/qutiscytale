import { Platform } from 'react-native';
import * as SecureStore from 'expo-secure-store';
import { LanTransportNative } from 'lan-transport';

type Key = 'bssid' | 'autoDiscovery' | 'onboarding';
const ready = new Map<Key, Promise<void>>();
export const hasNativeDiscoveryPreferences = () => Platform.OS === 'android';
function requireNativePreferences() {
  if (Platform.OS !== 'android') throw new Error('Native discovery preferences are Android-only.');
  if (!LanTransportNative?.loadDiscoveryPreference || !LanTransportNative.saveDiscoveryPreference) {
    throw new Error('Android native discovery preference storage is required but unavailable.');
  }
  return LanTransportNative;
}
async function migrate(key: Key, legacyKey: string): Promise<void> {
  let pending = ready.get(key);
  if (!pending) {
    pending = (async () => {
      const legacy = await SecureStore.getItemAsync(legacyKey);
      await requireNativePreferences().loadDiscoveryPreference(key, legacy);
      await SecureStore.deleteItemAsync(legacyKey).catch(() => undefined);
    })().catch((error) => { ready.delete(key); throw error; });
    ready.set(key, pending);
  }
  await pending;
}
export async function loadNativeDiscoveryPreference(key: Key, legacyKey: string): Promise<boolean> {
  await migrate(key, legacyKey);
  return requireNativePreferences().loadDiscoveryPreference(key, null);
}
export async function saveNativeDiscoveryPreference(key: Key, legacyKey: string, enabled: boolean): Promise<void> {
  await migrate(key, legacyKey);
  await requireNativePreferences().saveDiscoveryPreference(key, enabled);
}
