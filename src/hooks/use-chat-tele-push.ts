import { useEffect, useMemo } from 'react';
import {
  useAnimatedStyle,
  useReducedMotion,
  type AnimatedStyle,
} from 'react-native-reanimated';
import type { StyleProp, ViewStyle } from 'react-native';

import {
  CHAT_TELE_POP_MS,
  CHAT_TELE_PUSH_OFFSET_DP,
  chatPushProgress,
  isChatTelePushEnabled,
  resetChatPushProgress,
  runChatPushClose,
} from '@/utils/chat-push-transition';

type NavLite = {
  addListener(event: never, cb: never): () => void;
};

/** Chat body: 48dp → 0 as push progress goes 0 → 1. */
export function useChatTeleEnterStyle(): StyleProp<AnimatedStyle<ViewStyle>> {
  const reduceMotion = useReducedMotion();
  // Capture on JS thread — never call non-worklet helpers inside useAnimatedStyle
  // (crash: "Object is not a function" on UI runtime / Mi11).
  const enabled = useMemo(() => isChatTelePushEnabled(), []);
  return useAnimatedStyle(() => {
    if (!enabled || reduceMotion) {
      return { opacity: 1, transform: [{ translateX: 0 }] };
    }
    const p = chatPushProgress.value;
    return {
      // Native stack already fades the screen; keep content fully opaque so the
      // bubble thread does not double-fade into muddiness.
      opacity: 1,
      transform: [{ translateX: (1 - p) * CHAT_TELE_PUSH_OFFSET_DP }],
    };
  }, [enabled, reduceMotion]);
}

/** Chats list underlay: no scale/shift (agent.65 §1 — shrink felt wrong on Mi11). */
export function useChatTeleListStyle(): StyleProp<AnimatedStyle<ViewStyle>> {
  return useAnimatedStyle(() => {
    return { transform: [{ scale: 1 }, { translateX: 0 }] };
  }, []);
}

/**
 * Sync list underlay close when leaving chat. Does not preventDefault —
 * native fade still owns the pop; we only drive SharedValue progress.
 */
export function useChatTelePushLifecycle(navigation: NavLite): void {
  useEffect(() => {
    if (!isChatTelePushEnabled()) return;
    const unsub = navigation.addListener('beforeRemove' as never, (() => {
      runChatPushClose();
    }) as never);
    return unsub;
  }, [navigation]);
}

/** When Chats regains focus, finish resetting list underlay after pop. */
export function useChatTeleListFocusReset(isFocused: boolean): void {
  useEffect(() => {
    if (!isChatTelePushEnabled() || !isFocused) return;
    const timer = setTimeout(() => {
      if (chatPushProgress.value > 0.01) {
        resetChatPushProgress();
      }
    }, CHAT_TELE_POP_MS + 48);
    return () => clearTimeout(timer);
  }, [isFocused]);
}
