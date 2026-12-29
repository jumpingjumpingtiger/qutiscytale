/**
 * agent.31 — chat file messages: E2E descriptor + QUIC bulk stream (ephemeral FK).
 */

import * as DocumentPicker from 'expo-document-picker';
import * as ImagePicker from 'expo-image-picker';
import { requireNativeModule } from 'expo';
import { Directory, File, Paths } from 'expo-file-system';
import type { SQLiteDatabase } from 'expo-sqlite';
import { Image as RnImage, Platform } from 'react-native';
import { sha256 as nobleSha256 } from '@noble/hashes/sha2.js';

import { repo } from '@/db/repository';
import { ensureIdentitySigningKeyAvailable, hasEncPrivateKey, signWithIdentityKey } from '@/db/secure-keys';
import { isGroupChannelOnline, isPeerOnline, PEER_DISCOVERY_ONLINE_MS, PEER_INBOUND_TRAFFIC_MS } from '@/services/channel-online';
import { isChatTargetBlocked } from '@/services/chat-blocks';
import { lanTransport } from '@/services/lan-transport';
import { receiptTokenForCiphertext, upsertDelivery } from '@/services/message-deliveries';
import { buildOutgoingChatFileDescriptorNative, completeOutgoingChatFileTransferNative, createOutgoingChatFileDraftNative, dispatchGroupFileFromNativeSession, dispatchP2pFileFromNativeSession, failOutgoingChatFileDraftNative, finalizeOutgoingChatFileDraftNative, flushNativeChatOutboxNow, getP2pSendTargetNative, persistOutgoingChatFileDraftNative, persistOutgoingGroupFileNative, persistOutgoingP2pFileNative, sealP2pFileDescriptorFromNativeSession, sendP2pMessageAndCommitNative, sendStoredMessageReceiptNative, updateChatFileProgressBatchNative, verifyAndCommitIncomingChatFileNative } from '@/services/native-chat-commit';
import { PROTOCOL_VERSION_ENCRYPTED, sealP2pBody } from '@/services/p2p-envelope';
import {
  p2pRatchetLaneKey,
  runRatchetDeliveryLane,
} from '@/services/ratchet-delivery-lane';
import type {
  ChatFileDescriptor,
  DiscoveredPeer,
  FileTransfer,
  Group,
  Message,
} from '@/types/models';
import { rememberImageAspect } from '@/utils/chat-image-aspect';
import type { ChatLayoutMeta } from '@/utils/chat-layout-meta';
import { toHex } from '@/utils/crypto';
import { diag } from '@/utils/diag';
import {
  buildGroupOrderId,
  createFileId,
  createGroupConversationId,
  createMessageId,
  hostBitsFromIp,
} from '@/utils/ids';

const ONE_DAY_MS = 24 * 60 * 60 * 1000;
const CHAT_FILE_PREFIX = '{"v":1';

async function flushOutboxAfterFileSend(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  discoveredPeers: DiscoveredPeer[];
  selfInstallationId?: string;
}): Promise<void> {
  if (Platform.OS === 'android' && await flushNativeChatOutboxNow() !== null) return;
  const { flushPendingOutbox } = await import('@/services/outbox');
  await flushPendingOutbox(params);
}

async function markOutgoingTransferCompleted(db: SQLiteDatabase, transfer: FileTransfer): Promise<void> {
  const updatedAt = Date.now();
  const native = await completeOutgoingChatFileTransferNative({
    fileId: transfer.fileId,
    fileSize: transfer.fileSize,
    updatedAt,
  });
  if (!native) {
    await repo.upsertFileTransfer(db, {
      ...transfer,
      status: 'completed',
      bytesTransferred: transfer.fileSize,
      updatedAt,
    });
  }
}

export type PickedChatDocument = {
  uri: string;
  name: string;
  mimeType?: string | null;
  size?: number | null;
  width?: number | null;
  height?: number | null;
};

/** System photo picker supplies Recent/Albums filtering and native multi-select. */
export async function pickChatMediaAssets(
  mediaTypes: ('images' | 'videos')[]
): Promise<PickedChatDocument[]> {
  const result = await ImagePicker.launchImageLibraryAsync({
    mediaTypes,
    allowsEditing: false,
    allowsMultipleSelection: true,
    selectionLimit: 0,
    quality: 1,
  });
  if (result.canceled) return [];
  return result.assets.map((asset, index) => ({
    uri: asset.uri,
    name:
      asset.fileName ??
      `${mediaTypes[0] === 'videos' ? 'video' : 'image'}-${Date.now()}-${index}`,
    mimeType: asset.mimeType,
    size: asset.fileSize,
    width: asset.width,
    height: asset.height,
  }));
}

/** Android native module owns the system picker launch and returns provider URIs directly. */
export async function pickChatAttachmentAssetsNative(
  action: 'gallery' | 'video_gallery' | 'audio' | 'file' | 'camera'
): Promise<PickedChatDocument[] | null> {
  if (Platform.OS !== 'android') return null;
  if (action === 'camera') await requireChatCameraPermission();
  const picker = requireNativeModule<{ pickChatAttachments: (action: string) => Promise<string> }>('ChatThread');
  const rows = JSON.parse(await picker.pickChatAttachments(action)) as PickedChatDocument[];
  return rows;
}

/** Android commits a native preview draft for every picked item, then returns while bounded native copy/hash/send work continues. */
export async function pickAndSendChatAttachmentsNative(
  action: 'gallery' | 'video_gallery' | 'audio' | 'file' | 'camera',
  conversationId: string,
  replyTo?: import('@/types/models').ChatReplyRef | null,
): Promise<number | null> {
  if (Platform.OS !== 'android') return null;
  if (action === 'camera') await requireChatCameraPermission();
  const native = requireNativeModule<{
    pickAndSendChatAttachments: (action: string, conversationId: string, replyToJson: string | null) => Promise<number>;
  }>('ChatThread');
  return native.pickAndSendChatAttachments(action, conversationId, replyTo ? JSON.stringify(replyTo) : null);
}

async function requireChatCameraPermission(): Promise<void> {
  const current = await ImagePicker.getCameraPermissionsAsync();
  if (current.granted) return;
  const permission = await ImagePicker.requestCameraPermissionsAsync();
  if (!permission.granted) throw new Error('Camera permission is required. Enable it in Android settings if permission was permanently denied.');
}

/** Open the system document picker only — callers release IME hold before send work. */
export async function pickChatDocumentAsset(
  type: string | string[] = '*/*'
): Promise<PickedChatDocument | null> {
  // Avoid a full cache copy up-front for large audio/video — we persist into
  // app storage ourselves and can paint the bubble from the picker URI first
  // (agent.65 §2).
  const result = await DocumentPicker.getDocumentAsync({
    // Return the provider URI immediately. We insert the optimistic chat row
    // first, then materialize content:// into app storage asynchronously.
    copyToCacheDirectory: false,
    multiple: false,
    type,
  });
  if (result.canceled || !result.assets?.[0]) return null;
  const asset = result.assets[0];
  return {
    uri: asset.uri,
    name: asset.name,
    mimeType: asset.mimeType,
    size: asset.size,
  };
}

/** Camera results are already app-readable file URIs and can use the file pipeline directly. */
export async function takeChatPhotoAsset(): Promise<PickedChatDocument | null> {
  const permission = await ImagePicker.requestCameraPermissionsAsync();
  if (!permission.granted) throw new Error('Camera permission is required');
  const result = await ImagePicker.launchCameraAsync({
    mediaTypes: ['images'],
    allowsEditing: false,
    quality: 1,
  });
  const asset = result.canceled ? null : result.assets?.[0];
  if (!asset) return null;
  return {
    uri: asset.uri,
    name: asset.fileName ?? `photo-${Date.now()}.jpg`,
    mimeType: asset.mimeType ?? 'image/jpeg',
    size: asset.fileSize,
    width: asset.width,
    height: asset.height,
  };
}

/** In-memory progress cache for UI (FK stays native-side per session). */
const progressCache = new Map<
  string,
  { bytes: number; total: number; status: FileTransfer['status']; localUri?: string | null; copying?: boolean }
>();

// The durable copy has a different URI from the picker cache file. Keep the
// visible outgoing image on its original pixels for this process; a cold start
// uses the durable URI from FileTransfer instead.
const outgoingPreviewUris = new Map<string, string>();

function rememberOutgoingImagePreview(fileId: string, mime: string, uri: string): void {
  if (!mime.startsWith('image/')) return;
  outgoingPreviewUris.set(fileId, uri);
  if (Platform.OS === 'android') {
    try {
      requireNativeModule<{ registerChatMediaPreview(fileId: string, uri: string): void }>('ChatThread')
        .registerChatMediaPreview(fileId, uri);
    } catch {
      // Native session can still load the durable URI after the file copy.
    }
  }
}

function rememberOutgoingVideoPreview(fileId: string, mime: string, uri: string): void {
  if (mime.startsWith('video/')) outgoingPreviewUris.set(fileId, uri);
  if (mime.startsWith('video/') && Platform.OS === 'android') {
    try {
      requireNativeModule<{ registerChatMediaPreview(fileId: string, uri: string): void }>('ChatThread')
        .registerChatMediaPreview(fileId, uri);
    } catch {
      // Native session can still load the durable URI after the file copy.
    }
  }
}

async function preloadOutgoingImage(mime: string, uri: string): Promise<void> {
  if (!mime.startsWith('image/') || Platform.OS !== 'android') return;
  try {
    await requireNativeModule<{ preloadImages(uris: string[], cacheIds: string[]): Promise<number> }>('ChatThread')
      .preloadImages([uri], ['']);
  } catch {
    // The cell still decodes the URI itself if the native cache is unavailable.
  }
}

