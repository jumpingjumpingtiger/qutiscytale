let meScanTapAt: number | null = null;

/** Temporary diagnostics for Me → Scan freezes. Filter logcat by MeScanTrace. */
export function traceMeScan(event: string, details?: Record<string, unknown>) {
  const now = Date.now();
  console.info(
    '[MeScanTrace]',
    JSON.stringify({
      event,
      at: now,
      elapsedFromTapMs: meScanTapAt == null ? null : now - meScanTapAt,
      ...details,
    })
  );
}

export function markMeScanTap() {
  meScanTapAt = Date.now();
  traceMeScan('tap');
}
