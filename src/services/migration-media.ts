import { Directory, File, Paths } from 'expo-file-system';
import { Platform } from 'react-native';
import { LanTransportNative } from 'lan-transport';

import { lanTransport } from '@/services/lan-transport';
import { hashFileContents, verifyFileContents } from '@/services/file-integrity';
import type { FileAnnouncement, FileTransfer } from '@/types/models';
import { randomHex } from '@/utils/crypto';
import { createFileId } from '@/utils/ids';

const MEDIA_TICKET_TTL_MS = 60 * 60 * 1000;
const verifiedMigrationMediaMaps = new WeakSet<Map<string, string>>();

export type MigrationMediaSourceEntry = {
  target: MigrationMediaTicket['target'];
  targetFileId: string;
  localUri: string;
  fileName: string;
  fileSize: number;
  fileHash: string;
};

export type MigrationMediaTicket = {
  target: 'chat' | 'shared' | 'plaza';
  targetFileId: string;
  fileId: string;
  fileTicket: string;
  fileName: string;
  fileSize: number;
  fileHash: string;
  contentKey: string;
  expiredAt: number;
};

/** Publish each locally available attachment under an ephemeral migration-only ticket. */
export async function announceMigrationMedia(params: {
  fileTransfers: FileTransfer[];
  files: FileAnnouncement[];
  plazaFiles?: { targetFileId: string; localUri: string; fileName: string; fileSize: number; fileHash: string }[];
}): Promise<MigrationMediaTicket[]> {
  const entries: {
    target: MigrationMediaTicket['target'];
    targetFileId: string;
    localUri: string;
    fileName: string;
    fileSize: number;
    fileHash: string;
  }[] = [];

  for (const row of params.fileTransfers) {
    if (row.status === 'completed' && !row.localUri) {
      throw new Error(`Completed chat attachment is missing: ${row.fileName}`);
    }
    if (!row.localUri || row.status !== 'completed') continue;
    entries.push({ target: 'chat', targetFileId: row.fileId, localUri: row.localUri,
      fileName: row.fileName, fileSize: row.fileSize, fileHash: row.fileHash });
  }
  for (const row of params.files) {
    if (row.status === 'completed' && !row.localUri) {
      throw new Error(`Completed shared file is missing: ${row.fileName}`);
    }
    if (!row.localUri) continue;
    entries.push({ target: 'shared', targetFileId: row.fileId, localUri: row.localUri,
      fileName: row.fileName, fileSize: row.fileSize, fileHash: row.fileHash });
  }

  for (const row of params.plazaFiles ?? []) entries.push({ target: 'plaza', ...row });
  return announceMigrationMediaEntries(entries);
}

/** Publish native-prepared media rows without bringing the migration bundle into JS. */
export async function announceMigrationMediaEntries(entries: MigrationMediaSourceEntry[]): Promise<MigrationMediaTicket[]> {
  const tickets: MigrationMediaTicket[] = [];
  for (const entry of entries) {
    const file = new File(entry.localUri);
    await verifyFileContents(file, entry.fileSize, entry.fileHash);
    const ticket: MigrationMediaTicket = {
      target: entry.target,
      targetFileId: entry.targetFileId,
      fileId: await createFileId(),
      fileTicket: await randomHex(16),
      fileName: entry.fileName,
      fileSize: entry.fileSize,
      fileHash: entry.fileHash.toLowerCase(),
      contentKey: await randomHex(32),
      expiredAt: Date.now() + MEDIA_TICKET_TTL_MS,
    };
    await lanTransport.announceFile({
      fileId: ticket.fileId,
      fileTicket: ticket.fileTicket,
      localUri: file.uri,
      fileName: ticket.fileName,
      fileSize: ticket.fileSize,
      fileHash: ticket.fileHash,
      expiredAt: ticket.expiredAt,
      contentKey: ticket.contentKey,
    });
    tickets.push(ticket);
  }
  return tickets;
}