let pullInFlight = new Set<string>();

/** Keep a small bound: parallel QUIC streams improve multi-image arrival without unbounded contention. */
const MAX_CHAT_FILE_PULL_CONCURRENCY = 3;

type PullJob = {
  key: string;
  enqueuedAt: number;
  params: {
    db: SQLiteDatabase;
    desc: ChatFileDescriptor;
    selfIdentityId: string;
    messageId: string;
    peerIdentityId: string;
    discoveredPeers: DiscoveredPeer[];
  };
};

const pullQueue: PullJob[] = [];
const pullQueuedKeys = new Set<string>();
let pullActiveCount = 0;

type NativeChatFilePullScheduler = {
  enqueueChatFilePull: (raw: string) => Promise<string>;
  enqueueChatFilePullBatch: (raw: string) => Promise<string>;
  recoverPendingChatFilePullJobs: (ownerIdentityId: string) => Promise<string>;
  completeChatFilePull: (fileId: string) => Promise<string>;
};
const nativePullScheduler = Platform.OS === 'android'
  ? requireNativeModule<NativeChatFilePullScheduler>('ChatThread')
  : null;
/** Set by bindChatFileProgressListener — nudge React after pull settle. */
let chatFileUiNudge: (() => void) | null = null;
const chatFileUiListeners = new Set<() => void>();

function nudgeChatFileUi(): void {
  chatFileUiNudge?.();
  for (const listener of chatFileUiListeners) {
    try {
      listener();
    } catch {
      // ignore subscriber errors
    }
  }
}

/** ChatFileBubble subscribes so hydrate/send updates re-render without full inbox reload. */
export function subscribeChatFileUi(listener: () => void): () => void {
  chatFileUiListeners.add(listener);
  return () => {
    chatFileUiListeners.delete(listener);
  };
}

export function getChatFileProgress(fileId: string): {
  bytes: number;
  total: number;
  status?: FileTransfer['status'];
  localUri?: string | null;
  previewUri?: string | null;
  copying?: boolean;
} | null {
  const progress = progressCache.get(fileId);
  return progress ? { ...progress, previewUri: outgoingPreviewUris.get(fileId) } : null;
}

export function noteChatFileLocal(fileId: string, localUri: string, fileSize: number): void {
  const prev = progressCache.get(fileId);
  progressCache.set(fileId, {
    bytes: prev?.bytes ?? fileSize,
    total: prev?.total ?? fileSize,
    status: prev?.status ?? 'completed',
    localUri,
  });
}

/** Hydrate UI cache from DB (after reload / list messages). */
export async function hydrateChatFileProgress(
  db: SQLiteDatabase | null,
  messageIds: string[]
): Promise<void> {
  if (messageIds.length === 0) return;
  let any = false;
  for (const messageId of messageIds) {
    const row = await repo.getFileTransferByMessageNative(messageId) ??
      (db ? await repo.getFileTransferByMessage(db, messageId) : null);
    if (!row) continue;
    any = true;
    progressCache.set(row.fileId, {
      bytes: row.bytesTransferred,
      total: row.fileSize,
      status: row.status,
      localUri: row.localUri,
    });
  }
  if (any) nudgeChatFileUi();
}

/** Persist picker/cache URI into app documents so previews survive reopen. */
async function persistOutgoingChatFile(
  assetUri: string,
  desc: ChatFileDescriptor
): Promise<string> {
  const src = new File(assetUri);
  const dest = chatFileDest(desc);
  if (src.uri !== dest.uri && dest.exists) {
    try {
      dest.delete();
    } catch {
      // overwrite via copy
    }
  }
  if (src.uri !== dest.uri) await src.copy(dest);
  if (!dest.exists || (dest.size ?? -1) !== desc.fileSize) {
    throw new Error(`Could not persist selected file (${dest.size ?? -1}/${desc.fileSize} bytes)`);
  }
  return dest.uri;
}

/**
 * Stream copy with byte progress so the bubble can show % while large
 * audio/video land in app storage (agent.65 §2). Falls back to sync copy.
 */
async function persistOutgoingChatFileWithProgress(
  assetUri: string,
  desc: ChatFileDescriptor,
  onProgress: (bytes: number, total: number) => void
): Promise<string> {
  const src = new File(assetUri);
  const dest = chatFileDest(desc);
  if (src.uri === dest.uri) {
    onProgress(desc.fileSize, desc.fileSize);
    if (!dest.exists || (dest.size ?? -1) !== desc.fileSize) {
      throw new Error(`Selected file is not ready (${dest.size ?? -1}/${desc.fileSize} bytes)`);
    }
    return dest.uri;
  }
  if (dest.exists) {
    try {
      dest.delete();
    } catch {
      // overwrite via stream when deletion is unavailable
    }
  }
  const total = Math.max(desc.fileSize || src.size || 0, 1);
  const readable = src.readableStream();
  if (!readable || typeof (dest as { writableStream?: () => WritableStream }).writableStream !== 'function') {
    const uri = await persistOutgoingChatFile(assetUri, desc);
    onProgress(total, total);
    return uri;
  }
  const writer = (dest as unknown as { writableStream: () => WritableStream }).writableStream().getWriter();
  const reader = readable.getReader();
  let bytes = 0;
  // File streams may yield tens of thousands of chunks. Forwarding every
  // chunk into React forces the whole native message map to be rebuilt for
  // each one; report at most 4 times per second.
  let lastReportedAt = 0;
  const reportProgress = (nextBytes: number, force = false) => {
    const now = Date.now();
    // Progress is shared with the active chat screen. A changed integer
    // percentage is not a reason to rebuild the native message rows sooner
    // than the UI can visibly update (large videos can otherwise emit dozens
    // of React updates per second and starve back/gesture handling).
    if (!force && now - lastReportedAt < 250) return;
    lastReportedAt = now;
    onProgress(nextBytes, total);
  };
  reportProgress(0, true);
  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      if (value?.length) {
        await writer.write(value);
        bytes += value.length;
        reportProgress(Math.min(bytes, total));
      }
    }
    await writer.close();
  } catch (error) {
    try {
      await writer.abort(error);
    } catch {
      // ignore
    }
    throw error;
  } finally {
    reader.releaseLock();
  }
  if (!dest.exists || (dest.size ?? -1) !== desc.fileSize) {
    throw new Error(`Could not persist selected file (${dest.size ?? -1}/${desc.fileSize} bytes)`);
  }
  reportProgress(total, true);
  return dest.uri;
}

export function parseChatFileDescriptor(plaintext: string | null | undefined): ChatFileDescriptor | null {
  if (!plaintext?.startsWith(CHAT_FILE_PREFIX)) return null;
  try {
    const parsed = JSON.parse(plaintext) as ChatFileDescriptor;
    if (parsed?.v !== 1 || !parsed.fileId || !parsed.fileName) return null;
    return parsed;
  } catch {
    return null;
  }
}

/** Probe intrinsic pixels before send so peers can size the bubble before download. */
async function probeImagePixelSize(uri: string): Promise<{ w: number; h: number } | null> {
  if (Platform.OS === 'android') {
    try {
      const native = requireNativeModule<{
        probeImageDimensions(uri: string): Promise<{ width: number; height: number } | null>;
      }>('ChatThread');
      const dimensions = await native.probeImageDimensions(uri);
      if (dimensions && dimensions.width > 0 && dimensions.height > 0) {
        return { w: dimensions.width, h: dimensions.height };
      }
      return null;
    } catch {
      // Android image metadata must stay on the native path. A missing native
      // implementation is a non-fatal geometry miss, never an RN fallback.
      return null;
    }
  }
  return new Promise((resolve) => {
    RnImage.getSize(
      uri,
      (w, h) => resolve(w > 0 && h > 0 ? { w, h } : null),
      () => resolve(null)
    );
  });
}

async function resolveMediaPixelSize(
  asset: PickedChatDocument,
  mime: string
): Promise<{ w: number; h: number } | null> {
  if ((asset.width ?? 0) > 0 && (asset.height ?? 0) > 0) {
    return { w: asset.width!, h: asset.height! };
  }
  if (mime.startsWith('image/')) return probeImagePixelSize(asset.uri);
  if (mime.startsWith('video/') && Platform.OS === 'android') {
    try {
      const native = requireNativeModule<{
        probeVideoDimensions(uri: string): Promise<{ width: number; height: number } | null>;
      }>('ChatThread');
      const dimensions = await native.probeVideoDimensions(asset.uri);
      if (dimensions && dimensions.width > 0 && dimensions.height > 0) {
        return { w: dimensions.width, h: dimensions.height };
      }
    } catch {
      // Legacy/unsupported videos retain the native fixed-height placeholder.
    }
  }
  return null;
}

/**
 * Seed layout meta + aspect cache from a file descriptor (send or receive).
 * Geometry travels with the message; pixels fill later (Telegram-style).
 */
export function layoutMetaFromFileDescriptor(desc: ChatFileDescriptor): ChatLayoutMeta | null {
  if (!(desc.w && desc.h && desc.w > 0 && desc.h > 0)) return null;
  if (desc.mime.startsWith('image/')) {
    rememberImageAspect(desc.fileId, null, desc.w / desc.h);
  }
  return { v: 1, w: desc.w, ih: desc.h };
}

export function formatChatFilePreview(desc: ChatFileDescriptor): string {
  const icon = desc.mime.startsWith('image/')
    ? '🖼'
    : desc.mime.startsWith('video/')
      ? '🎬'
      : '📎';
  return `${icon} ${desc.fileName}`;
}

