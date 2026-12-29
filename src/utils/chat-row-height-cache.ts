/**
 * Per-row measured heights for LegendList warm opens.
 *
 * Prefer `message.layoutMeta` (DB) and file-descriptor w/h so first paint is
 * exact; fall back to in-memory measure cache. Telegram-style: geometry first,
 * pixels fill later.
 */

import { Dimensions } from 'react-native';

import { CHAT_REPLY_PREFIX } from '@/services/chat-reply';
import { getChatFileProgress, parseChatFileDescriptor } from '@/services/chat-files';
import type { Message } from '@/types/models';
import { getCachedImageAspect, rememberImageAspect } from './chat-image-aspect';
import {
  estimateFileCardRowHeight,
  estimateImageRowHeight,
  mergeLayoutMeta,
  type ChatLayoutMeta,
} from './chat-layout-meta';

type Entry = { size: number; sig: string };

const byKey = new Map<string, Entry>();

type PersistFn = (messageId: string, meta: ChatLayoutMeta) => void;
let persistLayoutMeta: PersistFn | null = null;

/** AppProvider registers SQLite writer — measures stay after process death. */
export function registerChatLayoutMetaPersister(fn: PersistFn | null): void {
  persistLayoutMeta = fn;
}

/**
 * Layout fingerprint — every field that can change the row's height must be
 * here, otherwise a stale cached height is served and LegendList corrects it
 * mid-scroll (the "jump when scrolling up" class of bugs).
 */
export function chatRowLayoutSig(item: unknown): string {
  if (!item || typeof item !== 'object') return '';
  const m = item as {
    messageType?: string;
    plaintext?: string | null;
    ciphertext?: string | null;
    isOutgoing?: boolean;
    messageId?: string;
    layoutMeta?: ChatLayoutMeta | null;
  };
  if (m.messageId === 'sys-unread-separator') return 'sep';
  const text = m.plaintext ?? '';
  const base = `${m.messageType ?? ''}|${m.isOutgoing ? 1 : 0}|${text.length}|${m.ciphertext?.length ?? 0}`;
  if (m.messageType === 'file') {
    const desc = parseChatFileDescriptor(text);
    if (!desc) return `${base}|f?`;
    const progress = getChatFileProgress(desc.fileId);
    const localUri = progress?.localUri ?? null;
    const ready =
      Boolean(localUri) &&
      (m.isOutgoing || progress?.status === 'completed' || progress?.status === undefined);
    let aspect: number | null = null;
    if (desc.mime.startsWith('image/')) {
      if (desc.w && desc.h && desc.w > 0 && desc.h > 0) {
        aspect = desc.w / desc.h;
      } else if (m.layoutMeta?.w && m.layoutMeta?.ih) {
        aspect = m.layoutMeta.w / m.layoutMeta.ih;
      } else {
        aspect = getCachedImageAspect(desc.fileId, localUri);
      }
    }
    return `${base}|f|${ready ? 1 : 0}|${desc.mime.split('/')[0]}|${aspect == null ? '-' : aspect.toFixed(2)}|${desc.replyTo ? 1 : 0}`;
  }
  const hasReply = text.startsWith(CHAT_REPLY_PREFIX) ? 1 : 0;
  return `${base}|r${hasReply}`;
}

export function readChatRowHeight(rowKey: string, sig: string): number | undefined {
  const hit = byKey.get(rowKey);
  if (!hit || hit.sig !== sig) return undefined;
  return hit.size > 0 ? hit.size : undefined;
}

export function writeChatRowHeight(
  rowKey: string,
  size: number,
  sig: string,
  opts?: { persist?: boolean }
): void {
  if (!rowKey || size < 1 || size > 4000) return;
  const rounded = Math.round(size);
  const prev = byKey.get(rowKey);
  if (prev && prev.sig === sig && prev.size === rounded) return;
  byKey.set(rowKey, { size: rounded, sig });
  if (byKey.size > 4_000) {
    const drop = byKey.size - 3_000;
    let i = 0;
    for (const k of byKey.keys()) {
      byKey.delete(k);
      if (++i >= drop) break;
    }
  }
  if (opts?.persist === false) return;
  // Persist measured row height into messages.layout_meta (skip synthetic keys).
  if (!rowKey.startsWith('sys-') && persistLayoutMeta) {
    persistLayoutMeta(rowKey, mergeLayoutMeta(null, { h: rounded, sig }));
  }
}

