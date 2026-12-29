import { useCallback } from 'react';
import type { LayoutChangeEvent } from 'react-native';

import { diagVerbose, isDiagVerboseRender, shortId } from '@/utils/diag';

/** Last logged list content height. */
let lastListContentH = -1;
/** Last logged composer wrap height. */
let lastComposerH = -1;

export function logListContentSize(width: number, height: number): void {
  if (!isDiagVerboseRender()) return;
  const h = Math.round(height);
  const w = Math.round(width);
  const dh = lastListContentH >= 0 ? h - lastListContentH : undefined;
  lastListContentH = h;
  diagVerbose('msg-render', 'list', {
    w,
    h,
    ...(dh !== undefined ? { dh } : {}),
  });
}

export function logComposerWrapLayout(
  height: number,
  extra?: { kbOpen?: boolean; padBottom?: number; spacer?: number; lift?: string }
): void {
  if (!isDiagVerboseRender()) return;
  const h = Math.round(height);
  const dh = lastComposerH >= 0 ? h - lastComposerH : undefined;
  lastComposerH = h;
  diagVerbose('msg-render', 'composer', {
    h,
    ...(dh !== undefined ? { dh } : {}),
    ...extra,
  });
}

/**
 * Optional row layout tracing (onLayout only — no per-render useEffect).
 * Off by default; enable with setDiagVerboseRender(true).
 */
export function useMessageRowRenderDiag(messageId: string) {
  return useCallback(
    (e: LayoutChangeEvent) => {
      if (!isDiagVerboseRender()) return;
      diagVerbose('msg-render', 'row', {
        msg: shortId(messageId),
        h: Math.round(e.nativeEvent.layout.height),
      });
    },
    [messageId]
  );
}
