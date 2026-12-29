import { Platform } from 'react-native';
import {
  cancelAnimation,
  Easing,
  makeMutable,
  withTiming,
  type SharedValue,
} from 'react-native-reanimated';

/**
 * Former Reanimated tele push helpers.
 * Disabled — Android chat uses native `ios_from_right` parallax (agent.67).
 * Kept so old imports do not break; no-ops at runtime.
 */

export const CHAT_TELE_PUSH_MS = 160;
export const CHAT_TELE_POP_MS = 140;
export const CHAT_TELE_PUSH_OFFSET_DP = 48;
export const CHAT_TELE_LIST_SCALE = 0.97;
export const CHAT_TELE_LIST_SHIFT_DP = 4;

export const chatPushProgress: SharedValue<number> = makeMutable(0);

export function isChatTelePushEnabled(): boolean {
  return false;
}

export function runChatPushOpen(): void {
  // no-op
}

export function runChatPushClose(): void {
  // no-op
}

export function resetChatPushProgress(): void {
  cancelAnimation(chatPushProgress);
  chatPushProgress.value = 0;
}

// Silence unused when tree-shaken poorly.
void Platform;
void Easing;
void withTiming;
