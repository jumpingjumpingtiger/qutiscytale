import { File, Paths } from 'expo-file-system';
import type { SQLiteDatabase } from 'expo-sqlite';
import { Platform } from 'react-native';

import {
  loadSecretBatchForMigration,
  saveImportedSecrets,
} from '@/db/secure-keys';
import { repo } from '@/db/repository';
import { lanTransport } from '@/services/lan-transport';
import { LanTransportNative } from 'lan-transport';
import { ensureQuicPeerPinned } from '@/services/quic-session';
import {
  announceMigrationMedia,
  pullMigrationMedia,
  verifyMigratedMedia,
  type MigrationMediaTicket,
} from '@/services/migration-media';
import {
  beginMigrationOffer,
  beginNativeMigrationOfferFromLocalState,
  hasNativeMigrationOfferFromLocalState,
  getOfferAesKey,
  hasOfferMigrationKey,
  getMigrationPeerEndpoint,
  markOfferDone,
  markOfferTransferring,
  setOfferExportedIdentityIds,
  openMigrationBytes,
  openNativeMigrationFile,
  hasNativeMigrationCrypto,
  sealNativeMigrationFile,
  sealMigrationBytes,
  type MigrationMetaSummary,
  type MigrationOfferPresentation,
} from '@/services/migration-session';
import { sendSystemToPeer } from '@/services/lan-system';
import { SYS } from '@/services/system-protocol';
import type {
  Contact,
  Conversation,
  FileAnnouncement,
  FileTransfer,
  Group,
  GroupMember,
  Identity,
  Message,
} from '@/types/models';
import {
  randomHex,
  sha256Hex,
  unwrapBytes,
  utf8Decode,
  utf8Encode,
  wrapBytes,
} from '@/utils/crypto';
import { createFileId } from '@/utils/ids';
import { exportPlazaMigration, importPlazaMigration, plazaMigrationMedia, plazaMediaKey, type PlazaLikeRow, type PlazaMessageRow, type PlazaMigrationData, type PlazaSubscriptionRow } from '@/services/plaza-migration';

const ONE_HOUR_MS = 60 * 60 * 1000;

/**
 * Dial exporter over QUIC using QR pins, then wait until native marks the peer verified.
 * Migration migHello / file pull both require verified QUIC — TCP port in QR is not enough.
 */
export async function ensureMigrationQuicPeer(params: {
  peerIdentityId: string;
  host: string;
  quicPort: number;
  quicCertFp: string;
  timeoutMs?: number;
}): Promise<void> {
  return ensureQuicPeerPinned(params);
}

export type MigrationImportProgress = {
  phase: 'pull' | 'decrypt' | 'import' | 'done';
  /** 0–1 overall estimate. */
  fraction: number;
  label: string;
  bytesTransferred?: number;
  totalBytes?: number;
};

export type MigrationImportOutcome = {
  identityCount: number;
  messageCount: number;
  /** Active identity after import (keeps the account that was active on this device). */
  activeIdentityId: string | null;
  activeNickname: string | null;
  importedIdentityIds: string[];
  importedNicknames: string[];
  preferredImportedIdentityId: string | null;
};

export type MigrationBundle = PlazaMigrationData & {
  version: 1 | 2;
  exportedAt: number;
  sourceInstallationId: string;
  sourceActiveIdentityId?: string | null;
  identities: (Identity & { privateKey: string; encPrivateKey?: string })[];
  contacts: Contact[];
  groups: Group[];
  groupMembers: GroupMember[];
  conversations: Conversation[];
  messages: Message[];
  files: FileAnnouncement[];
  fileTransfers?: FileTransfer[];
  groupSecrets?: {
    groupId: string;
    rootPrivateKey: string | null;
    grantPrivateKey: string | null;
    grantPublicKey: string | null;
    initKey: { generationId: string; initKeyHex: string } | null;
  }[];
  fileContentKeys?: { fileId: string; contentKey: string }[];
  /** Local-only lookup used to stage Plaza media; stripped before encryption. */
  plazaMediaUris?: Array<{ owner_id: string; plaza_id: string; message_id: string; local_uri: string | null }>;
  /** Local-only source paths used to publish migration media; stripped before encryption. */
  sourceMediaFiles?: FileAnnouncement[];
  sourceMediaTransfers?: FileTransfer[];
  mediaTickets?: MigrationMediaTicket[];
  groupCryptoMeta?: {
    group_id: string;
    committed_generation_id: string;
    group_mergle_root: string | null;
  }[];
  groupViewRecords?: {
    group_id: string;
    member_id: string;
    status: string;
    grant_chain_digest: string;
    grant_chain_json: string;
    leave_tombstone_fp: string | null;
    event_time: number;
    signature: string;
    signer_identity: string;
  }[];
  messageDeliveries?: {
    message_id: string;
    recipient_identity_id: string;
    status: string;
    reason_code: string | null;
    attempt_count: number;
    last_attempt_at: number | null;
    created_at: number;
  }[];
};

function stripLocalOnlyMigrationFields(bundle: MigrationBundle): void {
  // These are staging inputs for the sender only. Local file:// paths and
  // source file rows must never become part of an encrypted/transfer bundle.
  delete bundle.plazaMediaUris;
  delete bundle.sourceMediaFiles;
  delete bundle.sourceMediaTransfers;
}

/** @deprecated v1 ticket with wrapKey in QR */
export type MigrationTicketPayload = {
  kind: 'migration';
  sessionId: string;
  fileId: string;
  fileTicket: string;
  fileName: string;
  fileSize: number;
  fileHash: string;
  expiredAt: number;
  senderIdentityId: string;
  wrapKey: string;
};