const DEFAULT_ESTIMATE = 88;
/** LegendList pools from this — too large under-creates containers (white flash / warn). */
const ESTIMATE_CAP = 120;

/**
 * Container-pool estimate only. Prefer text-ish heights; ignore tall image rows.
 * Exact sizes still come from `getFixedItemSize` / layout_meta per key.
 */
export function estimateChatRowHeight(rowKeys: readonly string[]): number {
  if (rowKeys.length === 0) return DEFAULT_ESTIMATE;
  const sizes: number[] = [];
  for (const k of rowKeys) {
    const hit = byKey.get(k);
    // Tall media would inflate the median and starve the recycle pool.
    if (hit && hit.size >= 48 && hit.size <= ESTIMATE_CAP) sizes.push(hit.size);
  }
  if (sizes.length < 3) return DEFAULT_ESTIMATE;
  sizes.sort((a, b) => a - b);
  const median = sizes[Math.floor(sizes.length / 2)] ?? DEFAULT_ESTIMATE;
  return Math.min(median, ESTIMATE_CAP);
}

/**
 * Seed RAM height cache (+ image aspect) from DB layout_meta / file descriptor
 * before the list mounts — Telegram warm-open path.
 */
export function seedChatRowHeightsFromMessages(messages: readonly Message[]): void {
  const screenW = Dimensions.get('window').width;
  for (const m of messages) {
    const key = m.uiRowKey ?? m.messageId;
    const sig = chatRowLayoutSig(m);
    const meta = m.layoutMeta;

    if (m.messageType === 'file') {
      const desc = parseChatFileDescriptor(m.plaintext);
      if (desc?.mime.startsWith('image/')) {
        const progress = getChatFileProgress(desc.fileId);
        const localUri = progress?.localUri ?? null;
        const ready =
          Boolean(localUri) &&
          (m.isOutgoing || progress?.status === 'completed' || progress?.status === undefined);
        // Incoming images show a card until transfer completes — don't seed image height early.
        if (!ready && !m.isOutgoing) {
          if (!readChatRowHeight(key, sig)) {
            writeChatRowHeight(
              key,
              meta?.h && meta.sig === sig ? meta.h : estimateFileCardRowHeight(),
              sig,
              { persist: false }
            );
          }
          const w = desc.w ?? meta?.w;
          const ih = desc.h ?? meta?.ih;
          if (w && ih && w > 0 && ih > 0) rememberImageAspect(desc.fileId, null, w / ih);
          continue;
        }
        const w = desc.w ?? meta?.w;
        const ih = desc.h ?? meta?.ih;
        if (w && ih && w > 0 && ih > 0) {
          rememberImageAspect(desc.fileId, null, w / ih);
          if (!readChatRowHeight(key, sig)) {
            const est =
              meta?.h && meta.sig === sig
                ? meta.h
                : estimateImageRowHeight(screenW, w, ih);
            writeChatRowHeight(key, est, sig, { persist: false });
          }
          continue;
        }
      } else if (desc && !readChatRowHeight(key, sig)) {
        writeChatRowHeight(
          key,
          meta?.h && meta.sig === sig ? meta.h : estimateFileCardRowHeight(),
          sig,
          { persist: false }
        );
        continue;
      }
    }

    if (meta?.h && meta.h > 0) {
      // Text (and others): trust stored h when sig matches, else still use as soft hint.
      const useSig = meta.sig && meta.sig === sig ? sig : sig;
      if (!readChatRowHeight(key, useSig)) {
        writeChatRowHeight(key, meta.h, useSig, { persist: false });
      }
    }
  }
}
