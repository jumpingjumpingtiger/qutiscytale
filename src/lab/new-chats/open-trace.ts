import { diag } from '@/utils/diag';

let active: { id: string; start: number; phases: Set<string> } | null = null;

export function startNativeChatOpen(id: string): void {
  active = { id, start: Date.now(), phases: new Set() };
  markNativeChatOpen(id, 'tap');
}

export function markNativeChatOpen(id: string, phase: string): void {
  if (!active || active.id !== id || active.phases.has(phase)) return;
  active.phases.add(phase);
  diag('lab/open', phase, { ms: Date.now() - active.start });
}