export async function summarizeMigrationMeta(
  db: SQLiteDatabase,
  sourceInstallationId: string
): Promise<MigrationMetaSummary> {
  const nativeSummary = await repo.getMigrationMetaSummaryNative();
  if (nativeSummary) return nativeSummary;
  const identities = await repo.listIdentities(db);
  const contacts = await repo.listContacts(db);
  const groups = await repo.listGroups(db);
  const messages = await repo.listAllMessages(db);
  const transfers = await repo.listAllFileTransfers(db);
  const files = await repo.listFiles(db);
  const publicSummary = await repo.getMigrationPlazaSummary(db);
  return {
    identityCount: identities.length,
    contactCount: contacts.length,
    groupCount: groups.length + publicSummary.plazaCount,
    messageCount: messages.length + publicSummary.messageCount,
    attachmentCount:
      transfers.filter((item) => item.status === 'completed' && item.localUri).length +
      files.filter((item) => item.localUri).length + publicSummary.attachmentCount,
    unavailableAttachmentCount:
      transfers.filter((item) => item.status !== 'completed' || !item.localUri).length +
      files.filter((item) => !item.localUri).length,
    nicknameSample: identities.slice(0, 3).map((i) => i.nickname),
  };
}

export async function startEncryptedMigrationOffer(params: {
  db: SQLiteDatabase | null;
  senderIdentityId: string;
  selfInstallationId: string;
}): Promise<MigrationOfferPresentation> {
  if (!lanTransport.isNativeAvailable()) {
    throw new Error('LAN native module not available — use a custom Android build');
  }
  if (Platform.OS === 'android') {
    if (!hasNativeMigrationOfferFromLocalState()) throw new Error('Native migration offer service is unavailable.');
    const nativeOffer = await beginNativeMigrationOfferFromLocalState(params.selfInstallationId);
    if (!nativeOffer) throw new Error('Native migration offer could not be prepared.');
    return nativeOffer;
  }
  const endpoint = await lanTransport.getLocalEndpoint();
  if (!endpoint?.host || !(endpoint.port > 0)) {
    throw new Error('LAN endpoint not ready — start Discover, then try again');
  }
  const quicPort =
    typeof endpoint.quicPort === 'number' && endpoint.quicPort > 0
      ? endpoint.quicPort
      : endpoint.port;
  const quicCertFp = (endpoint.quicCertFp ?? '').trim().toLowerCase();
  if (quicPort <= 0 || !quicCertFp) {
    throw new Error('QUIC not ready — start Discover, wait a moment, then try again');
  }
  if (!params.db) throw new Error('Migration database is unavailable.');
  const meta = await summarizeMigrationMeta(params.db, params.selfInstallationId);
  return beginMigrationOffer({
    senderIdentityId: params.senderIdentityId,
    selfInstallationId: params.selfInstallationId,
    host: endpoint.host,
    port: endpoint.port,
    quicPort,
    quicCertFp,
    meta,
  });
}

/** After A confirms: build AES-GCM blob, announce, notify B via mig_ready. */
export async function approveAndSendMigrationBlob(params: {
  db: SQLiteDatabase;
  peerIdentityId: string;
  sessionId: string;
  selfIdentityId: string;
  selfInstallationId: string;
}): Promise<void> {
  const aesKey = getOfferAesKey();
  if (!aesKey && !hasOfferMigrationKey()) throw new Error('Migration session has no shared key yet');
  markOfferTransferring();
  const nativeDraft = !aesKey && hasNativeMigrationCrypto()
    ? await repo.createNativeMigrationExportDraft(params.selfInstallationId, params.sessionId)
    : null;
  if (Platform.OS === 'android' && !nativeDraft) {
    throw new Error('Android native migration export is unavailable.');
  }
  let migrationJsonUri: string | null = null;
  let migrationBundle: MigrationBundle | null = null;
  if (nativeDraft) {
    try {
      if (nativeDraft.identityIds) await setOfferExportedIdentityIds(nativeDraft.identityIds);
      const peerEp = getMigrationPeerEndpoint();
      if (!peerEp) throw new Error('Migration peer endpoint is unavailable.');
      const sent = await repo.sendNativeMigrationExport(nativeDraft.token, {
        sessionId: params.sessionId,
        selfIdentityId: params.selfIdentityId,
        peerIdentityId: params.peerIdentityId,
        host: peerEp.host,
        port: peerEp.port,
        prefix: SYS.migReady,
      });
      if (!sent) throw new Error('Native migration sender is unavailable.');
      await markOfferDone();
      return;
    } catch (error) {
      await repo.discardNativeMigrationExportDraft(nativeDraft.token).catch(() => undefined);
      throw error;
    }
  } else {
    const bundle = await buildMigrationBundle({
      db: params.db,
      sourceInstallationId: params.selfInstallationId,
    });
    bundle.mediaTickets = await announceMigrationMedia({
      fileTransfers: bundle.sourceMediaTransfers ?? [],
      files: bundle.sourceMediaFiles ?? [],
      plazaFiles: await plazaMigrationMedia(params.db, bundle, bundle.plazaMediaUris),
    });
    stripLocalOnlyMigrationFields(bundle);
    await setOfferExportedIdentityIds(bundle.identities.map((identity) => identity.identityId));
    // The legacy path serializes in JS because it also supports non-Android
    // builds and older binaries without native migration export.
    migrationBundle = bundle;
  }
  const fileId = await createFileId();
  const fileTicket = await randomHex(16);
  const fileName = `lanlocalchat-migration-${params.sessionId}.bin`;
  const dest = new File(Paths.cache, fileName);
  dest.create({ intermediates: true, overwrite: true });
  let fileSize: number;
  let fileHash: string;
  if (!aesKey && hasNativeMigrationCrypto()) {
    const source = migrationJsonUri
      ? new File(migrationJsonUri)
      : new File(Paths.cache, `lanlocalchat-migration-${params.sessionId}.json`);
    if (!migrationJsonUri) {
      if (!migrationBundle) throw new Error('Migration bundle staging is unavailable.');
      source.create({ intermediates: true, overwrite: true });
      source.write(JSON.stringify(migrationBundle));
    }
    try {
      ({ fileSize, fileHash } = await sealNativeMigrationFile(params.sessionId, source.uri, dest.uri));
    } finally {
      source.delete();
    }
  } else {
    if (!migrationBundle) throw new Error('Migration bundle staging is unavailable.');
    const sealed = await sealMigrationBytes(aesKey, utf8Encode(JSON.stringify(migrationBundle)), params.sessionId);
    dest.write(sealed);
    fileSize = sealed.byteLength;
    fileHash = sha256Hex(sealed);
  }
  const expiredAt = Date.now() + ONE_HOUR_MS;
  if (lanTransport.isNativeAvailable()) {
    await lanTransport.announceFile({
      fileId,
      fileTicket,
      localUri: dest.uri,
      fileName,
      fileSize,
      fileHash,
      expiredAt,
    });
  }
  const peerEp = getMigrationPeerEndpoint();
  await sendSystemToPeer({
    selfIdentityId: params.selfIdentityId,
    selfInstallationId: params.selfInstallationId,
    peerIdentityId: params.peerIdentityId,
    prefix: SYS.migReady,
    body: {
      sessionId: params.sessionId,
      fileId,
      fileTicket,
      fileName,
      fileSize,
      fileHash,
    },
    db: params.db,
    host: peerEp?.host,
    port: peerEp?.port,
  });
  await markOfferDone();
}