async function buildOutgoingDescriptor(params: {
  fileId: string; fileName: string; fileSize: number; fileHash: string; mime: string;
  width?: number; height?: number; replyTo?: ChatFileDescriptor['replyTo'] | null;
}): Promise<{ descriptor: ChatFileDescriptor; preview: string }> {
  const native = await buildOutgoingChatFileDescriptorNative(params);
  if (native) return native;
  const descriptor: ChatFileDescriptor = {
    v: 1, fileId: params.fileId, fileName: params.fileName, fileSize: params.fileSize,
    fileHash: params.fileHash, hashAlg: 'sha256', mime: params.mime,
    ...(params.width && params.height ? { w: params.width, h: params.height } : {}),
    ...(params.replyTo ? { replyTo: params.replyTo } : {}),
  };
  return { descriptor, preview: formatChatFilePreview(descriptor) };
}

function guessMime(name: string): string {
  const lower = name.toLowerCase();
  if (lower.endsWith('.jpg') || lower.endsWith('.jpeg')) return 'image/jpeg';
  if (lower.endsWith('.png')) return 'image/png';
  if (lower.endsWith('.gif')) return 'image/gif';
  if (lower.endsWith('.webp')) return 'image/webp';
  if (lower.endsWith('.mp4')) return 'video/mp4';
  if (lower.endsWith('.mov')) return 'video/quicktime';
  if (lower.endsWith('.pdf')) return 'application/pdf';
  return 'application/octet-stream';
}

/**
 * Some Android document providers report a generic MIME for known media
 * extensions. Prefer the filename's concrete media type in that case so video
 * dimension probing runs before the message is first rendered.
 */
function resolveChatFileMime(asset: PickedChatDocument): string {
  const provided = asset.mimeType?.trim().toLowerCase();
  const guessed = guessMime(asset.name);
  const guessedFamily = guessed.split('/')[0];
  if (
    ['image', 'video', 'audio'].includes(guessedFamily) &&
    !provided?.startsWith(`${guessedFamily}/`)
  ) {
    return guessed;
  }
  return provided ?? guessed;
}

/** Incremental hash: never load a large attachment into the Hermes heap. */
async function hashFileWithSize(file: File): Promise<{ hash: string; size: number }> {
  const digest = nobleSha256.create();
  const reader = file.readableStream().getReader();
  let size = 0;
  let nextYieldAt = 2 * 1024 * 1024;
  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      if (value?.length) {
        digest.update(value);
        size += value.length;
        // Hashing is incremental but the stream may resolve immediately for
        // local media. Yield periodically so a large video cannot monopolize
        // the JS thread and make the Chat back gesture appear frozen.
        if (size >= nextYieldAt) {
          nextYieldAt = size + 2 * 1024 * 1024;
          await new Promise<void>((resolve) => setTimeout(resolve, 0));
        }
      }
    }
    return { hash: toHex(digest.digest()), size };
  } finally {
    reader.releaseLock();
  }
}

async function hashFile(file: File): Promise<string> {
  return (await hashFileWithSize(file)).hash;
}

function chatFileDest(desc: ChatFileDescriptor): File {
  const safeName = desc.fileName.replace(/[^\w.\-]+/g, '_').slice(0, 80) || 'file.bin';
  const dir = new Directory(Paths.document, 'LanLocalChat', 'chat-files');
  if (Platform.OS !== 'android') {
    try {
      if (!dir.exists) {
        dir.create({ intermediates: true, idempotent: true });
      }
    } catch {
      // best-effort on non-Android platforms
    }
  }
  return new File(dir, `${desc.fileId}-${safeName}`);
}

type NativeCopyEvent = { fileId: string; bytes: number; total: number };
let nativeCopyEventsReady = false;

function ensureNativeCopyProgressListener(): void {
  if (nativeCopyEventsReady || Platform.OS !== 'android') return;
  const native = requireNativeModule<{
    addListener: (event: string, listener: (event: NativeCopyEvent) => void) => { remove: () => void };
  }>('ChatThread');
  native.addListener('onChatFileCopyProgress', (event) => {
    const previous = progressCache.get(event.fileId);
    if (!previous) return;
    progressCache.set(event.fileId, {
      ...previous,
      bytes: Math.max(0, event.bytes),
      total: Math.max(0, event.total),
      copying: true,
      localUri: null,
    });
    nudgeChatFileUi();
  });
  nativeCopyEventsReady = true;
}

/** Copy any selected attachment directly into durable app storage with progress. */
async function copyPickedAssetToChatStorage(
  asset: PickedChatDocument,
  desc: ChatFileDescriptor,
  onProgress: (bytes: number, total: number) => void,
): Promise<{ localUri: string; fileSize: number; fileHash?: string }> {
  const dest = chatFileDest(desc);
  const report = (bytes: number, total: number) => {
    const safeTotal = Math.max(0, total);
    progressCache.set(desc.fileId, {
      bytes: Math.max(0, bytes),
      total: safeTotal,
      status: 'descriptor_pending',
      localUri: null,
      copying: true,
    });
    onProgress(bytes, safeTotal);
    nudgeChatFileUi();
  };

  if (Platform.OS === 'android') {
    ensureNativeCopyProgressListener();
    const native = requireNativeModule<{
      materializeAndHashChatFile: (
        uri: string,
        destinationUri: string,
        fileId: string
      ) => Promise<{ localUri: string; fileSize: number; fileHash: string }>;
    }>('ChatThread');
    const result = await native.materializeAndHashChatFile(asset.uri, dest.uri, desc.fileId);
    desc.fileSize = result.fileSize;
    return result;
  }

  const source = new File(asset.uri);
  desc.fileSize = asset.size ?? source.size ?? 0;
  const localUri = await persistOutgoingChatFileWithProgress(asset.uri, desc, report);
  return { localUri, fileSize: desc.fileSize };
}

async function announceChatFileNative(params: {
  fileId: string;
  localUri: string;
  fileName: string;
  fileSize: number;
  fileHash: string;
}): Promise<void> {
  if (!lanTransport.isNativeAvailable()) return;
  const expiredAt = Date.now() + 30 * ONE_DAY_MS;
  await lanTransport.announceFile({
    fileId: params.fileId,
    fileTicket: params.fileId,
    localUri: params.localUri,
    fileName: params.fileName,
    fileSize: params.fileSize,
    fileHash: params.fileHash,
    expiredAt,
  });
}

