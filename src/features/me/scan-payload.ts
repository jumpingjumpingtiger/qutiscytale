import type { QrPayload } from '@/types/models';

/** Non-mobile fallback; supported mobile platforms supply their own parser. */
export function parsePayload(_raw: string): QrPayload | null {
  return null;
}
