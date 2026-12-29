import type { QrPayload } from '@/types/models';

/** Android CameraX passes only payloads already validated by NativeQrPayloadParser. */
export function parsePayload(_raw: string): QrPayload | null {
  return null;
}