/** Pull and independently verify bytes before importing any database rows. */
export async function pullMigrationMedia(params: {
  sessionId: string;
  plaintextBundleUri?: string;
  tickets: MigrationMediaTicket[];
  host: string;
  quicPort: number;
  quicCertFp: string;
  peerIdentityId: string;
  onProgress?: (done: number, total: number) => void;
}): Promise<Map<string, string>> {
  if (Platform.OS === 'android') {
    if (!LanTransportNative?.pullMigrationMediaFromNativeFile) {
      throw new Error('Android native migration media transfer is unavailable.');
    }
    if (!params.plaintextBundleUri) {
      throw new Error('Android native migration bundle file is unavailable.');
    }
    const subscription = LanTransportNative.addListener('onMigrationMediaProgress', (event) => {
      if (event.sessionId === params.sessionId) params.onProgress?.(event.done, event.total);
    });
    try {
      const raw = await LanTransportNative.pullMigrationMediaFromNativeFile(
        params.plaintextBundleUri,
        params.sessionId,
        params.host,
        params.quicPort,
        params.peerIdentityId,
        params.quicCertFp,
      );
      const results = JSON.parse(raw) as Array<{ target: string; targetFileId: string; localUri: string }>;
      const localUris = new Map(results.map((row) => [`${row.target}:${row.targetFileId}`, row.localUri]));
      verifiedMigrationMediaMaps.add(localUris);
      return localUris;
    } finally {
      subscription.remove();
    }
  }
  const dir = new Directory(Paths.document, 'LanLocalChat', 'migrated');
  dir.create({ intermediates: true, idempotent: true });
  const localUris = new Map<string, string>();
  for (const [index, ticket] of params.tickets.entries()) {
    if (ticket.expiredAt < Date.now()) throw new Error('Migration media ticket expired');
    const safeName = ticket.fileName.replace(/[^\w.\-]+/g, '_').slice(0, 80) || 'file.bin';
    const dest = new File(dir, `${params.sessionId}-${ticket.targetFileId}-${safeName}`);
    // Media pulls use short-lived QUIC connections. Only retry transport
    // failures; a completed file with the wrong hash is an integrity failure.
    for (let attempt = 1; attempt <= 3; attempt += 1) {
      try {
        const result = await lanTransport.pullFile({
          fileId: ticket.fileId,
          fileTicket: ticket.fileTicket,
          host: params.host,
          port: params.quicPort,
          peerIdentityId: params.peerIdentityId,
          destinationUri: dest.uri,
          contentKey: ticket.contentKey,
          quicCertFp: params.quicCertFp,
        });
        const local = new File(result.localUri || dest.uri);
        await verifyFileContents(local, ticket.fileSize, ticket.fileHash);
        localUris.set(`${ticket.target}:${ticket.targetFileId}`, local.uri);
        break;
      } catch (error) {
        try { if (dest.exists) dest.delete(); } catch { /* best effort */ }
        const reason = error instanceof Error ? error.message : String(error);
        const transient = /connection closed|truncated file stream|timed out|timeout|reset|broken pipe/i.test(reason);
        if (!transient || attempt === 3) throw error;
        await new Promise((resolve) => setTimeout(resolve, attempt * 400));
      }
    }
    params.onProgress?.(index + 1, params.tickets.length);
  }
  verifiedMigrationMediaMaps.add(localUris);
  return localUris;
}

export async function verifyMigratedMedia(
  tickets: MigrationMediaTicket[],
  localUris: Map<string, string>
): Promise<void> {
  if (verifiedMigrationMediaMaps.has(localUris)) return;
  for (const ticket of tickets) {
    const uri = localUris.get(`${ticket.target}:${ticket.targetFileId}`);
    if (!uri) throw new Error(`Migration media missing: ${ticket.fileName}`);
    const file = new File(uri);
    if ((await hashFileContents(file)) !== ticket.fileHash || file.size !== ticket.fileSize) {
      throw new Error(`Migration media mismatch: ${ticket.fileName}`);
    }
  }
}
