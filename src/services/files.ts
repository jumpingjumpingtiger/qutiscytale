import * as DocumentPicker from 'expo-document-picker';
import { Directory, Paths, File } from 'expo-file-system';
import type { SQLiteDatabase } from 'expo-sqlite';
import { Platform } from 'react-native';
import ChatThreadModule from 'chat-thread';

import { repo } from '@/db/repository';
import {
  deleteFileContentKey,
  loadFileContentKey,
  saveFileContentKey,
} from '@/db/secure-keys';
import { lanTransport } from '@/services/lan-transport';
import { ensureQuicPeerPinned } from '@/services/quic-session';
import { hashFileContents, verifyFileContents } from '@/services/file-integrity';
import type { FileAnnouncement, FileTicketPayload } from '@/types/models';
import { randomHex } from '@/utils/crypto';
import { createFileId } from '@/utils/ids';

const ONE_DAY_MS = 24 * 60 * 60 * 1000;

function requireFilesDatabase(db: SQLiteDatabase | null): SQLiteDatabase {
  if (!db) throw new Error('Legacy file storage is unavailable on this device.');
  return db;
}

export async function pickAndAnnounceFile(params: {
  db: SQLiteDatabase | null;
  senderIdentityId: string;
  conversationId?: string | null;
  groupId?: string | null;
}): Promise<FileAnnouncement | null> {
  if (Platform.OS === 'android') {
    if (!ChatThreadModule.pickAndAnnounceMeFileNative) {
      throw new Error('Native file picker and announcement are unavailable.');
    }
    const result = JSON.parse(
      await ChatThreadModule.pickAndAnnounceMeFileNative(params.senderIdentityId)
    ) as FileAnnouncement & { canceled?: boolean };
    return result.canceled ? null : result;
  }

  let asset: { uri: string; name: string; size?: number | null } | undefined;
  const result = await DocumentPicker.getDocumentAsync({
    copyToCacheDirectory: true,
    multiple: false,
  });
  if (result.canceled || !result.assets?.[0]) return null;
  asset = result.assets[0];
  if (!asset) return null;

  const db = requireFilesDatabase(params.db);
  const fileId = await createFileId();
  const fileTicket = await randomHex(16);
  const contentKey = await randomHex(32);
  const src = new File(asset.uri);
  const dir = new Directory(Paths.document, 'LanLocalChat', 'shared-files');
  dir.create({ intermediates: true, idempotent: true });
  const safeName = asset.name.replace(/[^\w.\-]+/g, '_').slice(0, 80) || 'file.bin';
  const durable = new File(dir, `${fileId}-${safeName}`);
  await src.copy(durable);
  const fileSize = durable.size;
  if (!durable.exists || fileSize == null || fileSize < 0 ||
      (asset.size != null && asset.size !== fileSize)) {
    throw new Error('Could not copy selected file to app storage');
  }
  const fileHash = await hashFileContents(durable);
  const now = Date.now();

  const announcement: FileAnnouncement = {
    fileId,
    fileName: asset.name,
    fileSize,
    fileHash,
    expiredAt: now + ONE_DAY_MS,
    senderIdentityId: params.senderIdentityId,
    fileTicket,
    localUri: durable.uri,
    conversationId: params.conversationId ?? null,
    groupId: params.groupId ?? null,
    status: 'announced',
    createdAt: now,
  };

  await repo.upsertFile(db, announcement);
  await saveFileContentKey(fileId, contentKey);

  if (lanTransport.isNativeAvailable() && announcement.localUri) {
    try {
      await lanTransport.announceFile({
        fileId: announcement.fileId,
        fileTicket: announcement.fileTicket,
        localUri: announcement.localUri,
        fileName: announcement.fileName,
        fileSize: announcement.fileSize,
        fileHash: announcement.fileHash,
        expiredAt: announcement.expiredAt,
        contentKey,
      });
    } catch {
      // Keep local announcement even if native publish fails.
    }
  }

  return announcement;
}

export async function buildFileTicketPayload(
  file: FileAnnouncement
): Promise<FileTicketPayload> {
  const contentKey = (await loadFileContentKey(file.fileId)) || undefined;
  const base: FileTicketPayload = {
    kind: 'file_ticket' as const,
    fileId: file.fileId,
    fileTicket: file.fileTicket,
    fileName: file.fileName,
    fileSize: file.fileSize,
    fileHash: file.fileHash,
    expiredAt: file.expiredAt,
    senderIdentityId: file.senderIdentityId,
    contentKey,
  };
  if (lanTransport.isNativeAvailable() && file.localUri) {
    try {
      const endpoint = await lanTransport.getLocalEndpoint();
      const quicPort =
        typeof endpoint?.quicPort === 'number' && endpoint.quicPort > 0
          ? endpoint.quicPort
          : endpoint?.port ?? 0;
      const quicCertFp = (endpoint?.quicCertFp ?? '').trim().toLowerCase();
      if (endpoint?.host && quicPort > 0 && quicCertFp) {
        return {
          ...base,
          host: endpoint.host,
          port: endpoint.port,
          quicPort,
          quicCertFp,
        };
      }
    } catch {
      // QR still valid without pins — scanner falls back to Discover match.
    }
  }
  return base;
}

