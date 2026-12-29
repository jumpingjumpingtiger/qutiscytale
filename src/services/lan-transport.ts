import type {
  AnnounceFileOptions,
  LanAckPayload,
  LanBdBroadcastPayload,
  LanGroupHeartbeatPayload,
  LanGroupPeerHelloPayload,
  LanGroupPayload,
  LanGroupSyncPayload,
  LanInboundMessage,
  LanPeerPayload,
  EnsureQuicPeerPinnedOptions,
  PullFileOptions,
  SendGroupOptions,
  SendGroupSyncOptions,
  SendP2pOptions,
  StartDiscoveryOptions,
} from 'lan-transport';
import { LanTransportNative } from 'lan-transport';
import { Platform } from 'react-native';
import { diag, shortId } from '@/utils/diag';

type DiscoveryState = { running: boolean; identityId?: string };

type ListenerMap = {
  peerDiscovered: Set<(peer: LanPeerPayload) => void>;
  peerLost: Set<(identityId: string) => void>;
  groupDiscovered: Set<(group: LanGroupPayload) => void>;
  groupLost: Set<(groupId: string) => void>;
  messageReceived: Set<(message: LanInboundMessage) => void>;
  ackReceived: Set<(ack: LanAckPayload) => void>;
  groupSync: Set<(sync: LanGroupSyncPayload) => void>;
  groupHeartbeat: Set<(hb: LanGroupHeartbeatPayload) => void>;
  groupPeerHello: Set<(hello: LanGroupPeerHelloPayload) => void>;
  onQuicSessionReady: Set<
    (payload: { peerIdentityId: string; quicFinger: string; connectionId: string }) => void
  >;
  connectionState: Set<
    (payload: {
      peerIdentityId: string;
      state: 'connecting' | 'connected' | 'disconnected' | 'failed';
    }) => void
  >;
  foreground: Set<(capable: boolean) => void>;
  discoveryState: Set<(payload: DiscoveryState) => void>;
  fileProgress: Set<
    (payload: { fileId: string; bytesTransferred: number; totalBytes: number }) => void
  >;
};

const listeners: ListenerMap = {
  peerDiscovered: new Set(),
  peerLost: new Set(),
  groupDiscovered: new Set(),
  groupLost: new Set(),
  messageReceived: new Set(),
  ackReceived: new Set(),
  groupSync: new Set(),
  groupHeartbeat: new Set(),
  groupPeerHello: new Set(),
  onQuicSessionReady: new Set(),
  connectionState: new Set(),
  foreground: new Set(),
  discoveryState: new Set(),
  fileProgress: new Set(),
};

let wired = false;

