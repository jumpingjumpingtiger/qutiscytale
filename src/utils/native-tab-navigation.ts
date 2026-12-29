import { router } from 'expo-router';
import { useSyncExternalStore } from 'react';
import { Platform } from 'react-native';

export const nativeTabs = ['chats', 'discover', 'contacts', 'groups', 'me'] as const;
export type NativeTab = typeof nativeTabs[number];
type Snapshot = { selected: NativeTab; visited: readonly NativeTab[] };
const initial: Snapshot = { selected: 'chats', visited: ['chats'] };
let snapshot = initial;
const listeners = new Set<() => void>();
let hostCount = 0;

export function isNativeTab(value: unknown): value is NativeTab {
  return typeof value === 'string' && (nativeTabs as readonly string[]).includes(value);
}
export function attachNativeTabShell() {
  hostCount++;
  return () => { hostCount = Math.max(0, hostCount - 1); };
}
export function selectNativeTab(tab: NativeTab) {
  if (Platform.OS !== 'android' || !hostCount) {
    router.navigate(`/(tabs)/${tab}`);
    return;
  }
  if (snapshot.selected === tab) return;
  snapshot = { selected: tab, visited: snapshot.visited.includes(tab) ? snapshot.visited : [...snapshot.visited, tab] };
  listeners.forEach(listener => listener());
}
export function useNativeTabNavigation() {
  return useSyncExternalStore(
    listener => { listeners.add(listener); return () => { listeners.delete(listener); }; },
    () => snapshot,
    () => initial,
  );
}
