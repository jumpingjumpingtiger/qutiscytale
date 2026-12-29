/**
 * Open / share / save local chat files using the same native helpers as Files Transfer.
 */

import { Directory, File, Paths } from 'expo-file-system';
import { Linking, Platform, Share } from 'react-native';

import { lanTransport } from '@/services/lan-transport';

function sanitizeShareName(fileName: string): string {
  const trimmed = fileName.trim() || 'shared-file';
  const safe = trimmed.replace(/[^\w.\- ()[\]]+/g, '_').slice(0, 120);
  return safe || 'shared-file';
}

function mimeFromFileName(fileName: string): string {
  const lower = fileName.toLowerCase();
  if (lower.endsWith('.png')) return 'image/png';
  if (lower.endsWith('.jpg') || lower.endsWith('.jpeg')) return 'image/jpeg';
  if (lower.endsWith('.gif')) return 'image/gif';
  if (lower.endsWith('.webp')) return 'image/webp';
  if (lower.endsWith('.heic')) return 'image/heic';
  if (lower.endsWith('.pdf')) return 'application/pdf';
  if (lower.endsWith('.txt')) return 'text/plain';
  if (lower.endsWith('.zip')) return 'application/zip';
  if (lower.endsWith('.mp4')) return 'video/mp4';
  if (lower.endsWith('.mov')) return 'video/quicktime';
  if (lower.endsWith('.mp3')) return 'audio/mpeg';
  return 'application/octet-stream';
}

function mimeForShare(uri: string, fileName: string): string {
  try {
    const t = new File(uri).type;
    if (t) return t;
  } catch {
    // fall through
  }
  return mimeFromFileName(fileName);
}

function shareableUri(localUri: string): string {
  try {
    const f = new File(localUri);
    if (Platform.OS === 'android' && f.contentUri) {
      return f.contentUri;
    }
  } catch {
    // fall through
  }
  return localUri;
}

function fileUrlForSharing(localUri: string): string {
  if (localUri.startsWith('content://')) {
    try {
      return new File(localUri).uri;
    } catch {
      return localUri;
    }
  }
  if (localUri.startsWith('file://')) return localUri;
  if (localUri.startsWith('/')) return `file://${localUri}`;
  return localUri;
}

function prepareShareableFile(
  uri: string,
  fileName: string
): { uri: string; mimeType: string } {
  const safeName = sanitizeShareName(fileName);
  const src = new File(uri);
  const dir = new Directory(Paths.cache, 'share');
  if (!dir.exists) {
    dir.create({ intermediates: true, idempotent: true });
  }
  const dest = new File(dir, `s-${Date.now()}-${safeName}`);
  if (dest.exists) dest.delete();
  src.copy(dest);
  if (!dest.exists) {
    throw new Error('Share copy failed');
  }
  return { uri: dest.uri, mimeType: dest.type || mimeFromFileName(safeName) };
}

export async function shareLocalFile(uri: string, fileName: string): Promise<void> {
  const shareTitle = 'Share';
  const mimeType = mimeForShare(uri, fileName);
  const safeName = sanitizeShareName(fileName);
  if (Platform.OS === 'android' && lanTransport.canShareFileNatively()) {
    // Keep Android's cache staging and content-URI grant in the native lane;
    // a native failure must not silently trigger a second JS-side file copy.
    await lanTransport.shareFile({
      uri,
      mimeType,
      title: shareTitle,
      fileName: safeName,
    });
    return;
  }
  const prepared = prepareShareableFile(uri, fileName);
  const fileUrl = fileUrlForSharing(prepared.uri);
  const Sharing = await import('expo-sharing');
  if (await Sharing.isAvailableAsync()) {
    await Sharing.shareAsync(fileUrl, { mimeType: prepared.mimeType, dialogTitle: shareTitle });
    return;
  }
  await Share.share({ url: fileUrl, title: shareTitle });
}

export async function openLocalFile(uri: string, fileName: string): Promise<void> {
  const target = shareableUri(uri);
  try {
    const can = await Linking.canOpenURL(target);
    if (can) {
      await Linking.openURL(target);
      return;
    }
  } catch {
    // fall through
  }
  await shareLocalFile(uri, fileName);
}

export async function saveLocalFile(uri: string, fileName: string): Promise<string> {
  const safeName = sanitizeShareName(fileName);
  const mime = mimeForShare(uri, safeName);
  if (Platform.OS === 'android' && lanTransport.isNativeAvailable()) {
    const saved = await lanTransport.savePublicFile({
      uri,
      mimeType: mime,
      fileName: safeName,
    });
    return saved.uri;
  }
  await shareLocalFile(uri, fileName);
  return uri;
}