export async function sendChatFileMessage(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  selfInstallationId: string;
  peerIdentityId: string;
  conversationId: string;
  discoveredPeers?: DiscoveredPeer[];
  replyTo?: import('@/types/models').ChatReplyRef | null;
  /** When set, skip DocumentPicker (composer already picked + released IME hold). */
  asset?: PickedChatDocument;
  /** Paint the optimistic bubble before any file I/O starts. */
  onEarlyShow?: (message: Message) => void;
}): Promise<Message | null> {
  const selectedAsset = params.asset ?? (await pickChatDocumentAsset());
  if (!selectedAsset) return null;
  const mime = resolveChatFileMime(selectedAsset);
  const nativeDraft = await createOutgoingChatFileDraftNative({
    conversationId: params.conversationId,
    sourceUri: selectedAsset.uri,
    fileName: selectedAsset.name,
    mime,
    fileSize: selectedAsset.size ?? 0,
    ...(selectedAsset.width && selectedAsset.height ? { width: selectedAsset.width, height: selectedAsset.height } : {}),
    replyTo: params.replyTo,
  });
  if (Platform.OS === 'android' && !nativeDraft) {
    throw new Error('Android native outgoing chat-file draft was not created.');
  }
  const [fileId, messageId] = nativeDraft
    ? [nativeDraft.transfer.fileId, nativeDraft.message.messageId]
    : await Promise.all([createFileId(), createMessageId()]);
  const createdAt = nativeDraft?.message.createdAt ?? Date.now();
  const orderId = nativeDraft?.message.orderId ?? `${createdAt}`;
  // Keep the picker URI for immediate preview. No file copy, metadata probe,
  // hash, or file-size stat is allowed to delay insertion of the chat row.
  const asset = selectedAsset;
  const fileSize = selectedAsset.size ?? 0;
  // Render the picker URI immediately; geometry probing and pixel decode run
  // after insertion and must never gate the first visible row.
  rememberOutgoingImagePreview(fileId, mime, selectedAsset.uri);
  rememberOutgoingVideoPreview(fileId, mime, selectedAsset.uri);
  progressCache.set(fileId, {
    bytes: 0,
    total: Math.max(fileSize, 1),
    status: 'descriptor_pending',
    localUri: null,
  });
  // Picker-provided dimensions are free; anything requiring I/O is deferred.
  const mediaSize = selectedAsset.width && selectedAsset.height
    ? { w: selectedAsset.width, h: selectedAsset.height }
    : null;

  const earlyBuilt = nativeDraft
    ? { descriptor: JSON.parse(nativeDraft.message.plaintext ?? '{}') as ChatFileDescriptor, preview: nativeDraft.preview }
    : await buildOutgoingDescriptor({
      fileId, fileName: asset.name, fileSize, fileHash: '0'.repeat(64), mime,
      ...(mediaSize ? { width: mediaSize.w, height: mediaSize.h } : {}), replyTo: params.replyTo,
    });
  const earlyDescriptor = earlyBuilt.descriptor;
  const earlyMessage: Message = nativeDraft?.message ?? {
    messageId,
    conversationId: params.conversationId,
    groupId: null,
    groupEpoch: null,
    orderId,
    messageType: 'file',
    messageFrom: params.selfIdentityId,
    messageTo: params.peerIdentityId,
    senderIdentityId: params.selfIdentityId,
    senderInstallationId: params.selfInstallationId,
    plaintext: JSON.stringify(earlyDescriptor),
    ciphertext: '',
    createdAt,
    deliveryStatus: 'pending',
    isOutgoing: true,
    layoutMeta: layoutMetaFromFileDescriptor(earlyDescriptor),
  };
  const draftTransfer: FileTransfer = nativeDraft?.transfer ?? {
    fileId, messageId, fileName: earlyDescriptor.fileName, fileSize, fileHash: earlyDescriptor.fileHash,
    mime, localUri: null, bytesTransferred: 0, status: 'descriptor_pending', direction: 'outgoing',
    peerIdentityId: params.peerIdentityId, groupId: null, createdAt, updatedAt: createdAt,
  };
  const draftPersisted = nativeDraft ? true : await persistOutgoingChatFileDraftNative({
    message: earlyMessage, transfer: draftTransfer, preview: earlyBuilt.preview,
  });
  if (!draftPersisted && await isChatTargetBlocked(params.db, params.selfIdentityId, 'peer', params.peerIdentityId)) {
    throw new Error('This person is blocked. Unblock them before sending files.');
  }
  try {
  params.onEarlyShow?.(earlyMessage);
  nudgeChatFileUi();
  let earlyRowFinalized = false;

  const mediaSizePromise = mediaSize
    ? Promise.resolve(mediaSize)
    : mime.startsWith('image/')
      ? resolveMediaPixelSize(selectedAsset, mime)
      : Promise.resolve(null);

  // Start independent preview work after the bubble is already visible.
  void preloadOutgoingImage(mime, selectedAsset.uri);
  if (!mediaSize) {
    void mediaSizePromise.then(async (size) => {
      if (!size || earlyRowFinalized) return;
      earlyDescriptor.w = size.w;
      earlyDescriptor.h = size.h;
      const updatedDescriptor = (await buildOutgoingDescriptor({
        fileId, fileName: asset.name, fileSize, fileHash: '0'.repeat(64), mime,
        width: size.w, height: size.h, replyTo: params.replyTo,
      })).descriptor;
      params.onEarlyShow?.({
        ...earlyMessage,
        plaintext: JSON.stringify(updatedDescriptor),
        layoutMeta: layoutMetaFromFileDescriptor(updatedDescriptor),
      });
    });
  }
  const persisted = await copyPickedAssetToChatStorage(asset, earlyDescriptor, () => {});
  const localUri = persisted.localUri;
  progressCache.set(fileId, {
    bytes: persisted.fileSize,
    total: persisted.fileSize,
    status: 'descriptor_pending',
    localUri,
    copying: false,
  });
  nudgeChatFileUi();
  const { hash: fileHash, size: actualFileSize } = persisted.fileHash
    ? { hash: persisted.fileHash, size: persisted.fileSize }
    : await hashFileWithSize(new File(localUri));
  await mediaSizePromise;
  const nativeFinal = await finalizeOutgoingChatFileDraftNative({
    fileId,
    localUri,
    fileSize: actualFileSize,
    fileHash,
    ...(earlyDescriptor.w && earlyDescriptor.h ? { width: earlyDescriptor.w, height: earlyDescriptor.h } : {}),
  });
  if (Platform.OS === 'android' && !nativeFinal) {
    throw new Error('Android native outgoing chat-file draft was not finalized.');
  }
  if (nativeFinal) {
    earlyRowFinalized = true;
    const { message, transfer } = nativeFinal;
    if (!nativeFinal.nativeAnnounced) {
      await markOutgoingTransferCompleted(params.db, transfer);
      await announceChatFileNative({ fileId, localUri, fileName: transfer.fileName, fileSize: transfer.fileSize, fileHash: transfer.fileHash });
      await dispatchP2pFileFromNativeSession(messageId);
    }
    progressCache.set(fileId, { bytes: transfer.fileSize, total: transfer.fileSize, status: 'completed', localUri });
    nudgeChatFileUi();
    params.onEarlyShow?.(message);
    return message;
  }
  const finalBuilt = await buildOutgoingDescriptor({
    fileId, fileName: asset.name, fileSize: actualFileSize, fileHash, mime,
    ...(earlyDescriptor.w && earlyDescriptor.h ? { width: earlyDescriptor.w, height: earlyDescriptor.h } : {}),
    replyTo: params.replyTo,
  });
  const descriptor = finalBuilt.descriptor;
  const bodyJson = JSON.stringify(descriptor);
  const preview = finalBuilt.preview;

  const nativeSendTarget = await getP2pSendTargetNative(params.selfIdentityId, params.peerIdentityId);
  if (nativeSendTarget?.blocked) {
    throw new Error('This person is blocked. Unblock them before sending files.');
  }
  const contact = nativeSendTarget
    ? nativeSendTarget.contact
    : await repo.getContact(params.db, params.peerIdentityId);
  if (!contact || contact.status !== 'accepted') {
    throw new Error('Formal P2P messages require an accepted contact');
  }

  let wireCiphertext = bodyJson;
  let protocolVersion = 1;
  let nativeDescriptorSealed = false;
  if (Platform.OS === 'android') {
    if (contact.encPublicKey && await hasEncPrivateKey(params.selfIdentityId)) {
      try {
        const { ensureP2pSession } = await import('@/services/p2p-session');
        await ensureP2pSession({
          db: params.db,
          selfIdentityId: params.selfIdentityId,
          peerIdentityId: params.peerIdentityId,
          peerEncPublicKey: contact.encPublicKey,
        });
      } catch {
        // The native sealer can still use the established pre-key fallback if
        // no durable ratchet can be adopted from legacy SecureStore.
      }
    }
    try {
      const nativeWire = await sealP2pFileDescriptorFromNativeSession({
        conversationId: params.conversationId,
        messageId,
        orderId,
        createdAt,
        plaintext: bodyJson,
      });
      if (nativeWire) {
        wireCiphertext = nativeWire.ciphertext;
        protocolVersion = nativeWire.protocolVersion;
        nativeDescriptorSealed = true;
      }
    } catch {
      // Preserve the established JS compatibility sealer below.
    }
  }
  if (!nativeDescriptorSealed && contact.encPublicKey) {
    const { ensureP2pSession, sessionSeal, sessionSealP2pContentWire } = await import('@/services/p2p-session');
    if (await hasEncPrivateKey(params.selfIdentityId)) {
      try {
        const session = await ensureP2pSession({
          db: params.db,
          selfIdentityId: params.selfIdentityId,
          peerIdentityId: params.peerIdentityId,
          peerEncPublicKey: contact.encPublicKey,
        });
        const nativeWire = await sessionSealP2pContentWire({
          db: params.db,
          session,
          messageId,
          conversationId: params.conversationId,
          plaintext: bodyJson,
        });
        if (nativeWire) {
          wireCiphertext = nativeWire.ciphertext;
          protocolVersion = nativeWire.protocolVersion;
        } else {
          const sealedInner = JSON.stringify({
            innerType: 'p2p_content',
            body: bodyJson,
            messageId,
            conversationId: params.conversationId,
          });
          const { sealed, dhPub, n, pn } = await sessionSeal({
            db: params.db,
            session,
            plaintext: sealedInner,
            aad: params.selfIdentityId,
          });
          wireCiphertext = JSON.stringify({
            h: {
              magic: 'qc1',
              protocolVersion: 2,
              outerType: 'session',
              fromIdentityId: params.selfIdentityId,
              ratchetDhPub: dhPub,
              ratchetN: n,
              ratchetPn: pn,
            },
            b: sealed,
          });
          protocolVersion = PROTOCOL_VERSION_ENCRYPTED;
        }
      } catch {
        wireCiphertext = await sealP2pBody({
          fromIdentityId: params.selfIdentityId,
          recipientEncPublicKey: contact.encPublicKey,
          inner: {
            innerType: 'p2p_content',
            body: bodyJson,
            messageId,
            conversationId: params.conversationId,
          },
        });
        protocolVersion = PROTOCOL_VERSION_ENCRYPTED;
      }
    }
  }

  const digest = `${messageId}|${params.conversationId}|${wireCiphertext}|${createdAt}`;

  const message: Message = {
    ...earlyMessage,
    plaintext: bodyJson,
    ciphertext: wireCiphertext,
  };
  earlyRowFinalized = true;

  const now = Date.now();
  const transfer: FileTransfer = {
    fileId,
    messageId,
    fileName: descriptor.fileName,
    fileSize: descriptor.fileSize,
    fileHash: descriptor.fileHash,
    mime: descriptor.mime,
    localUri,
    bytesTransferred: descriptor.fileSize,
    status: 'descriptor_pending',
    direction: 'outgoing',
    peerIdentityId: params.peerIdentityId,
    groupId: null,
    createdAt: now,
    updatedAt: now,
  };

  const nativelyPersisted = await persistOutgoingP2pFileNative({
    messageId,
    fileId,
    conversationId: params.conversationId,
    selfIdentityId: params.selfIdentityId,
    peerIdentityId: params.peerIdentityId,
    selfInstallationId: params.selfInstallationId,
    orderId,
    plaintext: bodyJson,
    ciphertext: wireCiphertext,
    preview,
    receiptToken: receiptTokenForCiphertext(wireCiphertext),
    createdAt,
    deliveryStatus: message.deliveryStatus,
    layoutMeta: JSON.stringify(message.layoutMeta ?? null),
    transfer,
  });
  if (!nativelyPersisted) {
    await repo.insertMessage(params.db, message);
    await repo.upsertFileTransfer(params.db, transfer);
    await upsertDelivery(params.db, {
      messageId,
      recipientIdentityId: params.peerIdentityId,
      status: 'pending',
      reasonCode: null,
      attemptCount: 0,
      lastAttemptAt: null,
      nextAttemptAt: null,
      backfill: false,
      receiptToken: receiptTokenForCiphertext(wireCiphertext),
      createdAt,
    });
    await repo.upsertConversation(params.db, {
      conversationId: params.conversationId,
      kind: 'p2p',
      peerIdentityId: params.peerIdentityId,
      groupId: null,
      updatedAt: createdAt,
      lastMessagePreview: preview,
      unreadCount: 0,
    });
  }

  await announceChatFileNative({
    fileId,
    localUri,
    fileName: descriptor.fileName,
    fileSize: descriptor.fileSize,
    fileHash: descriptor.fileHash,
  });

  progressCache.set(fileId, {
    bytes: descriptor.fileSize,
    total: descriptor.fileSize,
    status: 'descriptor_pending',
    localUri,
  });
  nudgeChatFileUi();

  const peers = params.discoveredPeers ?? [];
  const peerOnline = isPeerOnline(params.peerIdentityId, peers, contact.publicKey);
  const nativeDispatched = nativelyPersisted && Platform.OS === 'android'
    ? await dispatchP2pFileFromNativeSession(messageId)
    : false;
  if (peerOnline && !nativeDispatched) {
    try {
      await runRatchetDeliveryLane(
        p2pRatchetLaneKey(params.selfIdentityId, params.peerIdentityId),
        async () => {
          const peerIdentityId = params.peerIdentityId.trim().toLowerCase();
          const peerPublicKey = contact.publicKey.trim().toLowerCase();
          const nativeLivePeers = lanTransport.getLiveOutboxPeers<DiscoveredPeer>(
            Date.now(), PEER_DISCOVERY_ONLINE_MS, PEER_INBOUND_TRAFFIC_MS,
          );
          const peerDirectory = nativeLivePeers ?? peers;
          const peer = peerDirectory.find(
            (candidate) =>
              candidate.identityId.trim().toLowerCase() === peerIdentityId ||
              (peerPublicKey && candidate.publicKey.trim().toLowerCase() === peerPublicKey)
          );
          if (!await ensureIdentitySigningKeyAvailable(params.selfIdentityId)) {
            throw new Error('Missing private key for active identity');
          }
          const nativePayload = await lanTransport.prepareP2pDeliveryEnvelope({
            selfIdentityId: params.selfIdentityId,
            peerIdentityId: params.peerIdentityId,
            conversationId: params.conversationId,
            messageId,
            orderId,
            messageType: 'file',
            messageFrom: params.selfIdentityId,
            senderInstallationId: params.selfInstallationId,
            createdAt,
            ciphertext: wireCiphertext,
            protocolVersion,
          });
          const payload = nativePayload ?? {
            protocolVersion,
            messageId,
            conversationId: params.conversationId,
            orderId,
            messageType: 'file' as const,
            messageFrom: params.selfIdentityId,
            messageTo: params.peerIdentityId,
            senderIdentityId: params.selfIdentityId,
            senderInstallationId: params.selfInstallationId,
            createdAt,
            nonce: messageId,
            ciphertext: wireCiphertext,
            messageDigest: digest,
            sendSignature: await signWithIdentityKey(params.selfIdentityId, digest),
          };
          const nativeStatus = await sendP2pMessageAndCommitNative({
            peerIdentityId: params.peerIdentityId,
            host: peer?.host,
            port: peer?.port,
            payload,
            messageId,
            attemptCount: 1,
          });
          let committedStatus = nativeStatus;
          if (nativeStatus === undefined) {
            if (peer?.host && peer.port > 0) await lanTransport.connectPeer(peer.identityId, peer.host, peer.port);
            await lanTransport.sendP2pMessage({
              peerIdentityId: params.peerIdentityId,
              host: peer?.host,
              port: peer?.port,
              payload,
            });
            committedStatus = await repo.commitP2pSendSuccess({
              db: params.db,
              messageId,
              recipientIdentityId: params.peerIdentityId,
              attemptCount: 1,
              now: Date.now(),
            });
          }
          if (committedStatus === null) {
            await upsertDelivery(params.db, {
              messageId,
              recipientIdentityId: params.peerIdentityId,
              status: 'sent',
              reasonCode: null,
              attemptCount: 1,
              lastAttemptAt: Date.now(),
              nextAttemptAt: null,
              backfill: false,
              createdAt,
            });
            await repo.updateMessageStatus(params.db, messageId, 'sent');
          }
          message.deliveryStatus = committedStatus === 'delivered' ? 'delivered' : 'sent';
          await markOutgoingTransferCompleted(params.db, transfer);
          progressCache.set(fileId, {
        bytes: descriptor.fileSize,
        total: descriptor.fileSize,
        status: 'completed',
        localUri,
          });
        }
      );
    } catch {
      // outbox will retry descriptor
    }
  } else {
    await markOutgoingTransferCompleted(params.db, transfer);
    progressCache.set(fileId, {
      bytes: descriptor.fileSize,
      total: descriptor.fileSize,
      status: 'completed',
      localUri,
    });
  }

  return message;
  } catch (error) {
    await failOutgoingChatFileDraftNative(messageId, fileId).catch(() => false);
    const previous = progressCache.get(fileId);
    progressCache.set(fileId, { bytes: previous?.bytes ?? 0, total: previous?.total ?? Math.max(fileSize, 1), status: 'failed', localUri: previous?.localUri ?? null });
    nudgeChatFileUi();
    throw error;
  }
}

