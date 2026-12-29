import { requireNativeModule } from 'expo';
import { Platform } from 'react-native';

const runtime = Platform.OS === 'android' ? requireNativeModule<{
  presentNativeChat(raw: string): Promise<void>;
  presentNativeProfile(raw: string): Promise<void>;
  configureNativeChat(raw: string): Promise<void>;
  closeNativeChat(id: number): Promise<void>;
}>('ChatThread') : null;
let runtimeContext: Record<string, unknown> = {};
export function setNativeChatRuntimeContext(context: Record<string, unknown>): void {
  runtimeContext = context;
  void runtime?.configureNativeChat(JSON.stringify(context));
}

export type NativeChatHostTarget = {
  conversationId: string;
  mode?: 'chat' | 'profile';
  destination?: 'members';
  resetStack?: boolean;
  entryPath?: string;
  sessionId?: number;
  from?: string;
  title?: string;
  online?: string;
  total?: string;
  targetMessageId?: string;
  returnTo?: string;
};

export type NativeChatHostPhase = 'prepared' | 'opening' | 'open' | 'closing';

export type NativeChatHostState = {
  target: NativeChatHostTarget | null;
  phase: NativeChatHostPhase | 'hidden';
  revision: number;
};

const EMPTY_STATE: NativeChatHostState = {
  target: null,
  phase: 'hidden',
  revision: 0,
};

let state = EMPTY_STATE;
const listeners = new Set<() => void>();

function publish(target: NativeChatHostTarget | null, phase: NativeChatHostState['phase']): void {
  state = { target, phase, revision: state.revision + 1 };
  for (const listener of [...listeners]) listener();
}

export function getNativeChatHostState(): NativeChatHostState {
  return state;
}

export function subscribeNativeChatHost(listener: () => void): () => void {
  listeners.add(listener);
  return () => listeners.delete(listener);
}

export function prepareNativeChatHost(target: NativeChatHostTarget): void {
  if (state.target?.conversationId === target.conversationId && state.phase !== 'hidden') return;
  publish(target, 'prepared');
}

export function openNativeChatHost(target: NativeChatHostTarget): void {
  if (state.target?.conversationId === target.conversationId && state.phase === 'open') return;
  if (state.target?.conversationId === target.conversationId && state.phase !== 'hidden') {
    publish(target, 'opening');
    return;
  }
  publish(target, 'opening');
}

export function markNativeChatHostOpen(expectedConversationId?: string, expectedSessionId?: number): void {
  if (expectedConversationId && state.target?.conversationId !== expectedConversationId) return;
  if (expectedSessionId != null && state.target?.sessionId !== expectedSessionId) return;
  if (!state.target || state.phase === 'open') return;
  publish(state.target, 'open');
}

export function closeNativeChatHost(): void {
  if (!state.target || state.phase === 'hidden' || state.phase === 'closing') return;
  publish(state.target, 'closing');
}

export function finishNativeChatHostClose(expectedConversationId?: string, expectedSessionId?: number): void {
  if (expectedConversationId && state.target?.conversationId !== expectedConversationId) return;
  if (expectedSessionId != null && state.target?.sessionId !== expectedSessionId) return;
  if (!state.target) return;
  if (state.target.sessionId != null) void runtime?.closeNativeChat(state.target.sessionId);
  publish(null, 'hidden');
}

let nativeEntryPath = '/chats';
let sessionSequence = 0;
export function setNativeChatEntryPath(path: string): void {
  nativeEntryPath = path.startsWith('/chat/') ? '/chats' : path;
}

/** Android entry points publish intent without pushing an Expo Chat route. */
export function presentNativeChat(target: NativeChatHostTarget): void {
  const entryPath = target.entryPath ?? nativeEntryPath;
  if (state.target?.mode !== 'profile' && state.target?.conversationId === target.conversationId &&
      state.target.entryPath === entryPath && state.target.targetMessageId === target.targetMessageId && state.phase !== 'hidden') return;
  const prepared = { ...target, entryPath, sessionId: target.sessionId ?? ++sessionSequence };
  // Create the native window before notifying React to attach business handlers.
  const presentation = runtime?.presentNativeChat(JSON.stringify({ ...runtimeContext, ...prepared }));
  publish(prepared, 'prepared');
  void presentation?.catch(() => finishNativeChatHostClose(prepared.conversationId, prepared.sessionId));
}

/** Native back restored a retained window/profile chain; no new presentation is requested. */
export function restoreNativeChatHost(target: NativeChatHostTarget): void {
  publish(target, 'open');
}

/** Native UI already created this session. Attach services without presenting it again. */
export function adoptNativeChatHost(target: NativeChatHostTarget): void {
  publish({ ...target, entryPath: target.entryPath ?? nativeEntryPath }, 'prepared');
}

export function tryPresentNativeProfile(kind: 'peer' | 'group', id: string, source: string, origin?: {
  x: number; y: number; width: number; height: number; avatarId?: number;
}, destination?: 'members'): boolean {
  if (!runtime || !runtimeContext.selfIdentityId) return false;
  if (!id.trim()) return false;
  const self = String(runtimeContext.selfIdentityId);
  const pair = [self, id].sort();
  const conversationId = kind === 'group' ? `group:${id}` : `p2p:${pair[0]}:${pair[1]}`;
  if (state.target?.mode === 'profile' && state.target.destination === destination && state.target.conversationId === conversationId &&
      state.target.entryPath === nativeEntryPath && state.phase !== 'hidden') return true;
  const target: NativeChatHostTarget = { conversationId,
    mode: 'profile', destination, entryPath: nativeEntryPath, sessionId: ++sessionSequence, from: source };
  const request = runtime.presentNativeProfile(JSON.stringify({ kind, id, source, origin, destination,
    sessionId: target.sessionId, entryPath: nativeEntryPath }));
  publish(target, 'prepared');
  void request.catch(() => finishNativeChatHostClose(target.conversationId, target.sessionId));
  return true;
}