function ensureNativeSubscriptions() {
  if (wired || !LanTransportNative) return;
  wired = true;

  LanTransportNative.addListener('onPeerDiscovered', (peer) => {
    listeners.peerDiscovered.forEach((fn) => fn(peer));
  });
  LanTransportNative.addListener('onPeerLost', ({ identityId }) => {
    listeners.peerLost.forEach((fn) => fn(identityId));
  });
  LanTransportNative.addListener('onGroupDiscovered', (group) => {
    listeners.groupDiscovered.forEach((fn) => fn(group));
  });
  LanTransportNative.addListener('onGroupLost', ({ groupId }) => {
    listeners.groupLost.forEach((fn) => fn(groupId));
  });
  LanTransportNative.addListener('onMessageReceived', (message) => {
    listeners.messageReceived.forEach((fn) => fn(message));
  });
  LanTransportNative.addListener('onAckReceived', (ack) => {
    try {
      diag('wire/post-shell', 'in', {
        channel: 'tcp_ack',
        note: 'delivery receipt',
      });
    } catch {
      // ignore
    }
    listeners.ackReceived.forEach((fn) => fn(ack));
  });
  LanTransportNative.addListener('onGroupSync', (sync) => {
    listeners.groupSync.forEach((fn) => fn(sync as LanGroupSyncPayload));
  });
  LanTransportNative.addListener('onGroupHeartbeat', (hb) => {
    listeners.groupHeartbeat.forEach((fn) => fn(hb));
  });
  LanTransportNative.addListener('onGroupPeerHello', (hello) => {
    try {
      diag('gpeer-hello', 'js-event', {
        peer: shortId(hello?.fromIdentityId),
        group: shortId(hello?.groupId),
        to: shortId(hello?.toIdentityId),
        listeners: listeners.groupPeerHello.size,
      });
    } catch {
      // ignore
    }
    listeners.groupPeerHello.forEach((fn) => {
      try {
        fn(hello);
      } catch (e) {
        diag('gpeer-hello', 'js-listener-error', {
          err: e instanceof Error ? e.message : String(e),
        });
      }
    });
  });
  LanTransportNative.addListener('onQuicSessionReady', (payload) => {
    listeners.onQuicSessionReady.forEach((fn) => fn(payload));
  });
  LanTransportNative.addListener('onConnectionStateChanged', (payload) => {
    listeners.connectionState.forEach((fn) => fn(payload));
  });
  LanTransportNative.addListener('onForegroundStateChanged', ({ isForegroundCapable }) => {
    listeners.foreground.forEach((fn) => fn(isForegroundCapable));
  });
  LanTransportNative.addListener('onDiscoveryStateChanged', ({ running, identityId }) => {
    listeners.discoveryState.forEach((fn) => fn({ running: Boolean(running), identityId }));
  });
  LanTransportNative.addListener('onFileProgress', (payload) => {
    listeners.fileProgress.forEach((fn) =>
      fn({
        fileId: String(payload.fileId ?? ''),
        bytesTransferred: Number(payload.bytesTransferred ?? 0),
        totalBytes: Number(payload.totalBytes ?? 0),
      })
    );
  });
}