export async function pullAndImportMigrationV2(params: {
  db: SQLiteDatabase | null;
  sessionId: string;
  aesKey: Uint8Array | null;
  fileId: string;
  fileTicket?: string;
  /** Android current modules pull the approved bundle in Kotlin; only its local cache URI crosses RN. */
  pulledUri?: string;
  fileHash: string;
  host: string;
  port: number;
  quicPort: number;
  quicCertFp: string;
  peerIdentityId?: string;
  /** Optional expected size from mig_ready (for progress estimate). */
  fileSize?: number;
  onProgress?: (p: MigrationImportProgress) => void;
}): Promise<MigrationImportOutcome> {
  if (!lanTransport.isNativeAvailable()) {
    throw new Error('LAN native module not available — use a custom Android build');
  }
  if (Platform.OS === 'android' && !hasNativeMigrationCrypto()) {
    throw new Error('Native migration crypto is unavailable.');
  }
  const report = (p: MigrationImportProgress) => {
    try {
      params.onProgress?.(p);
    } catch {
      // UI best-effort
    }
  };
  const removeCacheFile = (file: File | null) => {
    try {
      if (file?.exists) file.delete();
    } catch {
      // Cache cleanup must not replace the import result or its original error.
    }
  };
  report({
    phase: 'pull',
    fraction: 0,
    label: 'Connecting QUIC…',
    bytesTransferred: 0,
    totalBytes: params.fileSize && params.fileSize > 0 ? params.fileSize : undefined,
  });

  if (!params.pulledUri) {
    await ensureMigrationQuicPeer({
      peerIdentityId: params.peerIdentityId ?? '',
      host: params.host,
      quicPort: params.quicPort,
      quicCertFp: params.quicCertFp,
    });
  }

  const dest = new File(Paths.cache, `lan-migration-in-${params.sessionId}.bin`);
  let unsubProgress: (() => void) | undefined;
  try {
    unsubProgress = lanTransport.onFileProgress(({ fileId, bytesTransferred, totalBytes }) => {
      if (fileId !== params.fileId) return;
      const total =
        totalBytes > 0 ? totalBytes : params.fileSize && params.fileSize > 0 ? params.fileSize : 0;
      const pullFrac = total > 0 ? Math.min(1, bytesTransferred / total) : 0;
      // Pull owns 0–0.72 of overall progress.
      report({
        phase: 'pull',
        fraction: pullFrac * 0.72,
        label: total > 0
          ? `Downloading… ${Math.round(pullFrac * 100)}%`
          : 'Downloading encrypted snapshot…',
        bytesTransferred,
        totalBytes: total > 0 ? total : undefined,
      });
    });
  } catch {
    unsubProgress = undefined;
  }

  let result: { localUri: string };
  try {
    if (params.pulledUri) {
      result = { localUri: params.pulledUri };
    } else {
      if (!params.fileTicket) throw new Error('Migration file ticket is missing');
      result = await lanTransport.pullFile({
        fileId: params.fileId,
        fileTicket: params.fileTicket,
        host: params.host,
        port: params.quicPort > 0 ? params.quicPort : params.port,
        peerIdentityId: params.peerIdentityId,
        destinationUri: dest.uri,
        quicCertFp: params.quicCertFp,
      });
    }
  } catch (error) {
    removeCacheFile(dest);
    throw error;
  } finally {
    try {
      unsubProgress?.();
    } catch {
      // ignore
    }
  }

  report({
    phase: 'decrypt',
    fraction: 0.74,
    label: 'Decrypting snapshot…',
  });
  const pulled = new File(result.localUri);
  let bundleJson: string | null = null;
  let bundle: MigrationBundle | null = null;
  let nativePlainFile: File | null = null;
  let nativeIndependentHistory: boolean | null = null;
  if (!params.aesKey && hasNativeMigrationCrypto()) {
    const plainFile = new File(Paths.cache, `lanlocalchat-migration-${params.sessionId}.import.json`);
    nativePlainFile = plainFile;
    try {
      const { fileHash } = await openNativeMigrationFile(params.sessionId, pulled.uri, plainFile.uri);
      if (params.fileHash && fileHash !== params.fileHash) throw new Error('Migration blob hash mismatch');
    } catch (error) {
      removeCacheFile(plainFile);
      removeCacheFile(pulled);
      throw error;
    }
  } else {
    try {
      const cipherBytes = pulled.bytesSync();
      const actualHash = sha256Hex(cipherBytes);
      if (params.fileHash && actualHash !== params.fileHash) throw new Error('Migration blob hash mismatch');
      const plain = await openMigrationBytes(params.aesKey, cipherBytes, params.sessionId);
      bundleJson = utf8Decode(plain);
    } catch (error) {
      removeCacheFile(pulled);
      throw error;
    }
  }
  try {
    if (nativePlainFile) {
      const summary = LanTransportNative?.pullMigrationMediaFromNativeFile
        ? await repo.inspectMigrationBundleFromNativeFile(nativePlainFile.uri)
        : null;
      if (!summary && Platform.OS === 'android') throw new Error('Native migration bundle inspection is unavailable.');
      if (summary) {
        const identities = summary.identities as MigrationBundle['identities'] | undefined;
        const groupIds = summary.groupIds as string[] | undefined;
        const messageIds = summary.messageIds as string[] | undefined;
        const plazaSubscriptions = summary.plazaSubscriptions as PlazaSubscriptionRow[] | undefined;
        const plazaMessageKeys = summary.plazaMessages as string[][] | undefined;
        if (summary.version !== 2 || !Array.isArray(identities) || !Array.isArray(groupIds) ||
            !Array.isArray(messageIds) || !Array.isArray(plazaSubscriptions) ||
            !Array.isArray(plazaMessageKeys) || typeof summary.mediaTicketCount !== 'number') {
          throw new Error('Invalid migration bundle');
        }
        if (typeof summary.hasIndependentHistory === 'boolean') {
          nativeIndependentHistory = summary.hasIndependentHistory;
        }
        bundle = {
          version: 2,
          exportedAt: 0,
          sourceInstallationId: '',
          sourceActiveIdentityId: typeof summary.sourceActiveIdentityId === 'string' ? summary.sourceActiveIdentityId : null,
          identities,
          contacts: [],
          groups: groupIds.map((groupId) => ({ groupId } as unknown as Group)),
          groupMembers: [],
          conversations: [],
          messages: messageIds.map((messageId) => ({ messageId } as Message)),
          files: [],
          fileTransfers: [],
          plazaSubscriptions,
          plazaMessages: plazaMessageKeys.map(([owner_id, plaza_id, message_id]) => ({
            owner_id, plaza_id, message_id, envelope: '', local_uri: null, mine: 0, status: '', received_at: 0,
          })),
          plazaLikes: [],
          mediaTickets: [],
        };
      } else bundleJson = nativePlainFile.textSync();
    }
    if (!bundle && bundleJson !== null) bundle = JSON.parse(bundleJson) as MigrationBundle;
    if (!bundle) throw new Error('Migration bundle inspection is unavailable');
    if (bundle.version !== 2 || !Array.isArray(bundle.identities) ||
        !Array.isArray(bundle.fileTransfers) || !Array.isArray(bundle.mediaTickets)) {
      throw new Error('Invalid migration bundle');
    }

    // This is a takeover, not a best-effort merge of two independent histories.
    // Repeated imports of the same source are allowed; unrelated target history
    // must remain untouched until a deliberate merge flow exists.
    let hasIndependentHistory = nativeIndependentHistory;
    if (hasIndependentHistory === null) {
      if (!params.db) throw new Error('Native migration history inspection is unavailable.');
      const historyConflicts = await repo.migrationHistoryConflicts(params.db, {
        messageIds: bundle.messages.map((item) => item.messageId),
        groupIds: bundle.groups.map((item) => item.groupId),
        plazaSubscriptions: (bundle.plazaSubscriptions ?? []).map((row) => [row.owner_id, row.plaza_id] as [string, string]),
        plazaMessages: (bundle.plazaMessages ?? []).map((row) => [row.owner_id, row.plaza_id, row.message_id] as [string, string, string]),
      });
      if (historyConflicts) {
        hasIndependentHistory = Object.values(historyConflicts).some(Boolean);
      } else {
        const sourceMessageIds = new Set(bundle.messages.map((item) => item.messageId));
        const sourceGroupIds = new Set(bundle.groups.map((item) => item.groupId));
        const sourcePlazas = new Set((bundle.plazaSubscriptions ?? []).map((p) => `${p.owner_id}:${p.plaza_id}`));
        const sourcePublicMessages = new Set((bundle.plazaMessages ?? []).map(plazaMediaKey));
        const [targetMessages, targetGroups, targetPlazas, targetPlazaMessages] = await Promise.all([
          repo.listAllMessages(params.db),
          repo.listGroups(params.db),
          repo.listMigrationPlazaSubscriptions(params.db),
          repo.listMigrationPlazaMessages(params.db),
        ]);
        hasIndependentHistory = targetMessages.some((item) => !sourceMessageIds.has(item.messageId)) ||
          targetGroups.some((item) => !sourceGroupIds.has(item.groupId)) ||
          targetPlazas.some((p) => !sourcePlazas.has(`${p.owner_id}:${p.plaza_id}`)) ||
          targetPlazaMessages.some((p) => !sourcePublicMessages.has(plazaMediaKey(p as Parameters<typeof plazaMediaKey>[0])));
      }
    }
    if (hasIndependentHistory) {
      throw new Error('This device already has independent chats or groups. Use a fresh target device; migration cannot merge two histories safely.');
    }

    const localUris = await pullMigrationMedia({
      sessionId: params.sessionId,
      plaintextBundleUri: nativePlainFile?.uri,
      tickets: bundle.mediaTickets,
      host: params.host,
      quicPort: params.quicPort,
      quicCertFp: params.quicCertFp,
      peerIdentityId: params.peerIdentityId ?? '',
      onProgress: (done, total) => report({
        phase: 'pull',
        fraction: 0.74 + (total > 0 ? done / total : 1) * 0.16,
        label: `Copying attachments… ${done}/${total}`,
      }),
    });
    await verifyMigratedMedia(bundle.mediaTickets, localUris);

    report({
      phase: 'import',
      fraction: 0.90,
      label: 'Writing accounts and messages…',
    });
    if (Platform.OS === 'android' && (!nativePlainFile || !params.sessionId)) {
      throw new Error('Native migration import is unavailable.');
    }
    if (!params.db && !nativePlainFile) throw new Error('Migration storage is unavailable.');
    const nativeOutcome = await importMigrationBundle(params.db, bundle, (done, total) => {
      const importFrac = total > 0 ? done / total : 1;
      report({
        phase: 'import',
        fraction: 0.90 + importFrac * 0.10,
        label: `Importing… ${done}/${total}`,
      });
    }, localUris, nativePlainFile?.uri, params.sessionId);
    report({
      phase: 'done',
      fraction: 1,
      label: 'Import complete',
    });
    if (!nativeOutcome && !params.db) {
      throw new Error('Native migration import did not return a result.');
    }
    const outcome = nativeOutcome ?? await migrationImportOutcome(params.db!, bundle);
    return outcome;
  } finally {
    removeCacheFile(nativePlainFile);
    removeCacheFile(pulled);
  }
}


