import type { ChatMenuAction, ChatMenuAnchor } from '@/components/chat-message-menu';

export type ChatMessageMenuRequest = {
  anchor: ChatMenuAnchor;
  actions: ChatMenuAction[];
  /** When true, render as root overlay (not Modal) so the IME stays open. */
  preserveIme: boolean;
  onClose: () => void;
};

type HostListener = (request: ChatMessageMenuRequest | null) => void;

let hostListener: HostListener | null = null;

export function registerChatMessageMenuHost(listener: HostListener | null): void {
  hostListener = listener;
}

export function presentChatMessageMenu(request: ChatMessageMenuRequest): void {
  hostListener?.(request);
}

export function dismissChatMessageMenu(): void {
  hostListener?.(null);
}
