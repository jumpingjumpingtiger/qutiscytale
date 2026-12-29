/**
 * Hermes runtime stack entropy anchor (agent.seed.MD + agent.14 §7.7).
 * This is an additional same-package/build protocol parameter: matching
 * signed builds derive the same value across devices and include it in the
 * native package seed used by LAN communication. It raises the bar against
 * clients that only copy the public protocol. It is not per-user or per-device
 * tracking, and it is not a secret that can withstand a capable
 * sideload/runtime extractor.
 *
 * Computes ONLY the hermesAnchor hash and injects it one-way into native.
 * Never returns packageSeed / K(slot) to JS (7.7.1).
 */

import * as Crypto from 'expo-crypto';
import { LanTransportNative } from 'lan-transport';
import { ANCHOR_BUILD_INPUT } from './anchor-build.generated';

/**
 * Deliberate throw to capture the compiled Hermes/HBC location.
 * Do not rename or flatten — Release offsets are the build-specific input.
 */
function _hermesEntropyAnchor(): string {
  try {
    throw new Error('HERMES_MEMORY_ANCHOR');
  } catch (e: unknown) {
    const err = e as { stack?: string };
    const stack = err?.stack?.trim();
    if (!stack) throw new Error('Hermes runtime stack is unavailable; LAN anchor cannot be derived');
    // Only hash the throw site's first frame. Hashing the entire stack also
    // captures whoever happened to call bootstrap first, which can differ
    // between screens/devices even when the signed JS bundle is identical.
    const lines = stack.split(/\r?\n/).map((line) => line.trim()).filter(Boolean);
    const frame = lines.slice(1).find((line) => line.startsWith('at '));
    if (!frame) throw new Error('Hermes runtime anchor frame is unavailable; LAN anchor cannot be derived');
    return frame;
  }
}

/**
 * SHA-256 of the Hermes throw-site frame (+ function toString). This excludes
 * caller-stack differences: the same Release AAB yields the same anchor across
 * devices, while rebuilding HBC changes its compiled location.
 */
export async function computeHermesAnchorHash(): Promise<string> {
  if (__DEV__) {
    return Crypto.digestStringAsync(
      Crypto.CryptoDigestAlgorithm.SHA256,
      'DEV_MODE_MOCK_HERMES_STACK|_hermesEntropyAnchor'
    );
  }
  const rawStack = _hermesEntropyAnchor();
  const entropyPayload = `HERMES_HBC_ANCHOR_V2|${ANCHOR_BUILD_INPUT}|${rawStack}|${_hermesEntropyAnchor.toString()}`;
  return Crypto.digestStringAsync(Crypto.CryptoDigestAlgorithm.SHA256, entropyPayload);
}

/**
 * One-way inject into native LanShell. Native never echoes packageSeed back.
 * Call once at boot before LAN seal/open.
 */
export async function injectHermesAnchorIntoNative(): Promise<{
  injected: boolean;
}> {
  const hash = await computeHermesAnchorHash();
  if (!LanTransportNative?.setShellHermesAnchor) {
    // Web / Expo Go has no native package-seed owner.
    return { injected: false };
  }
  // Preserve native rejection details. In particular, a different second
  // anchor in one process is a compatibility/security failure, not a missing
  // module; callers must fail closed for LAN and surface the real cause.
  await LanTransportNative.setShellHermesAnchor(hash);
  return { injected: true };
}

/** Shared boot barrier; callers outside AppProvider must also wait for injection. */
let anchorInitialization: Promise<void> | null = null;
export function ensureHermesAnchorReady(): Promise<void> {
  if (!anchorInitialization) {
    anchorInitialization = injectHermesAnchorIntoNative().then(({ injected }) => {
      if (!injected) throw new Error('Hermes anchor injection failed');
    }).catch((error: unknown) => {
      anchorInitialization = null;
      throw error;
    });
  }
  return anchorInitialization;
}
