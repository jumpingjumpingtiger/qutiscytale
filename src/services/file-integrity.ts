import { sha256 } from '@noble/hashes/sha2.js';
import { bytesToHex } from '@noble/hashes/utils.js';
import type { File } from 'expo-file-system';

/** Hash the bytes, not the file name/URI. Keep large files out of the JS heap. */
export async function hashFileContents(file: Pick<File, 'readableStream'>): Promise<string> {
  const digest = sha256.create();
  const reader = file.readableStream().getReader();
  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      if (value?.length) digest.update(value);
    }
    return bytesToHex(digest.digest());
  } finally {
    reader.releaseLock();
  }
}

export async function verifyFileContents(
  file: Pick<File, 'exists' | 'size' | 'readableStream'>,
  expectedSize: number,
  expectedSha256: string
): Promise<void> {
  if (!Number.isSafeInteger(expectedSize) || expectedSize < 0 ||
      !file.exists || file.size !== expectedSize) {
    throw new Error('File size mismatch');
  }
  if (!/^[a-f0-9]{64}$/i.test(expectedSha256) ||
      (await hashFileContents(file)) !== expectedSha256.toLowerCase()) {
    throw new Error('File SHA-256 mismatch');
  }
}
