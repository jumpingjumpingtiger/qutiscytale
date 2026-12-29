/**
 * Single JSON field on messages (and mirrored into file descriptors for w/ih)
 * so open/layout can size rows before pixels / full text measure land.
 *
 * Telegram-style: layout geometry travels with (or is cached beside) the
 * message; media fills the reserved frame later.
 */

export type ChatLayoutMeta = {
  v: 1;
  /** Measured chat-row height on this device (px). */
  h?: number;
  /** Intrinsic media width (image/video), portable across peers. */
  w?: number;
  /** Intrinsic media height (image/video). Named `ih` so it never clashes with row `h`. */
  ih?: number;
  /** `chatRowLayoutSig` when `h` was written — ignore stale h if content changed. */
  sig?: string;
};

export function parseLayoutMeta(raw: string | null | undefined): ChatLayoutMeta | null {
  if (!raw) return null;
  try {
    const parsed = JSON.parse(raw) as ChatLayoutMeta;
    if (parsed?.v !== 1) return null;
    return parsed;
  } catch {
    return null;
  }
}

export function serializeLayoutMeta(meta: ChatLayoutMeta): string {
  return JSON.stringify(meta);
}

export function mergeLayoutMeta(
  prev: ChatLayoutMeta | null | undefined,
  patch: Partial<Omit<ChatLayoutMeta, 'v'>>
): ChatLayoutMeta {
  return { v: 1, ...(prev ?? {}), ...patch };
}

/** Bubble image width used by chat-file-bubble (half screen, capped). */
export function chatImageBubbleWidth(screenW: number): number {
  return Math.min(Math.round(screenW * 0.5), 280);
}

/** Rough row height from intrinsic image size — good enough for first layout. */
export function estimateImageRowHeight(screenW: number, w: number, ih: number): number {
  if (!(w > 0 && ih > 0)) return 88;
  const bubbleW = chatImageBubbleWidth(screenW);
  const aspect = w / ih;
  let height = Math.round(bubbleW / aspect);
  const maxImageH = Math.round(screenW * 0.72);
  if (height > maxImageH) height = maxImageH;
  if (height < 72) height = 72;
  // bubble + padding + meta line under outgoing images (~36)
  return height + 36;
}

export function estimateFileCardRowHeight(): number {
  return 96;
}
