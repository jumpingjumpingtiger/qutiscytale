import { CHAT_OPEN_BUDGET_MS, CHAT_SHELL_BUDGET_MS } from '@/constants/chat-navigation';
import { diag, shortId } from '@/utils/diag';
import { beginUiTraceSession, endUiTraceSession } from '@/utils/ui-trace';

type OpenKind = 'p2p' | 'group';

type Trace = {
  traceId: string;
  targetId: string;
  kind: OpenKind;
  t0: number;
  marks: Record<string, number>;
};

let active: Trace | null = null;
let traceSequence = 0;
let databaseReadyAt: number | null = null;

function monotonicNow(): number {
  return globalThis.performance?.now?.() ?? Date.now();
}

/** Called after SQLiteProvider has opened the DB and completed its onInit work. */
export function markChatDatabaseReady(initMs: number): void {
  databaseReadyAt = monotonicNow();
  diag('chat/open-perf', 'db-provider-ready', { initMs: Math.round(initMs) });
}

function emit(phase: string, ms: number, extra?: Record<string, unknown>): void {
  if (!active) return;
  const payload = {
    ms: Math.round(ms),
    trace: active.traceId,
    target: active.targetId,
    kind: active.kind,
    ...extra,
  };
  diag('chat/open-perf', phase, payload);
  if (__DEV__) {
    // eslint-disable-next-line no-console
    console.log(`[chat/open-perf] ${phase} +${ms}ms`, payload);
  }
}

/** Finger-down on a chats row — starts a new open trace. */
export function beginChatOpenPerf(targetId: string, kind: OpenKind): void {
  traceSequence += 1;
  const t0 = monotonicNow();
  active = {
    traceId: `${Math.trunc(Date.now())}-${traceSequence}`,
    targetId: shortId(targetId),
    kind,
    t0,
    marks: {},
  };
  beginUiTraceSession(`open-${kind}-${shortId(targetId)}`);
  emit('tap', 0, {
    full: shortId(targetId),
    dbReadyAgeMs: databaseReadyAt == null ? 'unknown' : Math.round(t0 - databaseReadyAt),
  });
}

/** Milestone relative to tap (first mark per phase wins). */
export function markChatOpenPerf(phase: string, extra?: Record<string, unknown>): void {
  if (!active) return;
  if (active.marks[phase] != null) return;
  const ms = monotonicNow() - active.t0;
  active.marks[phase] = ms;
  emit(phase, ms, extra);
}

export function markChatOpenPerfIfActive(
  targetId: string | null | undefined,
  phase: string,
  extra?: Record<string, unknown>
): void {
  if (!active || !targetId) return;
  if (active.targetId !== shortId(targetId)) return;
  markChatOpenPerf(phase, extra);
}

/** Product milestone: chat window chrome is laid out (empty/skeleton OK). */
export function noteChatOpenShell(): void {
  if (!active) return;
  const shellMs =
    active.marks['shell-layout'] ?? active.marks['shell-paint'] ?? monotonicNow() - active.t0;
  const overBudget = shellMs > CHAT_SHELL_BUDGET_MS;
  diag('chat/open-perf', 'shell-summary', {
    shellMs,
    budgetMs: CHAT_SHELL_BUDGET_MS,
    overBudget,
    target: active.targetId,
    kind: active.kind,
    ...active.marks,
  });
  if (__DEV__) {
    // eslint-disable-next-line no-console
    console.log('[chat/open-perf] shell-summary', {
      shellMs,
      budgetMs: CHAT_SHELL_BUDGET_MS,
      overBudget,
      marks: active.marks,
    });
  }
}

/** Log timeline and clear. Prefer shell-summary for window latency; this is full settle. */
export function finishChatOpenPerf(reason = 'stable'): void {
  if (!active) return;
  const total = monotonicNow() - active.t0;
  const shellMs = active.marks['shell-layout'] ?? active.marks['shell-paint'];
  const overBudget = total > CHAT_OPEN_BUDGET_MS;
  diag('chat/open-perf', 'summary', {
    reason,
    total,
    shellMs,
    budgetMs: CHAT_OPEN_BUDGET_MS,
    overBudget,
    target: active.targetId,
    kind: active.kind,
    ...active.marks,
  });
  if (__DEV__) {
    // eslint-disable-next-line no-console
    console.log('[chat/open-perf] summary', {
      reason,
      total,
      shellMs,
      budgetMs: CHAT_OPEN_BUDGET_MS,
      overBudget,
      marks: active.marks,
    });
  }
  active = null;
  // Keep recording ~1.5s so mid-open second waves (composer pad / false
  // onStartReached / load-older) land in the dump, not only the first paint.
  const openMs = total;
  const dumpReason = reason;
  setTimeout(() => {
    const dump = endUiTraceSession(dumpReason);
    if (__DEV__) {
      // eslint-disable-next-line no-console
      console.log(
        '[ui-trace] dump',
        JSON.stringify({
          reason: dumpReason,
          openMs,
          eventCount: dump.eventCount,
          dropped: dump.dropped,
          byName: dump.byName.slice(0, 40),
          recent: dump.recent.slice(-80),
        })
      );
    }
  }, 1500);
}
