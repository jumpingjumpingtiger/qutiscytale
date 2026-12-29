import { LanTransportNative } from 'lan-transport';

/**
 * Diagnostic logging for real-device troubleshooting.
 *
 * Release/preview builds strip JS `console.*`, so `adb logcat` never shows
 * app-level logs. `diag()` routes an opt-in line to the native side which
 * emits it under the logcat tag `LLCHAT_DIAG`. Capture with:
 *
 *   adb logcat -s LLCHAT_DIAG:I
 *
 * PRIVACY: never pass plaintext message bodies or key material. Log only
 * identifiers (prefix with `.slice(0, 8)`), booleans, counts, statuses.
 */
let enabled = true;
/** Per-row render / layout spam — off by default (enable for UI jitter triage). */
let verboseRenderDiag = false;

export function setDiagEnabled(value: boolean): void {
  enabled = value;
}

export function setDiagVerboseRender(value: boolean): void {
  verboseRenderDiag = value;
}

export function isDiagEnabled(): boolean {
  return enabled;
}

export function isDiagVerboseRender(): boolean {
  return verboseRenderDiag;
}

function fmt(extra?: Record<string, unknown>): string {
  if (!extra) return '';
  try {
    const parts: string[] = [];
    for (const [k, v] of Object.entries(extra)) {
      parts.push(`${k}=${typeof v === 'object' ? JSON.stringify(v) : String(v)}`);
    }
    return parts.length ? ` ${parts.join(' ')}` : '';
  } catch {
    return '';
  }
}

/** Emit a diagnostic line to logcat tag LLCHAT_DIAG (no-op when disabled). */
export function diag(scope: string, message: string, extra?: Record<string, unknown>): void {
  if (!enabled) return;
  const line = `${message}${fmt(extra)}`;
  try {
    LanTransportNative?.diagLog?.(scope, line);
  } catch {
    // best-effort; never throw from a log call
  }
}

/** High-volume UI layout logs — skipped unless verbose render diag is on. */
export function diagVerbose(scope: string, message: string, extra?: Record<string, unknown>): void {
  if (!enabled || !verboseRenderDiag) return;
  const line = `${message}${fmt(extra)}`;
  try {
    LanTransportNative?.diagLog?.(scope, line);
  } catch {
    // best-effort
  }
  if (__DEV__) {
    // eslint-disable-next-line no-console
    console.log(`[LLCHAT_DIAG][${scope}] ${line}`);
  }
}

/** Short id for logs: first 8 hex chars. */
export function shortId(id: string | null | undefined): string {
  return id ? id.slice(0, 8) : '∅';
}
