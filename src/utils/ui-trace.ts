/**
 * UI render trajectory for AI / adb triage (__DEV__ / non-production).
 *
 * Zero business-component invasion: patch React at process start, then every
 * composite (and optionally host) element *creation* is recorded.
 * Types are never wrapped (navigator Screen identity must stay intact).
 *
 *   adb logcat -s LLCHAT_DIAG:I | rg 'ui-trace'
 *   Metro: filter `[ui-trace]`
 */

export type UiTraceEvent = {
  t: number;
  seq: number;
  name: string;
  kind: 'host' | 'composite' | 'memo' | 'forwardRef' | 'unknown';
  op: 'render' | 'element';
  session?: string;
};

export type UiTraceDump = {
  sessionId: string | null;
  sessionReason: string | null;
  startedAt: number | null;
  endedAt: number;
  eventCount: number;
  dropped: number;
  /** Top render counts in this session — compact for AI. */
  byName: Array<{ name: string; count: number; kind: string }>;
  /** Tail of the ring buffer (recent trajectory). */
  recent: UiTraceEvent[];
};

const MAX_EVENTS = 8_000;
/** Metro sample only during an open session (idle must stay quiet). */
const METRO_LOG_EVERY = 120;

let installed = false;
/** Patch is installed; recording only runs while a session is active. */
let includeHosts = true;
let seq = 0;
let dropped = 0;
let sessionId: string | null = null;
let sessionReason: string | null = null;
let sessionStartedAt: number | null = null;
const ring: UiTraceEvent[] = [];
const counts = new Map<string, { count: number; kind: string }>();

function now(): number {
  return Date.now();
}

function isSessionActive(): boolean {
  return sessionId != null && sessionStartedAt != null;
}

function push(ev: Omit<UiTraceEvent, 't' | 'seq' | 'session'>): void {
  // Idle / between sessions: patch stays installed but must not spam Metro.
  if (!isSessionActive()) return;
  seq += 1;
  const full: UiTraceEvent = {
    ...ev,
    t: now(),
    seq,
    session: sessionId ?? undefined,
  };
  ring.push(full);
  if (ring.length > MAX_EVENTS) {
    ring.shift();
    dropped += 1;
  }
  const key = ev.name;
  const prev = counts.get(key);
  if (prev) prev.count += 1;
  else counts.set(key, { count: 1, kind: ev.kind });

  if (seq % METRO_LOG_EVERY === 0 && typeof __DEV__ !== 'undefined' && __DEV__) {
    // eslint-disable-next-line no-console
    console.log(
      `[ui-trace] #${seq} +${full.t - sessionStartedAt!}ms ${ev.op} ${ev.kind}:${ev.name}`
    );
  }
}

export function isUiTraceEnabled(): boolean {
  return isSessionActive();
}

export function setUiTraceEnabled(value: boolean): void {
  if (!value) {
    sessionId = null;
    sessionReason = null;
    sessionStartedAt = null;
  }
}

export function setUiTraceIncludeHosts(value: boolean): void {
  includeHosts = value;
}

export function beginUiTraceSession(reason: string): string {
  const id = `${reason}-${now().toString(36)}`;
  sessionId = id;
  sessionReason = reason;
  sessionStartedAt = now();
  ring.length = 0;
  counts.clear();
  dropped = 0;
  seq = 0;
  if (__DEV__) {
    // eslint-disable-next-line no-console
    console.log(`[ui-trace] session-start ${id} reason=${reason}`);
  }
  try {
    // lazy — avoid circular import at module top
    const { diag } = require('@/utils/diag') as typeof import('@/utils/diag');
    diag('ui-trace', 'session-start', { id: id.slice(0, 16), reason });
  } catch {
    // ignore
  }
  return id;
}

export function endUiTraceSession(reason = 'end'): UiTraceDump {
  const dump = getUiTraceDump();
  if (__DEV__) {
    // eslint-disable-next-line no-console
    console.log(`[ui-trace] session-end ${reason}`, {
      events: dump.eventCount,
      dropped: dump.dropped,
      top: dump.byName.slice(0, 20),
    });
  }
  try {
    const { diag } = require('@/utils/diag') as typeof import('@/utils/diag');
    diag('ui-trace', 'session-end', {
      reason,
      events: dump.eventCount,
      dropped: dump.dropped,
      top: dump.byName.slice(0, 12),
    });
  } catch {
    // ignore
  }
  sessionId = null;
  sessionReason = null;
  sessionStartedAt = null;
  return dump;
}

export function getUiTraceDump(): UiTraceDump {
  const byName = [...counts.entries()]
    .map(([name, v]) => ({ name, count: v.count, kind: v.kind }))
    .sort((a, b) => b.count - a.count);
  return {
    sessionId,
    sessionReason,
    startedAt: sessionStartedAt,
    endedAt: now(),
    eventCount: seq,
    dropped,
    byName,
    recent: ring.slice(-400),
  };
}

