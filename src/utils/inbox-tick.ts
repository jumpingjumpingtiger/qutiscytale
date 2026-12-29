/** Lets services (group fan-out, etc.) refresh open chat UI without importing the provider. */

let tick: (() => void) | null = null;

export function bindInboxTick(handler: (() => void) | null): void {
  tick = handler;
}

export function requestInboxTick(): void {
  tick?.();
}
