import * as SecureStore from 'expo-secure-store';
import { requireNativeModule } from 'expo';
import { Platform } from 'react-native';

type NativeSettingsModule = {
  getAppSetting: (key: string) => Promise<string | null>;
  setAppSetting: (key: string, value: string) => Promise<void>;
};

const nativeSettings = Platform.OS === 'android'
  ? requireNativeModule<NativeSettingsModule>('ChatThread')
  : null;

function requireNativeSettings(): NativeSettingsModule {
  if (!nativeSettings) throw new Error('Android native settings storage is unavailable.');
  return nativeSettings;
}

/** Android stores non-secret app preferences in native SQLite; import legacy SecureStore values once. */
export async function readAppPreference(key: string): Promise<string | null> {
  if (Platform.OS === 'android') {
    const settings = requireNativeSettings();
    try {
      const saved = await settings.getAppSetting(key);
      if (saved !== null) return saved;
      // Adopt an older SecureStore value only when native SQLite confirms that
      // this key has not been migrated yet. Native failures never fall through
      // to a second store; return the provider's default until SQLite recovers.
      const legacy = await SecureStore.getItemAsync(key);
      if (legacy !== null) {
        await settings.setAppSetting(key, legacy);
        await SecureStore.deleteItemAsync(key).catch(() => undefined);
      }
      return legacy;
    } catch {
      return null;
    }
  }
  try {
    return await SecureStore.getItemAsync(key);
  } catch {
    return null;
  }
}

export async function writeAppPreference(key: string, value: string): Promise<void> {
  if (Platform.OS === 'android') {
    await requireNativeSettings().setAppSetting(key, value);
    await SecureStore.deleteItemAsync(key).catch(() => undefined);
    return;
  }
  await SecureStore.setItemAsync(key, value);
}