export function recordUiTrace(
  name: string,
  kind: UiTraceEvent['kind'],
  op: UiTraceEvent['op'] = 'render'
): void {
  if (!includeHosts && kind === 'host') return;
  push({ name, kind, op });
}

type AnyType = unknown;

function nameOf(type: AnyType): { name: string; kind: UiTraceEvent['kind'] } {
  if (typeof type === 'string') return { name: type, kind: 'host' };
  if (typeof type === 'function') {
    const fn = type as { displayName?: string; name?: string };
    return {
      name: fn.displayName || fn.name || 'Anonymous',
      kind: 'composite',
    };
  }
  if (type && typeof type === 'object') {
    const obj = type as {
      $$typeof?: symbol;
      displayName?: string;
      type?: AnyType;
      render?: AnyType;
    };
    const memoType = typeof Symbol !== 'undefined' ? Symbol.for('react.memo') : null;
    const fwdType = typeof Symbol !== 'undefined' ? Symbol.for('react.forward_ref') : null;
    if (memoType && obj.$$typeof === memoType) {
      const inner = nameOf(obj.type);
      return {
        name: obj.displayName || `Memo(${inner.name})`,
        kind: 'memo',
      };
    }
    if (fwdType && obj.$$typeof === fwdType) {
      const inner = nameOf(obj.render);
      return {
        name: obj.displayName || `ForwardRef(${inner.name})`,
        kind: 'forwardRef',
      };
    }
    if (obj.displayName) return { name: obj.displayName, kind: 'unknown' };
  }
  return { name: 'Unknown', kind: 'unknown' };
}

/**
 * Record only — never replace `type`.
 * Wrapping breaks React Navigation / Expo Router identity checks
 * (e.g. Screen must be === Screen).
 */
function noteElement(type: AnyType): void {
  if (typeof type === 'string') {
    if (includeHosts) recordUiTrace(type, 'host', 'element');
    return;
  }
  const meta = nameOf(type);
  recordUiTrace(meta.name, meta.kind, 'element');
}

function patchCreateElement(React: typeof import('react')): void {
  const original = React.createElement.bind(React);
  (React as { createElement: typeof React.createElement }).createElement = ((
    type: AnyType,
    props: unknown,
    ...children: unknown[]
  ) => {
    if (isSessionActive()) noteElement(type);
    return original(type as never, props as never, ...(children as never[]));
  }) as typeof React.createElement;
}

function patchJsxRuntime(mod: {
  jsx?: (...args: unknown[]) => unknown;
  jsxs?: (...args: unknown[]) => unknown;
  jsxDEV?: (...args: unknown[]) => unknown;
}): void {
  const patch = (key: 'jsx' | 'jsxs' | 'jsxDEV') => {
    const original = mod[key];
    if (typeof original !== 'function') return;
    mod[key] = ((type: AnyType, props: unknown, ...rest: unknown[]) => {
      if (isSessionActive()) noteElement(type);
      return original(type, props, ...rest);
    }) as typeof original;
  };
  patch('jsx');
  patch('jsxs');
  patch('jsxDEV');
}

/**
 * Install once. Safe to call multiple times. No-op outside __DEV__ unless forced.
 * Does not start a session — recording only runs between begin/end (chat open).
 */
export function installUiTrace(opts?: {
  force?: boolean;
  includeHosts?: boolean;
  autoSession?: boolean;
}): void {
  if (installed) return;
  const force = opts?.force === true;
  if (!force && typeof __DEV__ !== 'undefined' && !__DEV__) return;

  installed = true;
  if (opts?.includeHosts != null) includeHosts = opts.includeHosts;

  try {
    // eslint-disable-next-line @typescript-eslint/no-require-imports
    const React = require('react') as typeof import('react');
    patchCreateElement(React);
  } catch (e) {
    if (__DEV__) {
      // eslint-disable-next-line no-console
      console.warn('[ui-trace] failed to patch React.createElement', e);
    }
  }

  try {
    // eslint-disable-next-line @typescript-eslint/no-require-imports
    const runtime = require('react/jsx-runtime') as {
      jsx?: (...args: unknown[]) => unknown;
      jsxs?: (...args: unknown[]) => unknown;
    };
    patchJsxRuntime(runtime);
  } catch {
    // ignore
  }

  try {
    // eslint-disable-next-line @typescript-eslint/no-require-imports
    const devRuntime = require('react/jsx-dev-runtime') as {
      jsx?: (...args: unknown[]) => unknown;
      jsxs?: (...args: unknown[]) => unknown;
      jsxDEV?: (...args: unknown[]) => unknown;
    };
    patchJsxRuntime(devRuntime);
  } catch {
    // ignore
  }

  // Boot auto-session floods Metro (discovery / timers re-render forever).
  // Only record while chat-open (beginChatOpenPerf → finishChatOpenPerf).
  if (opts?.autoSession === true) {
    beginUiTraceSession('boot');
  }

  if (__DEV__) {
    // eslint-disable-next-line no-console
    console.log(
      `[ui-trace] installed includeHosts=${includeHosts} (record only during open session)`
    );
  }
}