export async function sendGroupChatFileMessage(params: {
  onPersisted?: (message: Message) => void;
  discoveryOn?: boolean;
  db: SQLiteDatabase;
  group: Group;
  selfIdentityId: string;
  selfInstallationId: string;
  currentIp: string | null;
  discoveredPeers?: DiscoveredPeer[];
  contacts?: import('@/types/models').Contact[];
  replyTo?: import('@/types/models').ChatReplyRef | null;
  /** When set, skip DocumentPicker (composer already picked + released IME hold). */
  asset?: PickedChatDocument;
}): Promise<Message | null> {
  const selectedAsset = params.asset ?? (await pickChatDocumentAsset());
  if (!selectedAsset) return null;
  const mime = resolveChatFileMime(selectedAsset);
  const asset = selectedAsset;
  const fileSize = selectedAsset.size ?? 0;
  const conversationId = createGroupConversationId(params.group.groupId);
  const nativeDraft = await createOutgoingChatFileDraftNative({
    conversationId,
    sourceUri: selectedAsset.uri,
    fileName: selectedAsset.name,
    mime,
    fileSize,
    ...(selectedAsset.width && selectedAsset.height ? { width: selectedAsset.width, height: selectedAsset.height } : {}),
    replyTo: params.replyTo,
  });
  if (Platform.OS === 'android' && !nativeDraft) {
    throw new Error('Android native outgoing group-file draft was not created.');
  }
  const [fileId, messageId] = nativeDraft
    ? [nativeDraft.transfer.fileId, nativeDraft.message.messageId]
    : await Promise.all([createFileId(), createMessageId()]);
  const createdAt = nativeDraft?.message.createdAt ?? Date.now();
  const senderNodeId = params.currentIp ? hostBitsFromIp(params.currentIp, 24) : '0000';
  const orderId = nativeDraft?.message.orderId ?? buildGroupOrderId({
    groupEpoch: params.group.groupEpoch,
    lamportId: createdAt,
    senderNodeId,
    localSeq: createdAt,
  });

  // Render the picker URI immediately; size probing and file I/O follow.
  rememberOutgoingImagePreview(fileId, mime, selectedAsset.uri);
  rememberOutgoingVideoPreview(fileId, mime, selectedAsset.uri);
  progressCache.set(fileId, {
    bytes: 0,
    total: Math.max(fileSize, 1),
    status: 'descriptor_pending',
    localUri: null,
  });

  const mediaSize = selectedAsset.width && selectedAsset.height
    ? { w: selectedAsset.width, h: selectedAsset.height }
    : null;

  const earlyBuilt = nativeDraft
    ? { descriptor: JSON.parse(nativeDraft.message.plaintext ?? '{}') as ChatFileDescriptor, preview: nativeDraft.preview }
    : await buildOutgoingDescriptor({
      fileId, fileName: asset.name, fileSize, fileHash: '0'.repeat(64), mime,
      ...(mediaSize ? { width: mediaSize.w, height: mediaSize.h } : {}), replyTo: params.replyTo,
    });
  const earlyDescriptor = earlyBuilt.descriptor;
  const paintEarly = (deliveryStatus: Message['deliveryStatus']) => {
    params.onPersisted?.({
      messageId,
      conversationId,
      groupId: params.group.groupId,
      groupEpoch: params.group.groupEpoch,
      orderId,
      messageType: 'file',
      messageFrom: params.selfIdentityId,
      messageTo: null,
      senderIdentityId: params.selfIdentityId,
      senderInstallationId: params.selfInstallationId,
      plaintext: JSON.stringify(earlyDescriptor),
      ciphertext: `gpeer:pending:${messageId}`,
      createdAt,
      deliveryStatus,
      isOutgoing: true,
      layoutMeta: layoutMetaFromFileDescriptor(earlyDescriptor),
    });
  };
  const draftMessage: Message = nativeDraft?.message ?? {
    messageId, conversationId, groupId: params.group.groupId, groupEpoch: params.group.groupEpoch,
    orderId, messageType: 'file', messageFrom: params.selfIdentityId, messageTo: null,
    senderIdentityId: params.selfIdentityId, senderInstallationId: params.selfInstallationId,
    plaintext: JSON.stringify(earlyDescriptor), ciphertext: '', createdAt,
    deliveryStatus: 'pending', isOutgoing: true,
    layoutMeta: layoutMetaFromFileDescriptor(earlyDescriptor),
  };
  const draftTransfer: FileTransfer = nativeDraft?.transfer ?? {
    fileId, messageId, fileName: earlyDescriptor.fileName, fileSize, fileHash: earlyDescriptor.fileHash,
    mime, localUri: null, bytesTransferred: 0, status: 'descriptor_pending', direction: 'outgoing',
    peerIdentityId: null, groupId: params.group.groupId, createdAt, updatedAt: createdAt,
  };
  const draftPersisted = nativeDraft ? true : await persistOutgoingChatFileDraftNative({
    message: draftMessage, transfer: draftTransfer, preview: earlyBuilt.preview,
  });
  if (!draftPersisted && await isChatTargetBlocked(params.db, params.selfIdentityId, 'group', params.group.groupId)) {
    throw new Error('This group is blocked. Unblock it before sending files.');
  }
  try {
  paintEarly('pending');
  nudgeChatFileUi();
  let earlyRowFinalized = false;

  void preloadOutgoingImage(mime, selectedAsset.uri);
  const mediaSizePromise = mediaSize
    ? Promise.resolve(mediaSize)
    : mime.startsWith('image/')
      ? resolveMediaPixelSize(selectedAsset, mime)
      : Promise.resolve(null);
  if (!mediaSize) {
    void mediaSizePromise.then(async (size) => {
      if (!size || earlyRowFinalized) return;
      earlyDescriptor.w = size.w;
      earlyDescriptor.h = size.h;
      const updatedDescriptor = (await buildOutgoingDescriptor({
        fileId, fileName: asset.name, fileSize, fileHash: '0'.repeat(64), mime,
        width: size.w, height: size.h, replyTo: params.replyTo,
      })).descriptor;
      params.onPersisted?.({
        messageId,
        conversationId,
        groupId: params.group.groupId,
        groupEpoch: params.group.groupEpoch,
        orderId,
        messageType: 'file',
        messageFrom: params.selfIdentityId,
        messageTo: null,
        senderIdentityId: params.selfIdentityId,
        senderInstallationId: params.selfInstallationId,
        plaintext: JSON.stringify(updatedDescriptor),
        ciphertext: `gpeer:pending:${messageId}`,
        createdAt,
        deliveryStatus: 'pending',
        isOutgoing: true,
        layoutMeta: layoutMetaFromFileDescriptor(updatedDescriptor),
      });
    });
  }
  const persisted = await copyPickedAssetToChatStorage(asset, earlyDescriptor, () => {});
  const localUri = persisted.localUri;
  progressCache.set(fileId, {
    bytes: persisted.fileSize,
    total: persisted.fileSize,
    status: 'descriptor_pending',
    localUri,
    copying: false,
  });
  nudgeChatFileUi();

  if (!await ensureIdentitySigningKeyAvailable(params.selfIdentityId)) throw new Error('Missing private key');
  const channelOnline = await isGroupChannelOnline(params.group, { discoveryOn: params.discoveryOn });
  if (channelOnline) paintEarly('delivering');

  const { hash: fileHash, size: actualFileSize } = persisted.fileHash
    ? { hash: persisted.fileHash, size: persisted.fileSize }
    : await hashFileWithSize(new File(localUri));
  await mediaSizePromise;
  const nativeFinal = await finalizeOutgoingChatFileDraftNative({
    fileId,
    localUri,
    fileSize: actualFileSize,
    fileHash,
    ...(earlyDescriptor.w && earlyDescriptor.h ? { width: earlyDescriptor.w, height: earlyDescriptor.h } : {}),
  });
  if (Platform.OS === 'android' && !nativeFinal) {
    throw new Error('Android native outgoing group-file draft was not finalized.');
  }
  if (nativeFinal) {
    earlyRowFinalized = true;
    const { message, transfer } = nativeFinal;
    if (!nativeFinal.nativeAnnounced) {
      await markOutgoingTransferCompleted(params.db, transfer);
      await announceChatFileNative({ fileId, localUri, fileName: transfer.fileName, fileSize: transfer.fileSize, fileHash: transfer.fileHash });
    }
    progressCache.set(fileId, { bytes: transfer.fileSize, total: transfer.fileSize, status: 'completed', localUri });
    nudgeChatFileUi();
    params.onPersisted?.(message);
    const nativeFanout = nativeFinal.nativeAnnounced
      ? true
      : await dispatchGroupFileFromNativeSession(messageId);
    if (!nativeFanout) {
      void flushOutboxAfterFileSend({
        db: params.db,
        selfIdentityId: params.selfIdentityId,
        discoveredPeers: params.discoveredPeers ?? [],
        selfInstallationId: params.selfInstallationId,
      })
        .catch((e) => console.warn('[chat-files] group file outbox flush', e));
    }
    return message;
  }
  const finalBuilt = await buildOutgoingDescriptor({
    fileId, fileName: asset.name, fileSize: actualFileSize, fileHash, mime,
    ...(earlyDescriptor.w && earlyDescriptor.h ? { width: earlyDescriptor.w, height: earlyDescriptor.h } : {}),
    replyTo: params.replyTo,
  });
  const descriptor = finalBuilt.descriptor;
  const bodyJson = JSON.stringify(descriptor);
  const preview = finalBuilt.preview;

  const message: Message = {
    messageId,
    conversationId,
    groupId: params.group.groupId,
    groupEpoch: params.group.groupEpoch,
    orderId,
    messageType: 'file',
    messageFrom: params.selfIdentityId,
    messageTo: null,
    senderIdentityId: params.selfIdentityId,
    senderInstallationId: params.selfInstallationId,
    plaintext: bodyJson,
    ciphertext: `gpeer:pending:${messageId}`,
    createdAt,
    deliveryStatus: channelOnline ? 'delivering' : 'pending',
    isOutgoing: true,
    layoutMeta: layoutMetaFromFileDescriptor(descriptor),
  };
  earlyRowFinalized = true;

  const transfer: FileTransfer = {
    fileId,
    messageId,
    fileName: descriptor.fileName,
    fileSize: descriptor.fileSize,
    fileHash: descriptor.fileHash,
    mime: descriptor.mime,
    localUri,
    bytesTransferred: descriptor.fileSize,
    status: 'descriptor_pending',
    direction: 'outgoing',
    peerIdentityId: null,
    groupId: params.group.groupId,
    createdAt,
    updatedAt: createdAt,
  };

  const nativelyPersisted = await persistOutgoingGroupFileNative({
    messageId,
    fileId,
    conversationId,
    selfIdentityId: params.selfIdentityId,
    groupId: params.group.groupId,
    groupEpoch: params.group.groupEpoch,
    selfInstallationId: params.selfInstallationId,
    orderId,
    plaintext: bodyJson,
    ciphertext: message.ciphertext,
    preview,
    createdAt,
    deliveryStatus: message.deliveryStatus,
    layoutMeta: JSON.stringify(message.layoutMeta ?? null),
    transfer,
  });
  if (!nativelyPersisted) {
    await repo.insertMessage(params.db, message);
    await repo.upsertFileTransfer(params.db, transfer);
    await repo.upsertConversation(params.db, {
      conversationId,
      kind: 'group',
      peerIdentityId: null,
      groupId: params.group.groupId,
      updatedAt: createdAt,
      lastMessagePreview: preview,
      unreadCount: 0,
    });
  }

  progressCache.set(fileId, {
    bytes: descriptor.fileSize,
    total: descriptor.fileSize,
    status: 'completed',
    localUri,
  });
  params.onPersisted?.(message);
  nudgeChatFileUi();

  await announceChatFileNative({
    fileId,
    localUri,
    fileName: descriptor.fileName,
    fileSize: descriptor.fileSize,
    fileHash: descriptor.fileHash,
  });

  if (!nativelyPersisted) {
    const members = await repo.listGroupMembers(params.db, params.group.groupId);
    const others = members.filter((m) => m.identityId !== params.selfIdentityId);
    // Serialize delivery inserts — Promise.all of N runAsync on the same
    // NativeDatabase races Android expo-sqlite (prepareAsync / released statement).
    for (const r of others) {
      await upsertDelivery(params.db, {
        messageId,
        recipientIdentityId: r.identityId,
        status: 'pending',
        reasonCode: null,
        attemptCount: 0,
        lastAttemptAt: null,
        nextAttemptAt: null,
        backfill: false,
        createdAt,
      });
    }
  }

  // Match group text semantics: channel-online means the group accepted this
  // descriptor. Individual file pulls and recipient receipts still continue in
  // the background, but an online group must not briefly render as Queued.
  if (await isGroupChannelOnline(params.group, { discoveryOn: params.discoveryOn })) {
    await repo.updateMessageStatus(params.db, messageId, 'delivered');
    message.deliveryStatus = 'delivered';
    params.onPersisted?.(message);
  }

  // Android dispatches live group-file recipients in the native session after
  // the descriptor and app-private file are ready; RN retains the platform
  // fallback and periodic durable retry path.
  const nativeFanout = nativelyPersisted
    ? await dispatchGroupFileFromNativeSession(messageId)
    : false;
  if (!nativeFanout) {
    void flushOutboxAfterFileSend({
      db: params.db,
      selfIdentityId: params.selfIdentityId,
      discoveredPeers: params.discoveredPeers ?? [],
      selfInstallationId: params.selfInstallationId,
    })
      .catch((e) => console.warn('[chat-files] group file outbox flush', e));
  }

  progressCache.set(fileId, {
    bytes: descriptor.fileSize,
    total: descriptor.fileSize,
    status: 'completed',
    localUri,
  });
  nudgeChatFileUi();
  await markOutgoingTransferCompleted(params.db, transfer);
  return message;
  } catch (error) {
    await failOutgoingChatFileDraftNative(messageId, fileId).catch(() => false);
    const previous = progressCache.get(fileId);
    progressCache.set(fileId, { bytes: previous?.bytes ?? 0, total: previous?.total ?? Math.max(fileSize, 1), status: 'failed', localUri: previous?.localUri ?? null });
    nudgeChatFileUi();
    throw error;
  }
}