export async function buildMigrationBundle(params: {
  db: SQLiteDatabase;
  sourceInstallationId: string;
}): Promise<MigrationBundle> {
  const snapshot = await repo.getMigrationBundleSnapshot(params.db);
  const identities = snapshot?.identities ?? await repo.listIdentities(params.db);
  const groupRows = snapshot?.groups ?? await repo.listGroups(params.db);
  const rawFiles = snapshot?.files ?? await repo.listFiles(params.db);
  const secretNames = [
    ...identities.flatMap((identity) => [`identity.private.${identity.identityId}`, `identity.enc.private.${identity.identityId}`]),
    ...groupRows.flatMap((group) => [
      `group.root.private.${group.groupId}`, `group.grant.private.${group.groupId}`,
      `group.grant.public.${group.groupId}`, `group.init.${group.groupId}`,
    ]),
    ...rawFiles.map((file) => `file.content.${file.fileId}`),
  ];
  const secrets = { ...(snapshot?.secrets ?? {}) };
  const missingSecretNames = secretNames.filter((name) => typeof secrets[name] !== 'string');
  if (missingSecretNames.length) Object.assign(secrets, await loadSecretBatchForMigration(missingSecretNames));
  const withKeys: MigrationBundle['identities'] = [];
  for (const identity of identities) {
    const privateKey = secrets[`identity.private.${identity.identityId}`] ?? null;
    if (!privateKey) {
      if (identity.status === 'active') throw new Error(`Identity key missing: ${identity.nickname}`);
      continue;
    }
    const encPrivateKey = secrets[`identity.enc.private.${identity.identityId}`] ?? null;
    if (identity.encPublicKey && !encPrivateKey) {
      throw new Error(`Encryption key missing: ${identity.nickname}`);
    }
    withKeys.push({ ...identity, privateKey, encPrivateKey: encPrivateKey ?? undefined });
  }

  const sourceMediaFiles = rawFiles;
  const files = rawFiles.map((f) => ({
    ...f,
    localUri: null,
    status: f.status === 'completed' ? ('announced' as const) : f.status,
  }));

  const sourceMediaTransfers = snapshot?.fileTransfers ?? await repo.listAllFileTransfers(params.db);
  const fileTransfers = sourceMediaTransfers.map((f) => ({
    ...f,
    localUri: null,
    status: f.status === 'completed' ? ('failed' as const) : f.status,
    bytesTransferred: 0,
  }));
  const groupSecrets = [] as NonNullable<MigrationBundle['groupSecrets']>;
  for (const group of groupRows) {
    const initKeyRaw = secrets[`group.init.${group.groupId}`];
    let initKey: { generationId: string; initKeyHex: string } | null = null;
    if (initKeyRaw) {
      try {
        const parsed = JSON.parse(initKeyRaw) as { generationId?: string; initKeyHex?: string };
        if (parsed.generationId && parsed.initKeyHex) initKey = { generationId: parsed.generationId, initKeyHex: parsed.initKeyHex };
      } catch { /* Ignore corrupt optional legacy group secret, matching loadGroupInitKey. */ }
    }
    groupSecrets.push({
      groupId: group.groupId,
      rootPrivateKey: secrets[`group.root.private.${group.groupId}`] ?? null,
      grantPrivateKey: secrets[`group.grant.private.${group.groupId}`] ?? null,
      grantPublicKey: secrets[`group.grant.public.${group.groupId}`] ?? null,
      initKey,
    });
  }
  const fileContentKeys = [] as NonNullable<MigrationBundle['fileContentKeys']>;
  for (const file of rawFiles) {
    const contentKey = secrets[`file.content.${file.fileId}`];
    if (contentKey) fileContentKeys.push({ fileId: file.fileId, contentKey });
  }

  const plazaData = await exportPlazaMigration(params.db, new Set(withKeys.map((i) => i.identityId)), snapshot ? {
    subscriptions: snapshot.plazaSubscriptions as PlazaSubscriptionRow[],
    messages: snapshot.plazaMessages as PlazaMessageRow[],
    likes: snapshot.plazaLikes as PlazaLikeRow[],
    mediaUris: snapshot.plazaMediaUris,
  } : undefined);
  return {
    version: 2,
    ...plazaData,
    exportedAt: Date.now(),
    sourceInstallationId: params.sourceInstallationId,
    sourceActiveIdentityId: snapshot ? snapshot.activeIdentityId : await repo.getSetting(params.db, 'activeIdentityId'),
    identities: withKeys,
    contacts: snapshot?.contacts ?? await repo.listContacts(params.db),
    groups: groupRows,
    groupMembers: snapshot?.groupMembers ?? await repo.listAllGroupMembers(params.db),
    conversations: snapshot?.conversations ?? await repo.listConversations(params.db),
    messages: snapshot?.messages ?? await repo.listAllMessages(params.db),
    files,
    fileTransfers,
    groupSecrets,
    fileContentKeys,
    groupCryptoMeta: snapshot?.groupCryptoMeta ?? await repo.listMigrationGroupCryptoMeta(params.db),
    groupViewRecords: snapshot?.groupViewRecords ?? await repo.listMigrationGroupViewRecords(params.db),
    messageDeliveries: snapshot?.messageDeliveries ?? await repo.listMigrationMessageDeliveries(params.db),
    plazaMediaUris: snapshot?.plazaMediaUris,
    sourceMediaFiles,
    sourceMediaTransfers,
  };
}

