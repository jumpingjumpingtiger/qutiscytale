/**
 * Gate Reanimated entering for chat rows.
 *
 * One-shot arm: claim consumes the arm immediately so LegendList recycle/remount
 * cannot restart a half-transparent slide (that read as ghosting while scrolling).
 */

const armedMessageIds = new Set<string>();
const seenMessageIds = new Set<string>();

/** Clear when switching conversation / group thread. */
export function resetChatMessageEnterSession(): void {
  seenMessageIds.clear();
  armedMessageIds.clear();
}

/** Mark historical rows so opening a thread does not slide anything in. */
export function markChatMessagesSeen(ids: readonly string[]): void {
  for (const id of ids) {
    if (!armedMessageIds.has(id)) seenMessageIds.add(id);
  }
}

/**
 * Call synchronously immediately before appending message(s) you want to
 * slide in. Prefer stable `uiRowKey` when the row may swap messageId after send.
 */
export function armChatMessageEnter(messageId: string): void {
  armedMessageIds.add(messageId);
  seenMessageIds.delete(messageId);
}

/** @deprecated no-op — claim is one-shot; kept for call sites. */
export function completeChatMessageEnter(messageId: string): void {
  armedMessageIds.delete(messageId);
  seenMessageIds.add(messageId);
}

/**
 * @returns true once for an armed id. Remounts/recycles will not replay.
 */
export function claimChatMessageEnter(params: {
  messageId: string;
  prefer?: boolean;
  createdAt?: number;
  enabled?: boolean;
}): boolean {
  if (params.enabled === false) {
    seenMessageIds.add(params.messageId);
    armedMessageIds.delete(params.messageId);
    return false;
  }
  if (seenMessageIds.has(params.messageId)) {
    armedMessageIds.delete(params.messageId);
    return false;
  }
  if (armedMessageIds.has(params.messageId)) {
    armedMessageIds.delete(params.messageId);
    seenMessageIds.add(params.messageId);
    return true;
  }
  seenMessageIds.add(params.messageId);
  return false;
}

/** Arm newly appeared rows (inbound / optimistic) before setState. */
export function armNewChatMessages(
  prev: readonly {
    messageId: string;
    isOutgoing?: boolean;
    messageType?: string;
    uiRowKey?: string;
  }[],
  next: readonly {
    messageId: string;
    isOutgoing?: boolean;
    messageType?: string;
    uiRowKey?: string;
  }[]
): void {
  if (prev.length === 0) return;
  if (next.length <= prev.length) return;
  const prevIds = new Set(prev.flatMap((m) => [m.messageId, m.uiRowKey ?? m.messageId]));
  for (let i = next.length - 1; i >= 0; i--) {
    const m = next[i]!;
    if (prevIds.has(m.messageId) || prevIds.has(m.uiRowKey ?? m.messageId)) break;
    if (m.messageType === 'system') continue;
    armChatMessageEnter(m.uiRowKey ?? m.messageId);
  }
}