/** UI-59: re-issue ticket + extend expiry when local broadcaster re-opens QR. */
export async function refreshExpiredFileTicket(params: {
  db: SQLiteDatabase | null;
  file: FileAnnouncement;
}): Promise<FileAnnouncement> {
  if (Platform.OS === 'android' && ChatThreadModule.refreshLocalFileTicketNative) {
    const raw = await ChatThreadModule.refreshLocalFileTicketNative(params.file.fileId);
    return JSON.parse(raw) as FileAnnouncement;
  }
  if (Platform.OS === 'android') throw new Error('Native file ticket refresh is unavailable.');
  const db = requireFilesDatabase(params.db);
  const now = Date.now();
  if (!params.file.localUri) {
    throw new Error('Cannot refresh — no local file on this device');
  }
  const local = new File(params.file.localUri);
  const actualSize = local.size;
  if (!local.exists || actualSize == null) throw new Error('Shared file no longer exists');
  const actualHash = await hashFileContents(local);
  if (params.file.expiredAt >= now && actualHash === params.file.fileHash &&
      actualSize === params.file.fileSize) return params.file;
  const fileTicket = await randomHex(16);
  const expiredAt = now + ONE_DAY_MS;
  const updated: FileAnnouncement = {
    ...params.file,
    fileTicket,
    expiredAt,
    fileHash: actualHash,
    fileSize: actualSize,
    status: 'announced',
  };
  await repo.upsertFile(db, updated);
  if (lanTransport.isNativeAvailable() && updated.localUri) {
    const contentKey = (await loadFileContentKey(params.file.fileId)) || undefined;
    await lanTransport.announceFile({
      fileId: updated.fileId,
      fileTicket: updated.fileTicket,
      localUri: updated.localUri,
      fileName: updated.fileName,
      fileSize: updated.fileSize,
      fileHash: updated.fileHash,
      expiredAt: updated.expiredAt,
      contentKey,
    });
  }
  return updated;
}

export function fileTicketHasQuicPins(
  ticket: Pick<FileTicketPayload, 'host' | 'quicPort' | 'quicCertFp'>
): boolean {
  const quicPort = typeof ticket.quicPort === 'number' ? ticket.quicPort : 0;
  const quicCertFp = (ticket.quicCertFp ?? '').trim().toLowerCase();
  const host = (ticket.host ?? '').trim();
  return Boolean(host && quicPort > 0 && quicCertFp);
}

export async function rememberRemoteTicket(
  db: SQLiteDatabase | null,
  ticket: {
    fileId: string;
    fileTicket: string;
    fileName: string;
    fileSize: number;
    fileHash: string;
    expiredAt: number;
    senderIdentityId: string;
    contentKey?: string;
    host?: string;
    port?: number;
    quicPort?: number;
    quicCertFp?: string;
  }
): Promise<FileAnnouncement> {
  const quicPort = typeof ticket.quicPort === 'number' ? ticket.quicPort : null;
  const quicCertFp = (ticket.quicCertFp ?? '').trim().toLowerCase() || null;
  const announcement: FileAnnouncement = {
    fileId: ticket.fileId,
    fileTicket: ticket.fileTicket,
    fileName: ticket.fileName,
    fileSize: ticket.fileSize,
    fileHash: ticket.fileHash,
    expiredAt: ticket.expiredAt,
    senderIdentityId: ticket.senderIdentityId,
    localUri: null,
    conversationId: null,
    groupId: null,
    status: 'announced',
    createdAt: Date.now(),
    pullHost: ticket.host?.trim() || null,
    pullPort: typeof ticket.port === 'number' ? ticket.port : quicPort,
    pullQuicPort: quicPort,
    pullQuicCertFp: quicCertFp,
  };
  const savedNatively = await repo.rememberRemoteFileTicketNative(announcement, ticket.contentKey);
  if (!savedNatively) {
    if (Platform.OS === 'android') throw new Error('Native file ticket storage is unavailable.');
    await repo.upsertFile(requireFilesDatabase(db), announcement);
    if (ticket.contentKey) await saveFileContentKey(ticket.fileId, ticket.contentKey);
  }
  return announcement;
}

