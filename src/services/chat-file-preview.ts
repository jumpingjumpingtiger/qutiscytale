/**
 * Local preview helpers for chat file bubbles (agent.31 UX).
 * Video first-frame via expo-video-thumbnails; no cloud.
 */

import { requireNativeModule } from 'expo';
import { Directory, Paths } from 'expo-file-system';
import { Platform } from 'react-native';
import * as VideoThumbnails from 'expo-video-thumbnails';

import type { ChatFileDescriptor } from '@/types/models';

const thumbCache = new Map<string, string>();
const thumbInflight = new Map<string, Promise<string | null>>();
const pdfThumbCache = new Map<string, string | null>();

export type ChatFileKind = 'image' | 'video' | 'audio' | 'pdf' | 'archive' | 'text' | 'other';

export function chatFileKind(mime: string, fileName?: string): ChatFileKind {
  const m = (mime || '').toLowerCase();
  const n = (fileName || '').toLowerCase();
  if (m.startsWith('image/') || /\.(jpe?g|png|gif|webp|heic|bmp)$/.test(n)) return 'image';
  if (m.startsWith('video/') || /\.(mp4|mov|m4v|webm|mkv)$/.test(n)) return 'video';
  if (m.startsWith('audio/') || /\.(mp3|m4a|aac|wav|ogg|flac)$/.test(n)) return 'audio';
  if (m === 'application/pdf' || n.endsWith('.pdf')) return 'pdf';
  if (
    m.includes('zip') ||
    m.includes('compressed') ||
    /\.(zip|rar|7z|tar|gz)$/.test(n)
  ) {
    return 'archive';
  }
  if (m.startsWith('text/') || /\.(txt|md|csv|json|log)$/.test(n)) return 'text';
  return 'other';
}

export function chatFileKindLabel(kind: ChatFileKind): string {
  switch (kind) {
    case 'image':
      return 'Image';
    case 'video':
      return 'Video';
    case 'audio':
      return 'Audio';
    case 'pdf':
      return 'PDF';
    case 'archive':
      return 'Archive';
    case 'text':
      return 'Text';
    default:
      return 'File';
  }
}

export function chatFileKindGlyph(kind: ChatFileKind): string {
  switch (kind) {
    case 'image':
      return '🖼';
    case 'video':
      return '🎬';
    case 'audio':
      return '🎵';
    case 'pdf':
      return '📄';
    case 'archive':
      return '🗜';
    case 'text':
      return '📝';
    default:
      return '📎';
  }
}

export function formatChatFileBytes(bytes: number): string {
  if (bytes >= 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
  if (bytes >= 1024) return `${Math.max(1, Math.round(bytes / 1024))} KB`;
  return `${bytes} B`;
}

/** Representative frame URI for a local video; cached by fileId. */
export async function ensureVideoPoster(params: {
  fileId: string;
  videoUri: string;
}): Promise<string | null> {
  const hit = thumbCache.get(params.fileId);
  if (hit) return hit;
  const pending = thumbInflight.get(params.fileId);
  if (pending) return pending;
  const task = (async () => {
    try {
      if (Platform.OS === 'android') {
        const native = requireNativeModule<{
          prepareVideoPoster(fileId: string, uri: string): Promise<string | null>;
        }>('ChatThread');
        const uri = await native.prepareVideoPoster(params.fileId, params.videoUri);
        if (uri) thumbCache.set(params.fileId, uri);
        return uri;
      }
      const dir = new Directory(Paths.cache, 'LanLocalChat', 'video-posters');
      if (!dir.exists) {
        dir.create({ intermediates: true, idempotent: true });
      }
      const { uri } = await VideoThumbnails.getThumbnailAsync(params.videoUri, {
        // Frame zero is often a blank/white decoder frame or a fade-in. Pick
        // a representative frame after the opening transition instead.
        time: 500,
        quality: 0.7,
      });
      if (uri) {
        thumbCache.set(params.fileId, uri);
        return uri;
      }
    } catch {
      // Thumbnail generation may fail for some codecs — fall back to type card.
    }
    return null;
  })();
  thumbInflight.set(params.fileId, task);
  try {
    return await task;
  } finally {
    if (thumbInflight.get(params.fileId) === task) thumbInflight.delete(params.fileId);
  }
}

/** Sync peek for native row mapping — avoids first paint without poster (agent.65 §2). */
export function peekVideoPoster(fileId: string): string | null {
  return thumbCache.get(fileId) ?? null;
}

/** First-page preview for PDFs on Android; unsupported files keep their type icon. */
export async function ensurePdfPoster(params: { fileId: string; fileUri: string }): Promise<string | null> {
  if (pdfThumbCache.has(params.fileId)) return pdfThumbCache.get(params.fileId) ?? null;
  if (Platform.OS !== 'android') return null;
  try {
    const native = requireNativeModule<{ renderPdfFirstPage(uri: string, cacheKey: string): Promise<string | null> }>('ChatThread');
    const uri = await native.renderPdfFirstPage(params.fileUri, params.fileId);
    pdfThumbCache.set(params.fileId, uri);
    return uri;
  } catch {
    pdfThumbCache.set(params.fileId, null);
    return null;
  }
}

export function describeChatFileOverview(desc: ChatFileDescriptor): {
  kind: ChatFileKind;
  title: string;
  subtitle: string;
  glyph: string;
} {
  const kind = chatFileKind(desc.mime, desc.fileName);
  return {
    kind,
    title: desc.fileName,
    subtitle: `${chatFileKindLabel(kind)} · ${formatChatFileBytes(desc.fileSize)}`,
    glyph: chatFileKindGlyph(kind),
  };
}