export async function offerMigration(params: {
  db: SQLiteDatabase;
  senderIdentityId: string;
  sourceInstallationId: string;
}): Promise<{ ticket: MigrationTicketPayload; localUri: string }> {
  const wrapKey = await randomHex(32);
  const sessionId = await randomHex(8);
  const bundle = await buildMigrationBundle({
    db: params.db,
    sourceInstallationId: params.sourceInstallationId,
  });
  stripLocalOnlyMigrationFields(bundle);
  const plaintext = utf8Encode(JSON.stringify(bundle));
  const ciphertext = wrapBytes(plaintext, wrapKey);
  const fileId = await createFileId();
  const fileTicket = await randomHex(16);
  const fileName = `qutiscytale-migration-${sessionId}.bin`;
  const dest = new File(Paths.cache, fileName);
  dest.create({ intermediates: true, overwrite: true });
  dest.write(ciphertext);

  const fileHash = sha256Hex(ciphertext);
  const expiredAt = Date.now() + ONE_HOUR_MS;
  const ticket: MigrationTicketPayload = {
    kind: 'migration',
    sessionId,
    fileId,
    fileTicket,
    fileName,
    fileSize: ciphertext.byteLength,
    fileHash,
    expiredAt,
    senderIdentityId: params.senderIdentityId,
    wrapKey,
  };

  if (lanTransport.isNativeAvailable()) {
    await lanTransport.announceFile({
      fileId,
      fileTicket,
      localUri: dest.uri,
      fileName,
      fileSize: ciphertext.byteLength,
      fileHash,
      expiredAt,
    });
  }

  return { ticket, localUri: dest.uri };
}