export async function removeFileAnnouncement(
  db: SQLiteDatabase | null,
  fileId: string
): Promise<void> {
  if (Platform.OS === 'android' && ChatThreadModule.deleteFileAnnouncementNative) {
    await ChatThreadModule.deleteFileAnnouncementNative(fileId);
    return;
  }
  if (Platform.OS === 'android') throw new Error('Native file deletion is unavailable.');
  const legacyDb = requireFilesDatabase(db);
  await lanTransport.removeAnnouncedFile(fileId);
  await repo.deleteFile(legacyDb, fileId);
  await deleteFileContentKey(fileId);
}

/** Re-register local announced files with the native file store after discovery restarts. */
export async function republishLocalAnnouncements(params: {
  db: SQLiteDatabase;
  senderIdentityId: string;
}): Promise<number> {
  if (!lanTransport.isNativeAvailable()) return 0;

  const files = await repo.listFiles(params.db);
  const now = Date.now();
  let published = 0;

  for (const file of files) {
    if (file.senderIdentityId !== params.senderIdentityId) continue;
    if (!file.localUri) continue;
    if (file.expiredAt < now) {
      if (file.status !== 'expired') {
        await repo.upsertFile(params.db, { ...file, status: 'expired' });
      }
      continue;
    }
    if (file.status === 'completed' || file.status === 'failed') {
      // Still serve if we own a local copy and ticket is valid.
    }
    try {
      const contentKey = Platform.OS === 'android' ? undefined : (await loadFileContentKey(file.fileId)) || undefined;
      await lanTransport.announceFile({
        fileId: file.fileId,
        fileTicket: file.fileTicket,
        localUri: file.localUri,
        fileName: file.fileName,
        fileSize: file.fileSize,
        fileHash: file.fileHash,
        expiredAt: file.expiredAt,
        contentKey,
      });
      published += 1;
    } catch {
      // Best-effort; ticket remains in DB for a later retry.
    }
  }

  return published;
}

