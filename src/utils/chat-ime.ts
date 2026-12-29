/**
 * Chat IME coordination — a single channel: "bring the composer back into
 * focus" (after Reply / quote taps that happen on a bubble).
 *
 * The chat shell owns keyboard geometry (ADJUST_NOTHING + UI-thread
 * translateY driven by react-native-keyboard-controller); nothing else may
 * publish keyboard height or "suppress/hold/freeze" state. Earlier channels
 * for those existed here with no live producers and were removed.
 */

let composerFocus: (() => void) | null = null;

export function registerChatComposerFocus(handler: (() => void) | null): void {
  composerFocus = handler;
}

/** After Reply / quote: bring IME back with the quote bar above the input. */
export function requestChatComposerFocus(): void {
  composerFocus?.();
}