export async function pullAndImportMigration(params: {
  db: SQLiteDatabase;
  ticket: MigrationTicketPayload;
  host: string;
  port: number;
}): Promise<MigrationImportOutcome> {
  if (params.ticket.expiredAt < Date.now()) {
    throw new Error('Migration ticket expired');
  }
  if (!lanTransport.isNativeAvailable()) {
    throw new Error('LAN native module not available — use a custom Android build');
  }

  const dest = new File(
    Paths.cache,
    `lan-migration-in-${params.ticket.sessionId}.bin`
  );

  const result = await lanTransport.pullFile({
    fileId: params.ticket.fileId,
    fileTicket: params.ticket.fileTicket,
    host: params.host,
    port: params.port,
    peerIdentityId: params.ticket.senderIdentityId,
    destinationUri: dest.uri,
  });

  const pulled = new File(result.localUri);
  const cipherBytes = pulled.bytesSync();
  const actualHash = sha256Hex(cipherBytes);
  if (params.ticket.fileHash && actualHash !== params.ticket.fileHash) {
    throw new Error('Migration blob hash mismatch');
  }

  const plain = utf8Decode(unwrapBytes(cipherBytes, params.ticket.wrapKey));
  const bundle = JSON.parse(plain) as MigrationBundle;
  if (bundle.version !== 1 || !Array.isArray(bundle.identities)) {
    throw new Error('Invalid migration bundle');
  }

  const nativeOutcome = await importMigrationBundle(params.db, bundle);
  return nativeOutcome ?? migrationImportOutcome(params.db, bundle);
}