export async function pullRemoteFile(params: {
  db: SQLiteDatabase | null;
  file: FileAnnouncement;
  activeIdentityId?: string;
  host: string;
  port: number;
  quicCertFp?: string;
}): Promise<FileAnnouncement> {
  const legacyDb = Platform.OS === 'android' ? null : requireFilesDatabase(params.db);
  if (params.file.expiredAt < Date.now()) {
    if (Platform.OS === 'android' && ChatThreadModule.expireFileTicketNative) {
      if (!params.activeIdentityId) throw new Error('Active identity is required to expire a file ticket');
      await ChatThreadModule.expireFileTicketNative(
        params.file.fileId, params.file.fileTicket, params.file.senderIdentityId,
        params.activeIdentityId, Date.now(),
      );
    } else {
      if (Platform.OS === 'android') throw new Error('Native file expiry is unavailable.');
      const expired = { ...params.file, status: 'expired' as const };
      await repo.upsertFile(legacyDb!, expired);
    }
    throw new Error('File ticket expired');
  }

  if (!lanTransport.isNativeAvailable()) {
    throw new Error('LAN native module not available — use a custom Android build');
  }

  if (Platform.OS === 'android' && (!ChatThreadModule.beginFileDownloadNative ||
      !ChatThreadModule.failFileDownloadNative || !ChatThreadModule.completeFileDownloadNative)) {
    throw new Error('Native file download state management is unavailable.');
  }
  if (Platform.OS === 'android' && !params.activeIdentityId) {
    throw new Error('Active identity is required to download a file.');
  }

  const quicPort =
    params.file.pullQuicPort && params.file.pullQuicPort > 0
      ? params.file.pullQuicPort
      : params.port;
  const quicCertFp =
    (params.quicCertFp ?? params.file.pullQuicCertFp ?? '').trim().toLowerCase();
  const pullHost = params.file.pullHost?.trim() || params.host;
  if (quicCertFp && params.file.senderIdentityId && pullHost && quicPort > 0) {
    await ensureQuicPeerPinned({
      peerIdentityId: params.file.senderIdentityId,
      host: pullHost,
      quicPort,
      quicCertFp,
    });
  }

  const nativeDownloadState = Platform.OS === 'android' &&
    !!ChatThreadModule.beginFileDownloadNative && !!ChatThreadModule.failFileDownloadNative;
  if (nativeDownloadState) {
    if (!params.activeIdentityId) throw new Error('Active identity is required to download a file');
    await ChatThreadModule.beginFileDownloadNative!(
      params.file.fileId, params.file.fileTicket, params.file.senderIdentityId, params.activeIdentityId,
      params.file.fileSize, params.file.fileHash,
    );
  } else {
    const downloading = { ...params.file, status: 'downloading' as const };
    await repo.upsertFile(legacyDb!, downloading);
  }

  const safeName = params.file.fileName.replace(/[^\w.\-]+/g, '_').slice(0, 80) || 'file.bin';
  // Android transport owns destination creation and all downloaded-file IO.
  // Expo FileSystem remains only for the non-Android compatibility path.
  let destinationUri: string | undefined;
  if (Platform.OS !== 'android') {
    const dir = new Directory(Paths.document, 'LanLocalChat');
    try {
      if (!dir.exists) dir.create({ intermediates: true, idempotent: true });
    } catch {
      // best-effort
    }
    const dest = new File(dir, `lan-${params.file.fileId}-${safeName}`);
    try {
      if (!dest.exists) dest.create({ intermediates: true, overwrite: true });
    } catch {
      // Native pull may still create the destination.
    }
    destinationUri = dest.uri;
  }

  try {
    const contentKey = Platform.OS === 'android' ? undefined : (await loadFileContentKey(params.file.fileId)) || undefined;
    const result = await lanTransport.pullFile({
      fileId: params.file.fileId,
      fileTicket: params.file.fileTicket,
      host: pullHost,
      port: quicPort,
      peerIdentityId: params.file.senderIdentityId || undefined,
      destinationUri,
      suggestedFileName: safeName,
      contentKey,
      quicCertFp: quicCertFp || undefined,
    });

    const localUri = result.localUri || destinationUri;
    if (!localUri) throw new Error('Native file pull did not return a destination URI');
    let completed: FileAnnouncement;
    if (Platform.OS === 'android' && params.activeIdentityId && ChatThreadModule.completeFileDownloadNative) {
      const raw = await ChatThreadModule.completeFileDownloadNative(JSON.stringify({
        fileId: params.file.fileId,
        fileTicket: params.file.fileTicket,
        senderIdentityId: params.file.senderIdentityId,
        activeIdentityId: params.activeIdentityId,
        expectedSize: params.file.fileSize,
        expectedHash: params.file.fileHash,
        localUri,
      }));
      completed = JSON.parse(raw) as FileAnnouncement;
    } else {
      // The sender's metadata is not proof of integrity. Verify against the
      // ticket the user scanned before exposing the file as Downloaded.
      await verifyFileContents(new File(localUri), params.file.fileSize, params.file.fileHash);
      completed = {
        ...params.file,
        localUri,
        status: 'completed',
        fileName: result.fileName || params.file.fileName,
        fileSize: typeof result.fileSize === 'number' ? result.fileSize : params.file.fileSize,
        fileHash: result.fileHash || params.file.fileHash,
      };
      await repo.upsertFile(legacyDb!, completed);
    }
    return completed;
  } catch (error) {
    // Never retain a corrupted/partial file as an openable completed download.
    if (Platform.OS !== 'android' && destinationUri) {
      try {
        const dest = new File(destinationUri);
        if (dest.exists) dest.delete();
      } catch { /* best effort */ }
    }
    if (nativeDownloadState) {
      await ChatThreadModule.failFileDownloadNative!(
        params.file.fileId, params.file.fileTicket, params.file.senderIdentityId, params.activeIdentityId!,
      ).catch(() => undefined);
    } else {
      const failed = { ...params.file, status: 'failed' as const };
      await repo.upsertFile(legacyDb!, failed);
    }
    throw error;
  }
}

/** UI-60: scan → QUIC dial (QR pins) → pull without Discover online match. */
export async function pullRemoteFileFromTicket(params: {
  db: SQLiteDatabase | null;
  ticket: FileTicketPayload;
  activeIdentityId?: string;
  startLanPresence?: () => Promise<void>;
}): Promise<FileAnnouncement> {
  if (!fileTicketHasQuicPins(params.ticket)) {
    throw new Error('File QR missing QUIC endpoint — ask sender to refresh QR from Files');
  }
  const file = await rememberRemoteTicket(params.db, params.ticket);
  const quicPort = params.ticket.quicPort!;
  const quicCertFp = params.ticket.quicCertFp!.trim().toLowerCase();
  const host = params.ticket.host!.trim();

  const lanBoot = params.startLanPresence
    ? params.startLanPresence().catch(() => undefined)
    : Promise.resolve();

  await Promise.all([
    lanBoot,
    ensureQuicPeerPinned({
      peerIdentityId: params.ticket.senderIdentityId,
      host,
      quicPort,
      quicCertFp,
    }),
  ]);

  return pullRemoteFile({
    db: params.db,
    file,
    activeIdentityId: params.activeIdentityId,
    host,
    port: quicPort,
    quicCertFp,
  });
}
