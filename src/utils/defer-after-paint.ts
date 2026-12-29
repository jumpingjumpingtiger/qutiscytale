import { diag } from '@/utils/diag';

type IdleHandle = { cancel: () => void };

type IdleGlobal = typeof globalThis & {
  requestIdleCallback?: (cb: () => void, opts?: { timeout?: number }) => number;
  cancelIdleCallback?: (id: number) => void;
};

/**
 * Run after the current frame / when the JS thread is idle.
 * Replaces deprecated InteractionManager.runAfterInteractions.
 */
export function deferAfterPaint(task: () => void, label?: string): IdleHandle {
  let cancelled = false;
  const t0 = Date.now();
  const run = () => {
    if (cancelled) return;
    if (label) {
      diag('open', 'after-idle', { label, waitMs: Date.now() - t0 });
    }
    task();
  };

  const g = globalThis as IdleGlobal;
  if (typeof g.requestIdleCallback === 'function') {
    const id = g.requestIdleCallback(run, { timeout: 480 });
    return {
      cancel: () => {
        cancelled = true;
        g.cancelIdleCallback?.(id);
      },
    };
  }

  // Fallback: next paint, then a macrotask (RN without idle callback).
  let timeoutId: ReturnType<typeof setTimeout> | null = null;
  const rafId = requestAnimationFrame(() => {
    timeoutId = setTimeout(run, 0);
  });
  return {
    cancel: () => {
      cancelled = true;
      cancelAnimationFrame(rafId);
      if (timeoutId != null) clearTimeout(timeoutId);
    },
  };
}
