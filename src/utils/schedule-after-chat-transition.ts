import { CHAT_TRANSITION_FALLBACK_MS } from '@/constants/chat-navigation';

/** Structural subset of the navigation object (expo-router useNavigation()). */
type ChatNavigation = {
  addListener(type: never, callback: never): () => void;
};

/**
 * Run after the chat push slide finishes so heavy work (LegendList mount,
 * SQLite reconcile) never lands inside the transition. `transitionEnd` is the
 * primary signal; the timeout is a safety net sized past the Android slide.
 * Guaranteed once.
 */
export function scheduleAfterChatTransition(
  navigation: ChatNavigation,
  task: () => void
): () => void {
  let finished = false;
  const fire = () => {
    if (finished) return;
    finished = true;
    task();
  };
  const unsub = navigation.addListener('transitionEnd' as never, ((e: {
    data?: { closing?: boolean };
  }) => {
    if (e?.data?.closing) return;
    fire();
  }) as never);
  const fallback = setTimeout(fire, CHAT_TRANSITION_FALLBACK_MS);
  return () => {
    finished = true;
    unsub();
    clearTimeout(fallback);
  };
}