export const lanTransport = {
  isNativeAvailable(): boolean {
    if (Platform.OS === 'android') {
      if (!LanTransportNative) throw new Error('Android LanTransport module is required.');
      return LanTransportNative.isAvailable();
    }
    try {
      return Boolean(LanTransportNative?.isAvailable?.());
    } catch {
      return false;
    }
  },

  canShareFileNatively(): boolean {
    if (Platform.OS === 'android') {
      if (typeof LanTransportNative?.shareFile !== 'function') {
        throw new Error('Android native file sharing is required.');
      }
      return true;
    }
    return typeof LanTransportNative?.shareFile === 'function';
  },

  canOpenFileNatively(): boolean {
    if (Platform.OS === 'android') {
      if (typeof LanTransportNative?.openFile !== 'function') {
        throw new Error('Android native file opening is required.');
      }
      return true;
    }
    return typeof LanTransportNative?.openFile === 'function';
  },

  canSavePublicFileNatively(): boolean {
    if (Platform.OS === 'android') {
      if (typeof LanTransportNative?.savePublicFile !== 'function') {
        throw new Error('Android native public file saving is required.');
      }
      return true;
    }
    return typeof LanTransportNative?.savePublicFile === 'function';
  },

  isDiscoveryRunning(): boolean | null {
    if (Platform.OS === 'android') {
      if (!LanTransportNative?.isDiscoveryRunning) throw new Error('Android native discovery state is required.');
      return LanTransportNative.isDiscoveryRunning();
    }
    try {
      return LanTransportNative?.isDiscoveryRunning?.() ?? null;
    } catch {
      return null;
    }
  },

  async isGroupChannelOnline(groupType: string, boundLanHint: string | null): Promise<boolean | null> {
    if (Platform.OS === 'android') {
      if (!LanTransportNative?.isGroupChannelOnline) throw new Error('Android native group-presence evaluator is required.');
      return LanTransportNative.isGroupChannelOnline(groupType, boundLanHint);
    }
    if (typeof LanTransportNative?.isGroupChannelOnline !== 'function') return null;
    return Boolean(await LanTransportNative.isGroupChannelOnline(groupType, boundLanHint));
  },

  async discoveryLocationState(request: boolean): Promise<{ granted: boolean; canAskAgain: boolean; services: boolean } | null> {
    if (Platform.OS === 'android') {
      if (!LanTransportNative?.discoveryLocationState) throw new Error('Android native Wi-Fi permission state is required.');
      return LanTransportNative.discoveryLocationState(request);
    }
    if (typeof LanTransportNative?.discoveryLocationState !== 'function') return null;
    return LanTransportNative.discoveryLocationState(request);
  },

  recordPeerTraffic(identityId: string, timestamp: number): boolean {
    if (Platform.OS === 'android') {
      if (!LanTransportNative?.recordPeerTraffic) throw new Error('Android native peer-traffic store is required.');
      LanTransportNative.recordPeerTraffic(identityId, timestamp);
      return true;
    }
    try {
      if (!LanTransportNative?.recordPeerTraffic) return false;
      LanTransportNative.recordPeerTraffic(identityId, timestamp);
      return true;
    } catch { return false; }
  },

  notePeerLive(identityId: string, timestamp: number): boolean {
    if (Platform.OS === 'android') {
      if (!LanTransportNative?.notePeerLive) throw new Error('Android native discovery-liveness store is required.');
      LanTransportNative.notePeerLive(identityId, timestamp);
      return true;
    }
    try {
      if (!LanTransportNative?.notePeerLive) return false;
      LanTransportNative.notePeerLive(identityId, timestamp);
      return true;
    } catch { return false; }
  },

  markPeerDead(identityId: string, until: number): boolean {
    if (Platform.OS === 'android') {
      if (!LanTransportNative?.markPeerDead) throw new Error('Android native peer-failure store is required.');
      LanTransportNative.markPeerDead(identityId, until);
      return true;
    }
    try {
      if (!LanTransportNative?.markPeerDead) return false;
      LanTransportNative.markPeerDead(identityId, until);
      return true;
    } catch { return false; }
  },

  clearPeerDead(identityId: string): boolean {
    if (Platform.OS === 'android') {
      if (!LanTransportNative?.clearPeerDead) throw new Error('Android native peer-failure store is required.');
      LanTransportNative.clearPeerDead(identityId);
      return true;
    }
    try {
      if (!LanTransportNative?.clearPeerDead) return false;
      LanTransportNative.clearPeerDead(identityId);
      return true;
    } catch { return false; }
  },

  isPeerDead(identityId: string, now: number): boolean | null {
    if (Platform.OS === 'android') {
      if (!LanTransportNative?.isPeerDead) throw new Error('Android native peer-failure reader is required.');
      return LanTransportNative.isPeerDead(identityId, now);
    }
    try { return LanTransportNative?.isPeerDead?.(identityId, now) ?? null; }
    catch { return null; }
  },

  isPeerRecentlyLive(identityId: string, now: number, discoveryWindowMs: number, inboundWindowMs: number): boolean | null {
    if (Platform.OS === 'android') {
      if (!LanTransportNative?.isPeerRecentlyLive) throw new Error('Android native peer-liveness reader is required.');
      return LanTransportNative.isPeerRecentlyLive(identityId, now, discoveryWindowMs, inboundWindowMs);
    }
    try { return LanTransportNative?.isPeerRecentlyLive?.(identityId, now, discoveryWindowMs, inboundWindowMs) ?? null; }
    catch { return null; }
  },

  isPeerOrPublicKeyRecentlyLive(identityId: string, publicKey: string, now: number, discoveryWindowMs: number, inboundWindowMs: number): boolean | null {
    if (Platform.OS === 'android') {
      if (!LanTransportNative?.isPeerOrPublicKeyRecentlyLive) throw new Error('Android native identity liveness matcher is required.');
      return LanTransportNative.isPeerOrPublicKeyRecentlyLive(identityId, publicKey, now, discoveryWindowMs, inboundWindowMs);
    }
    try { return LanTransportNative?.isPeerOrPublicKeyRecentlyLive?.(identityId, publicKey, now, discoveryWindowMs, inboundWindowMs) ?? null; }
    catch { return null; }
  },

  filterLiveOutboxPeers<T extends { identityId: string; host?: string | null; port?: number | null }>(
    candidates: T[], now: number, discoveryWindowMs: number, inboundWindowMs: number,
  ): T[] | null {
    if (Platform.OS === 'android') {
      if (!LanTransportNative?.filterLiveOutboxPeers) throw new Error('Android native outbox peer filter is required.');
      return JSON.parse(LanTransportNative.filterLiveOutboxPeers(JSON.stringify(candidates), now, discoveryWindowMs, inboundWindowMs)) as T[];
    }
    try {
      const filter = LanTransportNative?.filterLiveOutboxPeers;
      if (!filter) return null;
      return JSON.parse(filter(JSON.stringify(candidates), now, discoveryWindowMs, inboundWindowMs)) as T[];
    } catch { return null; }
  },

  getLiveOutboxPeers<T extends { identityId: string; host?: string | null; port?: number | null }>(
    now: number, discoveryWindowMs: number, inboundWindowMs: number,
  ): T[] | null {
    if (Platform.OS === 'android') {
      if (!LanTransportNative?.getLiveOutboxPeers) throw new Error('Android native outbox peer selector is required.');
      return JSON.parse(LanTransportNative.getLiveOutboxPeers(now, discoveryWindowMs, inboundWindowMs)) as T[];
    }
    try {
      const getPeers = LanTransportNative?.getLiveOutboxPeers;
      if (!getPeers) return null;
      return JSON.parse(getPeers(now, discoveryWindowMs, inboundWindowMs)) as T[];
    } catch { return null; }
  },

  recordGroupHeartbeatSeen(groupId: string, identityId: string, timestamp: number): boolean {
    if (Platform.OS === 'android') {
      if (!LanTransportNative?.recordGroupHeartbeatSeen) throw new Error('Android native group-heartbeat store is required.');
      LanTransportNative.recordGroupHeartbeatSeen(groupId, identityId, timestamp);
      return true;
    }
    try {
      if (!LanTransportNative?.recordGroupHeartbeatSeen) return false;
      LanTransportNative.recordGroupHeartbeatSeen(groupId, identityId, timestamp);
      return true;
    } catch { return false; }
  },

  isGroupHeartbeatFresh(groupId: string, identityId: string, now: number, windowMs: number): boolean | null {
    if (Platform.OS === 'android') {
      if (!LanTransportNative?.isGroupHeartbeatFresh) throw new Error('Android native group-heartbeat reader is required.');
      return LanTransportNative.isGroupHeartbeatFresh(groupId, identityId, now, windowMs);
    }
    try { return LanTransportNative?.isGroupHeartbeatFresh?.(groupId, identityId, now, windowMs) ?? null; }
    catch { return null; }
  },

  clearGroupHeartbeats(groupId: string): boolean {
    if (Platform.OS === 'android') {
      if (!LanTransportNative?.clearGroupHeartbeats) throw new Error('Android native group-heartbeat store is required.');
      LanTransportNative.clearGroupHeartbeats(groupId);
      return true;
    }
    try {
      if (!LanTransportNative?.clearGroupHeartbeats) return false;
      LanTransportNative.clearGroupHeartbeats(groupId);
      return true;
    } catch { return false; }
  },

  isForegroundCapable(): boolean {
    if (Platform.OS === 'android') {
      if (!LanTransportNative?.getForegroundCapable) throw new Error('Android native foreground state is required.');
      return LanTransportNative.getForegroundCapable();
    }
    try {
      return LanTransportNative?.getForegroundCapable?.() ?? true;
    } catch {
      return true;
    }
  },

  async startDiscovery(options: StartDiscoveryOptions): Promise<void> {
    if (Platform.OS === 'android') {
      if (!LanTransportNative) throw new Error('Android LanTransport is required to start discovery.');
      const { ensureHermesAnchorReady } = await import('@/utils/security-seed');
      await ensureHermesAnchorReady();
      ensureNativeSubscriptions();
      await LanTransportNative.startActiveDiscovery();
      return;
    }
    if (LanTransportNative) {
      const { ensureHermesAnchorReady } = await import('@/utils/security-seed');
      await ensureHermesAnchorReady();
    }
    ensureNativeSubscriptions();
    if (!LanTransportNative) return;
    await LanTransportNative.startDiscovery(options);
  },

  /** Start from native SQLite state and return the owner used for immediate flush. */
  async startActiveDiscovery(): Promise<string | null> {
    if (LanTransportNative) {
      const { ensureHermesAnchorReady } = await import('@/utils/security-seed');
      await ensureHermesAnchorReady();
    }
    ensureNativeSubscriptions();
    if (!LanTransportNative) return null;
    return LanTransportNative.startActiveDiscovery();
  },

  async stopDiscovery(): Promise<void> {
    if (!LanTransportNative) return;
    await LanTransportNative.stopDiscovery();
  },

  async updateDiscoveryIdentity(options: {
    nickname?: string;
    publicKey?: string;
    /** agent.14 §3.3: pass together with nickname/publicKey to avoid a stale-sig window. */
    heartbeatTs?: number;
    heartbeatSig?: string;
  }): Promise<void> {
    if (!LanTransportNative?.updateDiscoveryIdentity) return;
    await LanTransportNative.updateDiscoveryIdentity(options);
  },

  /** agent.14 §3.3: periodic re-sign only — identity fields unchanged. */
  async updateIdentityHeartbeatSignature(ts: number, sig: string): Promise<void> {
    if (!LanTransportNative?.updateIdentityHeartbeatSignature) return;
    await LanTransportNative.updateIdentityHeartbeatSignature({ ts, sig });
  },

  /** agent.14 §4.4: replace the signed group-hb batch the beacon cycles through. */
  async updateGroupPresence(groups: LanGroupHeartbeatPayload[]): Promise<void> {
    if (!LanTransportNative?.updateGroupPresence) return;
    await LanTransportNative.updateGroupPresence({ groups });
  },

  /**
   * agent.14 §7.3/§7.6: one-shot signed BD round1/round2/commit UDP
   * broadcast. Best-effort and optional — platforms without this native API
   * (iOS, web) simply skip it; TCP unicast (`sendSystemToPeer`) remains the
   * reliable backup path used by every caller regardless.
   */
  async sendBdBroadcast(_payload: LanBdBroadcastPayload): Promise<void> {
    // agent.28: BD retired
  },

  async getQuicLinkTargets(): Promise<
    Array<{
      connectionId: string;
      peerIdentityId?: string;
      quicFinger: string;
      host: string;
      quicPort: number;
      verified: boolean;
    }>
  > {
    if (!LanTransportNative?.getQuicLinkTargets) return [];
    try {
      return (await LanTransportNative.getQuicLinkTargets()) ?? [];
    } catch {
      return [];
    }
  },

  async pushQuicLinkHeartbeats(options: {
    peers: Array<{
      peerIdentityId: string;
      identityHb?: Record<string, unknown>;
      groupHbs?: Record<string, unknown>[];
      groupAdv?: Record<string, unknown>;
    }>;
  }): Promise<void> {
    if (!LanTransportNative?.pushQuicLinkHeartbeats) return;
    await LanTransportNative.pushQuicLinkHeartbeats(options);
  },

  async prepareAndPushQuicLinkHeartbeats(options: {
    identityId: string;
    identityPub: string;
    nickname: string;
    installationId: string;
    groups: Array<Record<string, unknown>>;
  }): Promise<boolean> {
    if (!LanTransportNative?.prepareAndPushQuicLinkHeartbeats) return false;
    await LanTransportNative.prepareAndPushQuicLinkHeartbeats(JSON.stringify(options));
    return true;
  },

  async refreshQuicLinkHeartbeats(): Promise<void> {
    if (!LanTransportNative?.refreshQuicLinkHeartbeats) return;
    await LanTransportNative.refreshQuicLinkHeartbeats();
  },

  async sendGroupPeerHello(options: {
    peerIdentityId: string;
    payload: Record<string, unknown>;
  }): Promise<void> {
    if (!LanTransportNative?.sendGroupPeerHello) return;
    await LanTransportNative.sendGroupPeerHello(options);
  },

  async sendSignedGroupPeerHello(options: {
    selfIdentityId: string; peerIdentityId: string; groupId: string;
    ephemeralPub: string;
  }): Promise<boolean> {
    if (!LanTransportNative?.sendSignedGroupPeerHello) return false;
    await LanTransportNative.sendSignedGroupPeerHello(options);
    return true;
  },

  async connectPeer(identityId: string, host: string, port: number): Promise<void> {
    if (!LanTransportNative) {
      throw new Error('LAN transport native module is not linked');
    }
    await LanTransportNative.connectPeer(identityId, host, port);
  },

  async getWifiBssid(): Promise<string | null> {
    if (!LanTransportNative?.getWifiBssid) return null;
    try {
      return (await LanTransportNative.getWifiBssid()) ?? null;
    } catch {
      return null;
    }
  },

  async getWifiIpv4(): Promise<string | null> {
    if (!LanTransportNative?.getWifiIpv4) return null;
    try { return (await LanTransportNative.getWifiIpv4()) ?? null; }
    catch { return null; }
  },

  async getLanBoundHint(): Promise<string | null> {
    if (Platform.OS === 'android') {
      if (!LanTransportNative?.getLanBoundHint) throw new Error('Android native LAN-binding reader is required.');
      return (await LanTransportNative.getLanBoundHint()) ?? null;
    }
    if (typeof LanTransportNative?.getLanBoundHint !== 'function') return null;
    try { return (await LanTransportNative.getLanBoundHint()) ?? null; }
    catch { return null; }
  },

  async isLanBoundHintCompatible(boundLanHint: string | null): Promise<boolean | null> {
    if (Platform.OS === 'android') {
      if (!LanTransportNative?.isLanBoundHintCompatible) throw new Error('Android native LAN-binding evaluator is required.');
      return LanTransportNative.isLanBoundHintCompatible(boundLanHint);
    }
    if (typeof LanTransportNative?.isLanBoundHintCompatible !== 'function') return null;
    return Boolean(await LanTransportNative.isLanBoundHintCompatible(boundLanHint));
  },

  async importScannedRoomPassphraseQr(token: string): Promise<boolean> {
    if (!LanTransportNative?.importScannedRoomPassphraseQr) return false;
    return LanTransportNative.importScannedRoomPassphraseQr(token);
  },

  discardScannedRoomPassphraseQr(token: string): void {
    try { LanTransportNative?.discardScannedRoomPassphraseQr?.(token); } catch { /* best-effort token cleanup */ }
  },

  async getWifiSsid(): Promise<string | null> {
    if (!LanTransportNative?.getWifiSsid) return null;
    try {
      return (await LanTransportNative.getWifiSsid()) ?? null;
    } catch {
      return null;
    }
  },

  async getLocalEndpoint(): Promise<{
    host: string;
    port: number;
    quicPort?: number;
    quicCertFp?: string;
    quicReady?: boolean;
  } | null> {
    if (!LanTransportNative?.getLocalEndpoint) return null;
    try {
      return (await LanTransportNative.getLocalEndpoint()) ?? null;
    } catch {
      return null;
    }
  },

  async getQuicLocalInfo() {
    if (!LanTransportNative?.getQuicLocalInfo) return null;
    try {
      return (await LanTransportNative.getQuicLocalInfo()) ?? null;
    } catch {
      return null;
    }
  },

  async connectQuicPeer(options: {
    host: string;
    quicPort: number;
    quicCertFp?: string;
    identityId: string;
    force?: boolean;
  }): Promise<{ connectionId: string }> {
    if (!LanTransportNative?.connectQuicPeer) {
      throw new Error('QUIC native API not linked');
    }
    const quicCertFp = options.quicCertFp?.trim();
    if (!quicCertFp) {
      throw new Error('QUIC peer certificate fingerprint is required');
    }
    return LanTransportNative.connectQuicPeer({ ...options, quicCertFp });
  },

  async ensureQuicPeerPinnedNative(options: EnsureQuicPeerPinnedOptions): Promise<boolean> {
    if (!LanTransportNative?.ensureQuicPeerPinned) return false;
    await LanTransportNative.ensureQuicPeerPinned(options);
    return true;
  },

  async sendP2pMessage(options: SendP2pOptions): Promise<void> {
    if (!LanTransportNative) {
      throw new Error('LAN transport native module is not linked');
    }
    await LanTransportNative.sendP2pMessage(options);
  },

  async sendSystemMessageNative(options: {
    selfIdentityId: string;
    selfInstallationId: string;
    peerIdentityId: string;
    prefix: string;
    body: unknown;
    recipientEncPublicKey?: string;
    host?: string;
    port?: number;
    requireEncrypted?: boolean;
  }): Promise<boolean> {
    if (typeof LanTransportNative?.sendSystemMessageNative !== 'function') return false;
    await LanTransportNative.sendSystemMessageNative(JSON.stringify({
      peerIdentityId: options.peerIdentityId,
      prefix: options.prefix,
      body: options.body,
      recipientEncPublicKey: options.recipientEncPublicKey,
      host: options.host,
      port: options.port,
      requireEncrypted: options.requireEncrypted,
    }));
    return true;
  },

  canSendSystemMessageNative(): boolean {
    return typeof LanTransportNative?.sendSystemMessageNative === 'function';
  },

  async sendGroupMessage(options: SendGroupOptions): Promise<void> {
    if (!LanTransportNative) {
      throw new Error('LAN transport native module is not linked');
    }
    await LanTransportNative.sendGroupMessage(options);
  },

  async sendGroupSync(options: SendGroupSyncOptions): Promise<void> {
    if (!LanTransportNative) {
      throw new Error('LAN transport native module is not linked');
    }
    await LanTransportNative.sendGroupSync(options);
  },

  async sendAck(ack: LanAckPayload, peerIdentityId?: string): Promise<void> {
    if (!LanTransportNative) {
      throw new Error('LAN transport native module is not linked');
    }
    await LanTransportNative.sendAck({
      peerIdentityId: peerIdentityId ?? ack.ackTo ?? '',
      payload: ack,
    });
  },

  async createReceiptAck(selfIdentityId: string, ciphertext: string, ackType: LanAckPayload['ackType']): Promise<LanAckPayload | null> {
    if (!LanTransportNative?.createReceiptAck) return null;
    return LanTransportNative.createReceiptAck(selfIdentityId, ciphertext, ackType);
  },

  async sendReceiptAck(selfIdentityId: string, ciphertext: string, ackType: LanAckPayload['ackType'], peerIdentityId: string): Promise<boolean> {
    if (!LanTransportNative?.sendReceiptAck) return false;
    await LanTransportNative.sendReceiptAck(selfIdentityId, ciphertext, ackType, peerIdentityId);
    return true;
  },

  async prepareP2pDeliveryEnvelope(options: {
    selfIdentityId: string;
    peerIdentityId: string;
    conversationId: string;
    messageId: string;
    orderId: string;
    messageType: string;
    messageFrom: string;
    senderInstallationId: string;
    createdAt: number;
    ciphertext: string;
    protocolVersion: number;
  }): Promise<LanInboundMessage | null> {
    if (!LanTransportNative?.prepareP2pDeliveryEnvelope) return null;
    return LanTransportNative.prepareP2pDeliveryEnvelope(options);
  },

  async announceFile(options: AnnounceFileOptions): Promise<void> {
    if (!LanTransportNative) {
      throw new Error('LAN transport native module is not linked');
    }
    await LanTransportNative.announceFile(options);
  },

  async removeAnnouncedFile(fileId: string): Promise<void> {
    if (!LanTransportNative) return;
    await LanTransportNative.removeAnnouncedFile(fileId);
  },

  async pullFile(options: PullFileOptions): Promise<{
    localUri: string;
    fileName?: string;
    fileSize?: number;
    fileHash?: string;
  }> {
    if (!LanTransportNative) {
      throw new Error('LAN transport native module is not linked');
    }
    return LanTransportNative.pullFile(options);
  },

  async pullChatFile(options: import('lan-transport').PullChatFileOptions): Promise<{
    localUri: string;
    fileName?: string;
    fileSize?: number;
    fileHash?: string;
  }> {
    if (!LanTransportNative?.pullChatFile) {
      throw new Error('LAN transport native module is not linked');
    }
    return LanTransportNative.pullChatFile(options);
  },

  async shareFile(options: {
    uri: string;
    mimeType?: string;
    title?: string;
    fileName?: string;
  }): Promise<void> {
    if (!LanTransportNative?.shareFile) {
      throw new Error('LAN transport native module is not linked');
    }
    await LanTransportNative.shareFile(options);
  },

  async openFile(options: {
    uri: string;
    mimeType?: string;
    fileName?: string;
  }): Promise<void> {
    if (!LanTransportNative?.openFile) {
      throw new Error('LAN transport native module is not linked');
    }
    await LanTransportNative.openFile(options);
  },


  async savePublicFile(options: {
    uri: string;
    mimeType?: string;
    fileName?: string;
  }): Promise<{ uri: string; fileName?: string }> {
    if (!LanTransportNative?.savePublicFile) {
      throw new Error('LAN transport native module is not linked');
    }
    return LanTransportNative.savePublicFile(options);
  },

  onPeerDiscovered(listener: (peer: LanPeerPayload) => void) {
    ensureNativeSubscriptions();
    listeners.peerDiscovered.add(listener);
    return () => listeners.peerDiscovered.delete(listener);
  },

  onDiscoveryStateChanged(listener: (payload: DiscoveryState) => void) {
    ensureNativeSubscriptions();
    listeners.discoveryState.add(listener);
    return () => listeners.discoveryState.delete(listener);
  },

  onPeerLost(listener: (identityId: string) => void) {
    ensureNativeSubscriptions();
    listeners.peerLost.add(listener);
    return () => listeners.peerLost.delete(listener);
  },

  onGroupDiscovered(listener: (group: LanGroupPayload) => void) {
    ensureNativeSubscriptions();
    listeners.groupDiscovered.add(listener);
    return () => listeners.groupDiscovered.delete(listener);
  },

  onMessageReceived(listener: (message: LanInboundMessage) => void) {
    ensureNativeSubscriptions();
    listeners.messageReceived.add(listener);
    return () => listeners.messageReceived.delete(listener);
  },

  onAckReceived(listener: (ack: LanAckPayload) => void) {
    ensureNativeSubscriptions();
    listeners.ackReceived.add(listener);
    return () => listeners.ackReceived.delete(listener);
  },

  onGroupSync(listener: (sync: LanGroupSyncPayload) => void) {
    ensureNativeSubscriptions();
    listeners.groupSync.add(listener);
    return () => listeners.groupSync.delete(listener);
  },

  onGroupHeartbeat(listener: (hb: LanGroupHeartbeatPayload) => void) {
    ensureNativeSubscriptions();
    listeners.groupHeartbeat.add(listener);
    return () => listeners.groupHeartbeat.delete(listener);
  },

  onGroupPeerHello(listener: (hello: LanGroupPeerHelloPayload) => void) {
    ensureNativeSubscriptions();
    listeners.groupPeerHello.add(listener);
    return () => listeners.groupPeerHello.delete(listener);
  },

  onQuicSessionReady(
    listener: (payload: {
      peerIdentityId: string;
      quicFinger: string;
      connectionId: string;
    }) => void
  ) {
    ensureNativeSubscriptions();
    listeners.onQuicSessionReady.add(listener);
    return () => listeners.onQuicSessionReady.delete(listener);
  },

  onConnectionStateChanged(
    listener: (payload: {
      peerIdentityId: string;
      state: 'connecting' | 'connected' | 'disconnected' | 'failed';
    }) => void
  ) {
    ensureNativeSubscriptions();
    listeners.connectionState.add(listener);
    return () => listeners.connectionState.delete(listener);
  },

  onForegroundChanged(listener: (capable: boolean) => void) {
    ensureNativeSubscriptions();
    listeners.foreground.add(listener);
    return () => listeners.foreground.delete(listener);
  },

  onFileProgress(
    listener: (payload: {
      fileId: string;
      bytesTransferred: number;
      totalBytes: number;
    }) => void
  ) {
    ensureNativeSubscriptions();
    listeners.fileProgress.add(listener);
    return () => listeners.fileProgress.delete(listener);
  },
};
