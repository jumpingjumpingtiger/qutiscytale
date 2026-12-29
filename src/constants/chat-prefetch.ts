/**
 * First-paint message count — about one screen + small buffer (Telegram opens
 * a recent tip window, not full history). Mounting 30–50 full bubbles blew
 * list-layout (~500ms). Older rows load via onStartReached pagination.
 * Row geometry should come from `layout_meta` / file `w`×`h` so this window
 * can paint without waiting for image decode.
 */
export const CHAT_OPEN_WINDOW = 12;

/** Opportunistic helper cap; the Chats screen uses the serial queue below. */
export const CHAT_WARM_BATCH_MAX = 2;

/** Start warming the visible Chats rows as soon as the first list frame has settled. */
export const CHAT_WARM_DEFER_MS = 50;

/** Yield between per-conversation SQLite reads so background warming stays low priority. */
export const CHAT_WARM_STEP_MS = 80;

/**
 * Local SQLite page size when scrolling toward older history (`onStartReached`).
 * Telegram-class clients pull ~1–2 viewports per page (not hundreds) so prepend
 * stays smooth; larger dumps hitch / jump on MI11/Pixel. Seed row heights from
 * `layout_meta` before committing the page into the list.
 */
export const CHAT_PAGE_SIZE = 24;

/** Extra headroom above unread count so the first-unread anchor is always inside the initial window. */
export const CHAT_UNREAD_WINDOW_BUFFER = 10;

/**
 * Approx rows that fill one chat pane above the composer (matches ~estimatedItemSize 88).
 * Used to decide unread open scroll: park at separator vs fill old+new.
 */
export const CHAT_VIEWPORT_ROWS = 8;