export async function importMigrationBundle(
  db: SQLiteDatabase | null,
  bundle: MigrationBundle,
  onItemProgress?: (done: number, total: number) => void,
  localUris: Map<string, string> = new Map(),
  nativePlainFileUri?: string,
  sessionId?: string,
): Promise<MigrationImportOutcome | null> {
  if (nativePlainFileUri && sessionId) {
    const importedNatively = await repo.importMigrationBundleFromNativeFile(
      nativePlainFileUri,
      localUris,
      sessionId,
      (nativeDone, nativeTotal) => onItemProgress?.(nativeDone, nativeTotal),
    );
    if (importedNatively) {
      onItemProgress?.(1, 1);
      const value = importedNatively.outcome;
      if (!value || typeof value.identityCount !== 'number' || typeof value.messageCount !== 'number' ||
          !Array.isArray(value.importedIdentityIds) || !Array.isArray(value.importedNicknames)) {
        throw new Error('Native migration import returned an invalid result.');
      }
      return {
        identityCount: value.identityCount,
        messageCount: value.messageCount,
        activeIdentityId: typeof value.activeIdentityId === 'string' ? value.activeIdentityId : null,
        activeNickname: typeof value.activeNickname === 'string' ? value.activeNickname : null,
        importedIdentityIds: value.importedIdentityIds.filter((id): id is string => typeof id === 'string'),
        importedNicknames: value.importedNicknames.filter((nickname): nickname is string => typeof nickname === 'string'),
        preferredImportedIdentityId: typeof value.preferredImportedIdentityId === 'string' ? value.preferredImportedIdentityId : null,
      };
    }
  }
  if (Platform.OS === 'android') {
    throw new Error('Native migration import is unavailable; refusing the Expo SQLite fallback.');
  }
  if (!db) throw new Error('Migration database is unavailable.');
  const previousActiveId = await repo.getSetting(db, 'activeIdentityId');
  const preferredImported =
    bundle.identities.find((identity) =>
      identity.identityId === bundle.sourceActiveIdentityId && identity.status === 'active'
    )?.identityId ?? bundle.identities.find((identity) => identity.status === 'active')?.identityId;
  const total =
    bundle.identities.length +
    bundle.contacts.length +
    bundle.groups.length +
    bundle.groupMembers.length +
    bundle.conversations.length +
    bundle.messages.length +
    bundle.files.length +
    (bundle.fileTransfers?.length ?? 0) +
    (bundle.groupCryptoMeta?.length ?? 0) +
    (bundle.groupViewRecords?.length ?? 0) +
    (bundle.messageDeliveries?.length ?? 0) +
    (bundle.plazaSubscriptions?.length ?? 0) +
    (bundle.plazaMessages?.length ?? 0) +
    (bundle.plazaLikes?.length ?? 0);
  let done = 0;
  const tick = () => {
    done += 1;
    // Throttle UI updates on huge message sets.
    if (done === total || done % 25 === 0 || done <= 8) {
      onItemProgress?.(done, Math.max(1, total));
    }
  };

  const rosterImportedNatively = await repo.importMigrationCoreBatch(db, {
    identities: bundle.identities.map(({ privateKey: _privateKey, encPrivateKey: _encPrivateKey, ...identity }) => identity),
    contacts: bundle.contacts,
    groups: bundle.groups,
    groupMembers: bundle.groupMembers,
    conversations: bundle.conversations.map((conversation) => ({
      conversationId: conversation.conversationId,
      kind: conversation.kind ?? (conversation.groupId ? 'group' : 'p2p'),
      peerIdentityId: conversation.peerIdentityId ?? null,
      groupId: conversation.groupId ?? null,
      updatedAt: conversation.updatedAt,
      lastMessagePreview: conversation.lastMessagePreview ?? null,
      unreadCount: conversation.unreadCount ?? 0,
    })),
    groupCryptoMeta: bundle.groupCryptoMeta ?? [],
    groupViewRecords: bundle.groupViewRecords ?? [],
    files: bundle.files.map((file) => {
      const localUri = localUris.get(`shared:${file.fileId}`) ?? null;
      return { ...file, localUri, status: localUri ? 'completed' : file.status === 'completed' ? 'announced' : file.status };
    }),
    fileTransfers: (bundle.fileTransfers ?? []).map((transfer) => {
      const localUri = localUris.get(`chat:${transfer.fileId}`) ?? null;
      return { ...transfer, localUri, bytesTransferred: localUri ? transfer.fileSize : 0, status: localUri ? 'completed' : 'failed' };
    }),
  });
  if (rosterImportedNatively) {
    for (let i = 0; i < bundle.identities.length + bundle.contacts.length + bundle.groups.length + bundle.groupMembers.length + bundle.conversations.length + (bundle.groupCryptoMeta?.length ?? 0) + (bundle.groupViewRecords?.length ?? 0) + bundle.files.length + (bundle.fileTransfers?.length ?? 0); i++) tick();
  }

  if (!rosterImportedNatively) for (const identity of bundle.identities) {
    const { privateKey, encPrivateKey, ...row } = identity;
    await repo.insertIdentity(db, {
      ...row,
      // Do not resurrect accounts the user archived on the source device.
      status: identity.status,
    });
    tick();
  }

  await saveImportedSecrets({
    identities: bundle.identities,
    groups: bundle.groupSecrets ?? [],
    fileContentKeys: bundle.fileContentKeys ?? [],
  });

  // Keep the account that was active on this device before import. Only fall back to an
  // imported identity when there was no prior active account (fresh device / onboarding).
  if (previousActiveId) {
    const stillActive = await repo.getIdentity(db, previousActiveId);
    if (stillActive?.status === 'active') {
      await repo.setSetting(db, 'activeIdentityId', previousActiveId);
    } else {
      if (preferredImported) {
        await repo.setSetting(db, 'activeIdentityId', preferredImported);
      }
    }
  } else {
    if (preferredImported) {
      await repo.setSetting(db, 'activeIdentityId', preferredImported);
    }
  }

  if (!rosterImportedNatively) for (const contact of bundle.contacts) {
    await repo.upsertContact(db, contact);
    tick();
  }
  if (!rosterImportedNatively) for (const group of bundle.groups) {
    await repo.upsertGroup(db, group);
    tick();
  }
  if (!rosterImportedNatively) for (const member of bundle.groupMembers) {
    await repo.upsertGroupMember(db, member);
    tick();
  }
  if (!rosterImportedNatively) for (const meta of bundle.groupCryptoMeta ?? []) {
    await repo.importGroupCryptoMeta(db, meta);
    tick();
  }
  if (!rosterImportedNatively) for (const record of bundle.groupViewRecords ?? []) {
    await repo.importGroupViewRecord(db, record);
    tick();
  }
  if (!rosterImportedNatively) for (const conversation of bundle.conversations) {
    await repo.upsertConversation(db, {
      conversationId: conversation.conversationId,
      kind: conversation.kind ?? (conversation.groupId ? 'group' : 'p2p'),
      peerIdentityId: conversation.peerIdentityId ?? null,
      groupId: conversation.groupId ?? null,
      updatedAt: conversation.updatedAt,
      lastMessagePreview: conversation.lastMessagePreview ?? null,
      unreadCount: conversation.unreadCount ?? 0,
    });
    tick();
  }
  const importedDeliveries = bundle.messageDeliveries ?? [];
  const messageBatchSize = 100;
  for (let offset = 0; offset < Math.max(bundle.messages.length, importedDeliveries.length); offset += messageBatchSize) {
    const messages = bundle.messages.slice(offset, offset + messageBatchSize);
    const deliveries = importedDeliveries.slice(offset, offset + messageBatchSize);
    await repo.importMigrationMessageBatch(db, messages, deliveries);
    for (let i = 0; i < messages.length + deliveries.length; i++) tick();
  }
  if (!rosterImportedNatively) for (const file of bundle.files) {
    const localUri = localUris.get(`shared:${file.fileId}`) ?? null;
    await repo.upsertFile(db, {
      ...file,
      localUri,
      status: localUri ? 'completed' : file.status === 'completed' ? 'announced' : file.status,
    });
    tick();
  }
  if (!rosterImportedNatively) for (const transfer of bundle.fileTransfers ?? []) {
    const localUri = localUris.get(`chat:${transfer.fileId}`) ?? null;
    await repo.upsertFileTransfer(db, {
      ...transfer,
      localUri,
      bytesTransferred: localUri ? transfer.fileSize : 0,
      status: localUri ? 'completed' : 'failed',
    });
    tick();
  }
  await importPlazaMigration(db, bundle, new Set(bundle.identities.map((i) => i.identityId)), localUris, tick);
  onItemProgress?.(Math.max(1, total), Math.max(1, total));
  return null;
}