export async function handleInboundChatFileMessage(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  message: Message;
  senderIdentityId: string;
  discoveredPeers?: DiscoveredPeer[];
  transferAlreadyCommitted?: boolean;
}): Promise<void> {
  const desc = parseChatFileDescriptor(params.message.plaintext);
  if (!desc) return;

  const now = Date.now();
  const existing = params.transferAlreadyCommitted ? true : await repo.getFileTransfer(params.db, desc.fileId);
  if (!existing) {
    await repo.upsertFileTransfer(params.db, {
      fileId: desc.fileId,
      messageId: params.message.messageId,
      fileName: desc.fileName,
      fileSize: desc.fileSize,
      fileHash: desc.fileHash,
      mime: desc.mime,
      localUri: null,
      bytesTransferred: 0,
      status: 'descriptor_sent',
      direction: 'incoming',
      peerIdentityId: params.senderIdentityId,
      groupId: params.message.groupId,
      createdAt: now,
      updatedAt: now,
    });
  }

  // Internal control receipt only: it stops hot metadata retries but must not
  // make a P2P file Delivered or increment a group's Received count.
  void sendStoredMessageReceiptNative({
    selfIdentityId: params.selfIdentityId,
    messageId: params.message.messageId,
    peerIdentityId: params.senderIdentityId,
    ackType: 'descriptor_received',
  }).then(async (sentNatively) => {
    if (sentNatively) return;
    const { sendMessageReceipt } = await import('@/services/inbox');
    await sendMessageReceipt({
      db: params.db,
      selfIdentityId: params.selfIdentityId,
      targetMessageId: params.message.messageId,
      ackTo: params.senderIdentityId,
      ackType: 'descriptor_received',
    });
  }).catch(() => {
    // Best-effort control receipt; the sender will probe again while the
    // file is incomplete, so an ACK failure must not reject inbox handling.
  });

  progressCache.set(desc.fileId, { bytes: 0, total: desc.fileSize, status: 'descriptor_sent' });
  // Do not await the pull — inbox must keep ingesting descriptors. A hung
  // pull previously blocked the entire inbound pipeline.
  enqueueChatFilePull({
    db: params.db,
    desc,
    selfIdentityId: params.selfIdentityId,
    messageId: params.message.messageId,
    peerIdentityId: params.senderIdentityId,
    discoveredPeers: params.discoveredPeers ?? [],
  });
}

