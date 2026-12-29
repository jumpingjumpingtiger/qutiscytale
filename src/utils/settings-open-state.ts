import { loadAutoDiscoverPref } from '@/services/app-entry-prefs';
import { loadFindMoreWithBssidPref } from '@/services/find-more-bssid';

export type SettingsOpenState = { autoDiscover: boolean; findMore: boolean };

let snapshot: SettingsOpenState | null = null;
let pending: Promise<SettingsOpenState> | null = null;

/** A small in-memory first-paint snapshot; Settings still rechecks storage on focus. */
export function readSettingsOpenState(): SettingsOpenState | null {
  return snapshot;
}

export function warmSettingsOpenState(): Promise<SettingsOpenState> {
  if (pending) return pending;
  pending = Promise.all([loadAutoDiscoverPref(), loadFindMoreWithBssidPref()])
    .then(([autoDiscover, findMore]) => {
      snapshot = { autoDiscover, findMore };
      return snapshot;
    })
    .finally(() => {
      pending = null;
    });
  return pending;
}

export function patchSettingsOpenState(next: Partial<SettingsOpenState>): void {
  snapshot = { autoDiscover: false, findMore: false, ...snapshot, ...next };
}
