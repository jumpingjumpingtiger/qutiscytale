/** Mask a string with asterisks while preserving visible length hint. */
export function maskSensitive(value: string | null | undefined, masked: boolean): string {
  if (!value) return '—';
  if (!masked) return value;
  const len = Math.min(Math.max(value.length, 6), 20);
  return '*'.repeat(len);
}