function enqueueChatFilePull(params: PullJob['params']): void {
  if (Platform.OS === 'android') {
    progressCache.set(params.desc.fileId, {
      bytes: 0,
      total: params.desc.fileSize,
      status: 'transferring',
    });
    const job = {
      fileId: params.desc.fileId,
      desc: params.desc,
      selfIdentityId: params.selfIdentityId,
      messageId: params.messageId,
      peerIdentityId: params.peerIdentityId,
      enqueuedAt: Date.now(),
    };
    void nativePullScheduler!.enqueueChatFilePull(JSON.stringify(job))
      .then((raw) => launchNativeFilePullJobs(params.db, raw))
      .catch((error) => {
        diag('chat/file-pull', 'native-enqueue-failed', { fileId: params.desc.fileId.slice(0, 8) });
        console.warn('[chat-files] native pull enqueue failed', error);
      });
    diag('chat/file-pull', 'submitted-native', { fileId: params.desc.fileId.slice(0, 8) });
    return;
  }
  const key = params.desc.fileId;
  if (pullInFlight.has(key) || pullQueuedKeys.has(key)) return;
  pullQueuedKeys.add(key);
  pullQueue.push({ key, params, enqueuedAt: Date.now() });
  diag('chat/file-pull', 'queued', {
    fileId: key.slice(0, 8),
    bytes: params.desc.fileSize,
    active: pullActiveCount,
    queued: pullQueue.length,
  });
  pumpChatFilePullQueue();
}

function launchNativeFilePullJobs(db: SQLiteDatabase, raw: string): void {
  let jobs: Array<Record<string, unknown>>;
  try { jobs = JSON.parse(raw) as Array<Record<string, unknown>>; }
  catch { return; }
  for (const job of jobs) {
    const desc = job.desc as ChatFileDescriptor | undefined;
    const fileId = typeof job.fileId === 'string' ? job.fileId : desc?.fileId;
    const messageId = typeof job.messageId === 'string' ? job.messageId : '';
    const peerIdentityId = typeof job.peerIdentityId === 'string' ? job.peerIdentityId : '';
    const selfIdentityId = typeof job.selfIdentityId === 'string' ? job.selfIdentityId : '';
    if (!fileId || !desc || !messageId || !peerIdentityId || !selfIdentityId) {
      if (fileId && Platform.OS === 'android') void nativePullScheduler!.completeChatFilePull(fileId);
      continue;
    }
    // Android resolves endpoints from NativeDiscoverySnapshot; do not mirror
    // the full RN discovery directory through the native queue payload.
    const params = { db, desc, selfIdentityId, messageId, peerIdentityId, discoveredPeers: [] };
    diag('chat/file-pull', 'native-dispatch', { fileId: fileId.slice(0, 8), queueWaitMs: Date.now() - Number(job.enqueuedAt || Date.now()) });
    void runChatFilePull(params).finally(() => {
      void nativePullScheduler!.completeChatFilePull(fileId)
        .then((ready) => launchNativeFilePullJobs(db, ready))
        .catch((error) => console.warn('[chat-files] native pull queue release failed', error));
    });
  }
}

function pumpChatFilePullQueue(): void {
  while (pullActiveCount < MAX_CHAT_FILE_PULL_CONCURRENCY && pullQueue.length > 0) {
    const job = pullQueue.shift()!;
    pullQueuedKeys.delete(job.key);
    pullActiveCount += 1;
    pullInFlight.add(job.key);
    diag('chat/file-pull', 'started', {
      fileId: job.key.slice(0, 8),
      queueWaitMs: Date.now() - job.enqueuedAt,
      active: pullActiveCount,
      queued: pullQueue.length,
    });
    void runChatFilePull(job.params).finally(() => {
      pullInFlight.delete(job.key);
      pullActiveCount -= 1;
      pumpChatFilePullQueue();
    });
  }
}

/** @deprecated use enqueue via scheduleChatFilePull — kept as async wrapper for callers. */
export async function scheduleChatFilePull(params: {
  db: SQLiteDatabase;
  desc: ChatFileDescriptor;
  selfIdentityId: string;
  messageId: string;
  peerIdentityId: string;
  discoveredPeers: DiscoveredPeer[];
}): Promise<void> {
  enqueueChatFilePull(params);
}

