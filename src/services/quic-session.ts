/**
 * agent.28 — JS helpers for QUIC endpoint notes (UDP ep → dial → STEP3 bind).
 * Native owns verified conn tables; business send must use verified identity path.
 */

import type { QuicLocalInfo } from 'lan-transport';
import { Platform } from 'react-native';

import { lanTransport } from '@/services/lan-transport';

export async function fetchQuicLocalInfo(): Promise<QuicLocalInfo | null> {
  try {
    return (await lanTransport.getQuicLocalInfo?.()) ?? null;
  } catch {
    return null;
  }
}

/**
 * Dial exporter/importer over QUIC using QR pins, then wait until native marks verified.
 */
export async function ensureQuicPeerPinned(params: {
  peerIdentityId: string;
  host: string;
  quicPort: number;
  quicCertFp: string;
  timeoutMs?: number;
}): Promise<void> {
  if (!lanTransport.isNativeAvailable()) {
    throw new Error('LAN native module not available — use a custom Android build');
  }
  const quicPort = params.quicPort;
  const quicCertFp = params.quicCertFp.trim().toLowerCase();
  if (quicPort <= 0 || !quicCertFp) {
    throw new Error('QR missing QUIC endpoint — refresh on the broadcaster');
  }

  const timeoutMs = params.timeoutMs ?? 30_000;

  // Android keeps pinning, dialing, and verified-session waiting in Kotlin.
  // Older binaries and non-Android platforms continue through the event fallback.
  if (Platform.OS === 'android') {
    const handledNatively = await lanTransport.ensureQuicPeerPinnedNative({
      identityId: params.peerIdentityId,
      host: params.host,
      quicPort,
      quicCertFp,
      timeoutMs,
    });
    if (handledNatively) return;
  }

  const waitVerified = () =>
    new Promise<void>((resolve, reject) => {
      const timer = setTimeout(() => {
        cleanup();
        reject(new Error('QUIC handshake timed out — keep both apps in foreground'));
      }, timeoutMs);
      const cleanup = () => {
        clearTimeout(timer);
        unsubReady();
        unsubState?.();
      };
      const unsubReady = lanTransport.onQuicSessionReady(({ peerIdentityId }) => {
        if (peerIdentityId !== params.peerIdentityId) return;
        cleanup();
        resolve();
      });
      const unsubState =
        typeof lanTransport.onConnectionStateChanged === 'function'
          ? lanTransport.onConnectionStateChanged(({ peerIdentityId, state }) => {
              if (peerIdentityId !== params.peerIdentityId) return;
              if (state === 'connected') {
                cleanup();
                resolve();
              } else if (state === 'failed') {
                cleanup();
                reject(new Error('QUIC connection failed'));
              }
            })
          : undefined;
    });

  const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));

  let lastError: unknown;
  for (let attempt = 0; attempt < 2; attempt += 1) {
    try {
      const verified = waitVerified();
      const dialResult = await lanTransport.connectQuicPeer({
        identityId: params.peerIdentityId,
        host: params.host,
        quicPort,
        quicCertFp,
        force: true,
      });
      if (dialResult.connectionId) {
        await Promise.race([verified, sleep(1_500)]);
        return;
      }
      await verified;
      return;
    } catch (e) {
      lastError = e;
      const msg = e instanceof Error ? e.message : '';
      if (/verified|connected|existing|skip/i.test(msg)) return;
      if (attempt === 0) await sleep(400);
    }
  }
  throw lastError instanceof Error ? lastError : new Error('QUIC handshake failed');
}
