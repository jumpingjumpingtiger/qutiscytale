/**
 * Quote / reply is in-band on the existing E2E body (control stream).
 * Text: prefix + JSON. File descriptors carry optional `replyTo`.
 */

import { chatFileKind, chatFileKindLabel } from '@/services/chat-file-preview';
import type { ChatFileDescriptor, ChatReplyKind, ChatReplyRef, Message } from '@/types/models';
import { SYS, parseSystemPayload } from '@/services/system-protocol';

export const CHAT_REPLY_PREFIX = 'qc:chat_reply:';

type ReplyEnvelope = {
  v: 1;
  text: string;
  replyTo: ChatReplyRef;
};

function parseFileDescriptor(plaintext: string | null | undefined): ChatFileDescriptor | null {
  if (!plaintext?.startsWith('{"v":1')) return null;
  try {
    const parsed = JSON.parse(plaintext) as ChatFileDescriptor;
    if (parsed?.v !== 1 || !parsed.fileId || !parsed.fileName) return null;
    return parsed;
  } catch {
    return null;
  }
}

export function parseReplyText(plaintext: string | null | undefined): {
  text: string;
  replyTo: ChatReplyRef | null;
} {
  if (!plaintext) return { text: '', replyTo: null };
  if (!plaintext.startsWith(CHAT_REPLY_PREFIX)) {
    return { text: plaintext, replyTo: null };
  }
  try {
    const parsed = JSON.parse(plaintext.slice(CHAT_REPLY_PREFIX.length)) as ReplyEnvelope;
    if (parsed?.v !== 1 || typeof parsed.text !== 'string' || !parsed.replyTo?.messageId) {
      return { text: plaintext, replyTo: null };
    }
    return { text: parsed.text, replyTo: parsed.replyTo };
  } catch {
    return { text: plaintext, replyTo: null };
  }
}

export function encodeReplyText(text: string, replyTo: ChatReplyRef): string {
  const envelope: ReplyEnvelope = { v: 1, text, replyTo };
  return `${CHAT_REPLY_PREFIX}${JSON.stringify(envelope)}`;
}

export function displayTextFromPlaintext(plaintext: string | null | undefined): string {
  const file = parseFileDescriptor(plaintext);
  if (file) {
    const kind = chatFileKind(file.mime, file.fileName);
    const label = kind === 'image' ? 'Photo' : chatFileKindLabel(kind);
    return `${label} · ${file.fileName}`;
  }
  const text = parseReplyText(plaintext).text;
  if (text.startsWith(SYS.groupInviteLink)) {
    const invite = parseSystemPayload<{ groupName?: string }>(text, SYS.groupInviteLink);
    return invite?.groupName ? `Group invite · ${invite.groupName}` : 'Group invite';
  }
  if (text.startsWith(SYS.profileShareLink)) {
    const card = parseSystemPayload<{ kind?: string; nickname?: string; name?: string }>(text, SYS.profileShareLink);
    if (card?.kind === 'identity') return `Contact · ${card.nickname || 'Shared profile'}`;
    if (card?.kind === 'plaza') return `Plaza · ${card.name || 'Shared plaza'}`;
  }
  return text;
}

export function buildReplyRef(
  message: Message,
  senderLabel?: string,
  selfLabel?: string
): ChatReplyRef | null {
  if (message.messageType === 'system') return null;
  const label =
    senderLabel?.trim() ||
    (message.isOutgoing && selfLabel?.trim()) ||
    message.senderIdentityId.slice(0, 8);
  const file = parseFileDescriptor(message.plaintext);
  if (file) {
    const kind = chatFileKind(file.mime, file.fileName);
    const replyKind: ChatReplyKind =
      kind === 'image' ? 'image' : kind === 'video' ? 'video' : 'file';
    const preview =
      kind === 'image' ? 'Photo' : kind === 'video' ? 'Video' : file.fileName;
    return {
      messageId: message.messageId,
      senderIdentityId: message.senderIdentityId,
      senderLabel: label,
      preview,
      kind: replyKind,
      createdAt: message.createdAt,
    };
  }
  const { text } = parseReplyText(message.plaintext);
  const normalized = (text || 'Message').replace(/\s+/g, ' ').trim();
  const characters = Array.from(normalized);
  const preview = characters.length > 80
    ? `${characters.slice(0, 80).join('').trimEnd()}…`
    : normalized;
  return {
    messageId: message.messageId,
    senderIdentityId: message.senderIdentityId,
    senderLabel: label,
    preview: preview || 'Message',
    kind: 'text',
    createdAt: message.createdAt,
  };
}
