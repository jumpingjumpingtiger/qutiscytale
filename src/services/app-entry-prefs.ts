/**
 * App entry preferences (agent.21):
 * - First-run onboarding (privacy / location / auto-discover)
 * - Auto-discover on cold start
 */

import * as SecureStore from 'expo-secure-store';
import { hasNativeDiscoveryPreferences, loadNativeDiscoveryPreference, saveNativeDiscoveryPreference } from './native-discovery-preferences';

const ONBOARDING_KEY = 'qc.entryOnboarding.v1';
const AUTO_DISCOVER_KEY = 'qc.autoDiscover.v1';

/** True until the first AppEntryController mount in this JS process completes cold-start handling. */
let coldStartPending = true;

export function consumeColdStart(): boolean {
  if (!coldStartPending) return false;
  coldStartPending = false;
  return true;
}

export async function isEntryOnboardingDone(): Promise<boolean> {
  if (hasNativeDiscoveryPreferences()) return loadNativeDiscoveryPreference('onboarding', ONBOARDING_KEY);
  try {
    return (await SecureStore.getItemAsync(ONBOARDING_KEY)) === '1';
  } catch {
    return false;
  }
}

export async function markEntryOnboardingDone(): Promise<void> {
  if (hasNativeDiscoveryPreferences()) return saveNativeDiscoveryPreference('onboarding', ONBOARDING_KEY, true);
  try {
    await SecureStore.setItemAsync(ONBOARDING_KEY, '1');
  } catch {
    // ignore
  }
}

export async function loadAutoDiscoverPref(): Promise<boolean> {
  if (hasNativeDiscoveryPreferences()) return loadNativeDiscoveryPreference('autoDiscovery', AUTO_DISCOVER_KEY);
  try {
    const v = await SecureStore.getItemAsync(AUTO_DISCOVER_KEY);
    // Default off until the user opts in (first-run card or Settings).
    return v === '1';
  } catch {
    return false;
  }
}

export async function saveAutoDiscoverPref(enabled: boolean): Promise<void> {
  if (hasNativeDiscoveryPreferences()) return saveNativeDiscoveryPreference('autoDiscovery', AUTO_DISCOVER_KEY, enabled);
  try {
    await SecureStore.setItemAsync(AUTO_DISCOVER_KEY, enabled ? '1' : '0');
  } catch {
    // ignore
  }
}
