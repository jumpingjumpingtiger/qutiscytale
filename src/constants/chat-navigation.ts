import { nativeChatTransition, nativePushTransition } from '@/constants/screen-transitions';

export const CHAT_OPEN_BUDGET_MS = 120;
export const CHAT_COLD_PREPARE_TIMEOUT_MS = 1_350;

/** Shell (route chrome + static tail) must land within this after tap. */
export const CHAT_SHELL_BUDGET_MS = 50;

export const CHAT_TRANSITION_FALLBACK_MS = 650;

export const chatThreadScreenOptions = { ...nativeChatTransition };

/** Shared fallback transition for Chat route surfaces not using the route host. */
export const chatThreadPreparedTransition = {
  ...nativeChatTransition,
};

/** Shared two-card transition for Chat and ordinary detail routes. */
export const chatPushScreenOptions = { ...nativePushTransition };