async function runChatFilePull(params: PullJob['params']): Promise<void> {
  const totalStartedAt = Date.now();
  if (!lanTransport.isNativeAvailable() || !lanTransport.isForegroundCapable()) {
    console.warn('[chat-files] pull skipped: native/fg unavailable', params.desc.fileId.slice(0, 8));
    return;
  }

  const transfer = await repo.getFileTransfer(params.db, params.desc.fileId);
  if (transfer?.status === 'completed' && transfer.localUri) {
    progressCache.set(params.desc.fileId, {
      bytes: params.desc.fileSize,
      total: params.desc.fileSize,
      status: 'completed',
      localUri: transfer.localUri,
    });
    return;
  }

  const dest = chatFileDest(params.desc);
  let offset = 0;
  if (Platform.OS !== 'android') {
    try {
      if (!dest.exists) {
        dest.create({ intermediates: true, overwrite: true });
      }
    } catch {
      // native may create
    }
    try {
      if (dest.exists && (dest.size ?? 0) > 0 && (dest.size ?? 0) < params.desc.fileSize) {
        offset = dest.size ?? 0;
      }
    } catch {
      offset = 0;
    }
  }

  await repo.upsertFileTransfer(params.db, {
    ...(transfer ?? {
      fileId: params.desc.fileId,
      messageId: params.messageId,
      fileName: params.desc.fileName,
      fileSize: params.desc.fileSize,
      fileHash: params.desc.fileHash,
      mime: params.desc.mime,
      direction: 'incoming' as const,
      peerIdentityId: params.peerIdentityId,
      groupId: null,
      createdAt: Date.now(),
    }),
    localUri: dest.uri,
    bytesTransferred: offset,
    status: 'transferring',
    updatedAt: Date.now(),
  });
  progressCache.set(params.desc.fileId, {
    bytes: offset,
    total: params.desc.fileSize,
    status: 'transferring',
    localUri: dest.uri,
  });

  const peer = params.discoveredPeers.find((p) => p.identityId === params.peerIdentityId);
  try {
    if (Platform.OS !== 'android' && peer?.host && peer.port > 0) {
      try {
        await lanTransport.connectPeer(peer.identityId, peer.host, peer.port);
      } catch (e) {
        console.warn('[chat-files] connectPeer before pull', e);
      }
    }
    const nativePullStartedAt = Date.now();
    const result = await lanTransport.pullChatFile({
      fileId: params.desc.fileId,
      messageId: params.messageId,
      peerIdentityId: params.peerIdentityId,
      destinationUri: dest.uri,
      offset,
    });
    const nativePullMs = Date.now() - nativePullStartedAt;
    diag('chat/file-pull', 'bytes-received', {
      fileId: params.desc.fileId.slice(0, 8),
      bytes: params.desc.fileSize,
      nativeMs: nativePullMs,
      avgKiBps: nativePullMs > 0 ? Math.round((params.desc.fileSize - offset) / 1024 / (nativePullMs / 1000)) : 0,
    });

    const pulledUri = result.localUri || dest.uri;
    const nativeCommit = await verifyAndCommitIncomingChatFileNative({
      fileId: params.desc.fileId,
      messageId: params.messageId,
      selfIdentityId: params.selfIdentityId,
      peerIdentityId: params.peerIdentityId,
      localUri: pulledUri,
      fileSize: params.desc.fileSize,
      fileHash: params.desc.hashAlg === 'sha256' ? params.desc.fileHash : undefined,
      updatedAt: Date.now(),
    });
    if (Platform.OS === 'android' && !nativeCommit) {
      throw new Error('Android native incoming chat-file verification did not commit.');
    }
    const completedUri = nativeCommit?.localUri ?? pulledUri;
    const completedFile = nativeCommit ? null : new File(completedUri);
    if (!nativeCommit && (!completedFile?.exists || (completedFile.size ?? -1) !== params.desc.fileSize)) {
      throw new Error(
        `chat file size mismatch: got ${completedFile?.size ?? -1}, expected ${params.desc.fileSize}`
      );
    }
    if (!nativeCommit && params.desc.hashAlg === 'sha256') {
      const actualHash = await hashFile(completedFile!);
      if (actualHash.toLowerCase() !== params.desc.fileHash.toLowerCase()) {
        try {
          const invalid = new File(completedUri);
          if (invalid.exists) invalid.delete();
        } catch {
          // The failed transfer remains retryable even if cleanup is denied.
        }
        throw new Error('chat file SHA-256 mismatch');
      }
    }

    const completed: FileTransfer = {
      fileId: params.desc.fileId,
      messageId: params.messageId,
      fileName: params.desc.fileName,
      fileSize: params.desc.fileSize,
      fileHash: params.desc.fileHash,
      mime: params.desc.mime,
      localUri: completedUri,
      bytesTransferred: params.desc.fileSize,
      status: 'completed',
      direction: 'incoming',
      peerIdentityId: params.peerIdentityId,
      groupId: transfer?.groupId ?? null,
      createdAt: transfer?.createdAt ?? Date.now(),
      updatedAt: Date.now(),
    };
    if (!nativeCommit) await repo.upsertFileTransfer(params.db, completed);
    progressCache.set(params.desc.fileId, {
      bytes: params.desc.fileSize,
      total: params.desc.fileSize,
      status: 'completed',
      localUri: completed.localUri,
    });
    nudgeChatFileUi();
    // This is the second-stage receipt: descriptor delivery alone never marks
    // a P2P file Delivered or increments a group's Received count.
    if (!nativeCommit) {
      const { sendMessageReceipt } = await import('@/services/inbox');
      await sendMessageReceipt({
        db: params.db,
        selfIdentityId: params.selfIdentityId,
        targetMessageId: params.messageId,
        ackTo: params.peerIdentityId,
        ackType: transfer?.groupId ? 'received' : 'delivered',
      });
    }
    diag('chat/file-pull', 'completed', {
      fileId: params.desc.fileId.slice(0, 8),
      totalMs: Date.now() - totalStartedAt,
      hashChecked: params.desc.hashAlg === 'sha256',
    });
  } catch (e) {
    console.warn('[chat-files] pull failed', params.desc.fileId.slice(0, 8), e);
    diag('chat/file-pull', 'failed', {
      fileId: params.desc.fileId.slice(0, 8),
      totalMs: Date.now() - totalStartedAt,
      bytes: params.desc.fileSize,
    });
    const partialBytes = (() => {
      try {
        return dest.exists ? (dest.size ?? offset) : offset;
      } catch {
        return offset;
      }
    })();
    await repo.upsertFileTransfer(params.db, {
      fileId: params.desc.fileId,
      messageId: params.messageId,
      fileName: params.desc.fileName,
      fileSize: params.desc.fileSize,
      fileHash: params.desc.fileHash,
      mime: params.desc.mime,
      localUri: dest.uri,
      bytesTransferred: partialBytes,
      status: 'failed',
      direction: 'incoming',
      peerIdentityId: params.peerIdentityId,
      groupId: transfer?.groupId ?? null,
      createdAt: transfer?.createdAt ?? Date.now(),
      updatedAt: Date.now(),
    });
    progressCache.set(params.desc.fileId, {
      bytes: partialBytes,
      total: params.desc.fileSize,
      status: 'failed',
      localUri: dest.uri,
    });
    nudgeChatFileUi();
  }
}

export async function flushPendingChatFilePulls(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  discoveredPeers: DiscoveredPeer[];
}): Promise<void> {
  if (Platform.OS === 'android') {
    try {
      const raw = await nativePullScheduler!.recoverPendingChatFilePullJobs(params.selfIdentityId);
      launchNativeFilePullJobs(params.db, raw);
      diag('chat/file-pull', 'recovered-native-batch', { count: JSON.parse(raw).length });
      return;
    } catch (error) {
      diag('chat/file-pull', 'native-recovery-failed');
      console.warn('[chat-files] native pull recovery failed', error);
      throw error;
    }
  }
  const pending = await repo.listPendingFilePullJobs(params.db, params.selfIdentityId);
  const recovered: Array<{
    fileId: string;
    desc: ChatFileDescriptor;
    selfIdentityId: string;
    messageId: string;
    peerIdentityId: string;
    enqueuedAt: number;
  }> = [];
  for (const job of pending) {
    const row = job.transfer;
    if (row.direction !== 'incoming' || row.status === 'completed') continue;
    const desc = job.descriptor ?? parseChatFileDescriptor(job.plaintext);
    if (!desc || !row.peerIdentityId) continue;
    recovered.push({
      fileId: desc.fileId,
      desc,
      selfIdentityId: params.selfIdentityId,
      messageId: row.messageId,
      peerIdentityId: row.peerIdentityId,
      enqueuedAt: Date.now(),
    });
  }
  for (const job of recovered) {
    enqueueChatFilePull({
      db: params.db,
      desc: job.desc,
      selfIdentityId: job.selfIdentityId,
      messageId: job.messageId,
      peerIdentityId: job.peerIdentityId,
      discoveredPeers: params.discoveredPeers,
    });
  }
}

export function bindChatFileProgressListener(params: {
  onUpdate: () => void;
}): () => void {
  // CRITICAL: never await SQLite on the progress path. Each 64KB chunk used to
  // get+upsert and bumpInbox, which backed up the JS bridge and stalled the
  // native QUIC read loop (~50% progress forever on LAN bursts).
  chatFileUiNudge = params.onUpdate;
  let throttleTimer: ReturnType<typeof setTimeout> | null = null;
  const pendingNativeProgress = new Map<string, { bytes: number; total: number }>();
  const unsub = lanTransport.onFileProgress((payload) => {
    const fileId = payload.fileId;
    const bytes = payload.bytesTransferred;
    const total = payload.totalBytes;
    const prev = progressCache.get(fileId);
    progressCache.set(fileId, {
      bytes,
      total: total > 0 ? total : (prev?.total ?? 0),
      status: 'transferring',
      localUri: prev?.localUri,
    });
    if (prev) pendingNativeProgress.set(fileId, {
      bytes: Math.max(0, bytes),
      total: total > 0 ? total : (prev.total ?? 0),
    });
    if (throttleTimer) return;
    throttleTimer = setTimeout(() => {
      throttleTimer = null;
      const updates = Array.from(pendingNativeProgress.entries());
      pendingNativeProgress.clear();
      if (updates.length > 0) void updateChatFileProgressBatchNative(
        updates.map(([fileId, progress]) => ({ fileId, bytes: progress.bytes, total: progress.total })),
      ).catch(() => undefined);
      // Android Chat/Chats observe the committed SQLite progress natively;
      // avoid invalidating the React app tree for every transfer tick.
      if (Platform.OS !== 'android') params.onUpdate();
    }, 200);
  });
  return () => {
    if (chatFileUiNudge === params.onUpdate) chatFileUiNudge = null;
    if (throttleTimer) clearTimeout(throttleTimer);
    pendingNativeProgress.clear();
    unsub();
  };
}

export async function republishChatFileAnnouncements(params: {
  db: SQLiteDatabase;
  senderIdentityId: string;
}): Promise<number> {
  if (!lanTransport.isNativeAvailable()) return 0;
  const rows = await repo.listOutgoingChatFilesToAnnounce(params.db);
  let n = 0;
  for (const row of rows) {
    if (!row.localUri) continue;
    try {
      await announceChatFileNative({
        fileId: row.fileId,
        localUri: row.localUri,
        fileName: row.fileName,
        fileSize: row.fileSize,
        fileHash: row.fileHash,
      });
      n += 1;
    } catch {
      // retry later
    }
  }
  return n;
}