/** Retire source accounts only after an authenticated successful-import receipt.
 * Keep the old database and SecureStore keys for recovery; archived identities
 * cannot be selected or advertised by the app. Erasing old data is separate.
 */
export async function retireMigratedSource(
  db: SQLiteDatabase,
  exportedIdentityIds: string[]
): Promise<void> {
  if (exportedIdentityIds.length === 0) throw new Error('No imported identities to retire');
  if (await repo.retireMigratedSourceNative(db, exportedIdentityIds)) return;
  const activeId = await repo.getSetting(db, 'activeIdentityId');
  if (!activeId) {
    const statuses = await Promise.all(exportedIdentityIds.map((id) => repo.getIdentity(db, id)));
    if (statuses.every((identity) => identity?.status === 'archived')) return;
  }
  if (!activeId || !exportedIdentityIds.includes(activeId)) {
    throw new Error('Source identity changed during migration');
  }
  for (const identityId of exportedIdentityIds) {
    await repo.setIdentityStatus(db, identityId, 'archived');
  }
  await repo.setSetting(db, 'activeIdentityId', '');
}

async function migrationImportOutcome(
  db: SQLiteDatabase,
  bundle: MigrationBundle
): Promise<MigrationImportOutcome> {
  const activeIdentityId = await repo.getSetting(db, 'activeIdentityId');
  let activeNickname: string | null = null;
  if (activeIdentityId) {
    const identity = await repo.getIdentity(db, activeIdentityId);
    activeNickname = identity?.nickname ?? null;
  }
  return {
    identityCount: bundle.identities.length,
    messageCount: bundle.messages.length + (bundle.plazaMessages?.length ?? 0),
    activeIdentityId,
    activeNickname,
    importedIdentityIds: bundle.identities.map((i) => i.identityId),
    importedNicknames: bundle.identities.map((i) => i.nickname),
    preferredImportedIdentityId:
      bundle.identities.find((i) => i.identityId === bundle.sourceActiveIdentityId && i.status === 'active')?.identityId ??
      bundle.identities.find((i) => i.status === 'active')?.identityId ?? null,
  };
}
