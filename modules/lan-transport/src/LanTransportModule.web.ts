import { NativeModule, registerWebModule } from 'expo';

import type { LanTransportEvents } from './LanTransport.types';

class LanTransportModule extends NativeModule<LanTransportEvents> {
  async openGroupContent(): Promise<{ status: 'missing' }> { return { status: 'missing' }; }
  async configurePlazas(_ids?: string[], _ownerIdentityId?: string, _sessionGeneration?: number): Promise<boolean> { throw new Error('Public UDP plazas require the Android native build'); }
  async syncPlazasFromLocalState(_sessionGeneration?: number): Promise<{ ownerIdentityId: string | null; enabled: boolean; configured: boolean }> { return { ownerIdentityId: null, enabled: false, configured: false }; }
  async setPlazaUdpEnabled(_enabled: boolean, _sessionGeneration?: number): Promise<{ ownerIdentityId: string | null; enabled: boolean; configured: boolean }> { return { ownerIdentityId: null, enabled: false, configured: false }; }
  async stopPlazas(_ownerIdentityId?: string, _sessionGeneration?: number): Promise<void> {}
  async setPlazaAdverts(): Promise<void> {}
  async getPlazaDirectory(): Promise<string> { return '[]'; }
  async removePlazaFiles(): Promise<void> {}
  async prunePlazaFiles(): Promise<void> {}
  async prunePlazaFilesFromLocalState(): Promise<void> {}
  async preparePlazaFile(): Promise<never> { throw new Error('Public UDP plazas require the Android native build'); }
  async sendPlazaPacket(): Promise<void> { throw new Error('Public UDP plazas require the Android native build'); }
  isAvailable(): boolean {
    return false;
  }
  isDiscoveryRunning(): boolean {
    return false;
  }
  async isLanBoundHintCompatible(): Promise<boolean> { return false; }
  recordPeerTraffic(): void {}
  notePeerLive(): void {}
  markPeerDead(): void {}
  clearPeerDead(): void {}
  isPeerDead(): boolean { return false; }
  isPeerRecentlyLive(): boolean { return false; }
  filterLiveOutboxPeers(): string { return '[]'; }

  async storeIdentitySecret(): Promise<void> { throw new Error('Android Keystore is unavailable on web'); }
  async storeIdentitySecrets(): Promise<void> { throw new Error('Android Keystore is unavailable on web'); }
  async loadIdentitySecret(): Promise<string | null> { return null; }
  async deleteIdentitySecret(): Promise<void> {}
  async deleteIdentityKeyMaterial(): Promise<void> {}
  async signStoredIdentityMessage(): Promise<string> { throw new Error('Android Keystore is unavailable on web'); }
  async signStoredIdentitySecret(): Promise<string> { throw new Error('Android Keystore is unavailable on web'); }
  async openStoredIdentityPrekey(): Promise<string> { throw new Error('Android Keystore is unavailable on web'); }
  async createIdentityKeyMaterial(): Promise<{ identityId: string; publicKey: string; encPublicKey: string }> { throw new Error('Android Keystore is unavailable on web'); }
  async createIdentityEncKeyMaterial(): Promise<{ publicKey: string }> { throw new Error('Android Keystore is unavailable on web'); }
  async createGroupRootMaterial(): Promise<{ keyHandle: string; publicKey: string; signature: string }> { throw new Error('Android Keystore is unavailable on web'); }
  async adoptGroupRootKey(): Promise<void> { throw new Error('Android Keystore is unavailable on web'); }
  async createGroupGrantKeyPair(): Promise<{ publicKey: string }> { throw new Error('Android Keystore is unavailable on web'); }

  async getLocalEndpoint(): Promise<{ host: string; port: number } | null> {
    return null;
  }

  async getQuicLocalInfo(): Promise<null> {
    return null;
  }

  async connectQuicPeer(): Promise<{ connectionId: string }> {
    throw new Error('LAN transport is unavailable on this platform');
  }

  async ensureQuicPeerPinned(): Promise<void> {
    throw new Error('LAN transport is unavailable on this platform');
  }

  async startDiscovery(): Promise<void> {
    // Web / Expo Go without custom native: LAN mDNS is not available.
  }

  async stopDiscovery(): Promise<void> {}

  async connectPeer(): Promise<void> {
    throw new Error('LAN transport is unavailable on this platform');
  }

  async disconnectPeer(): Promise<void> {}

  async getWifiBssid(): Promise<string | null> {
    return null;
  }

  async getWifiIpv4(): Promise<string | null> {
    return null;
  }

  async importScannedRoomPassphraseQr(): Promise<boolean> { return false; }
  discardScannedRoomPassphraseQr(): void {}

  async discoveryLocationState(_request: boolean): Promise<{ granted: boolean; canAskAgain: boolean; services: boolean }> {
    return { granted: false, canAskAgain: true, services: false };
  }

  async getWifiSsid(): Promise<string | null> {
    return null;
  }

  async sendP2pMessage(): Promise<void> {
    throw new Error('LAN transport is unavailable on this platform');
  }

  async sendGroupMessage(): Promise<void> {
    throw new Error('LAN transport is unavailable on this platform');
  }

  async sendGroupSync(): Promise<void> {
    throw new Error('LAN transport is unavailable on this platform');
  }

  async sendAck(): Promise<void> {
    throw new Error('LAN transport is unavailable on this platform');
  }

  async updateIdentityHeartbeatSignature(): Promise<void> {
    // web: no native LAN beacon
  }

  async updateGroupPresence(): Promise<void> {
    // web: no native LAN beacon
  }

  async sendBdBroadcast(): Promise<void> {
    // web: no native LAN beacon
  }

  async configurePlayIntegrity(): Promise<{ cloudProjectNumber: number; decodeConfigured: boolean }> {
    return { cloudProjectNumber: 0, decodeConfigured: false };
  }

  async refreshPlayIntegrity(): Promise<{
    state: string;
    reason: string;
    checkedAtMs: number;
    raiseBar: boolean;
    blockLan: boolean;
  }> {
    return {
      state: 'unavailable',
      reason: 'web',
      checkedAtMs: 0,
      raiseBar: false,
      blockLan: false,
    };
  }

  async getPlayIntegrityStatus(): Promise<{
    state: string;
    reason: string;
    checkedAtMs: number;
    raiseBar: boolean;
    blockLan: boolean;
  }> {
    return this.refreshPlayIntegrity();
  }

  async getQuicCertInfo(): Promise<{
    fingerprintSha256: string;
    attested: boolean;
    androidKeyStore: boolean;
    challengeTsMs: number;
    chainLength: number;
    allowSoftwareQuicCert: boolean;
  }> {
    return {
      fingerprintSha256: '',
      attested: false,
      androidKeyStore: false,
      challengeTsMs: 0,
      chainLength: 0,
      allowSoftwareQuicCert: true,
    };
  }

  async getQuicLinkTargets(): Promise<[]> {
    return [];
  }

  async pushQuicLinkHeartbeats(): Promise<void> {
    // web: no native QUIC
  }

  async sendGroupPeerHello(): Promise<void> {
    // web: no native QUIC
  }

  async removeAnnouncedFile(): Promise<void> {}

  async announceFile(): Promise<void> {
    throw new Error('LAN transport is unavailable on this platform');
  }

  async pullFile(): Promise<{ localUri: string }> {
    throw new Error('LAN transport is unavailable on this platform');
  }

  async pullChatFile(): Promise<{ localUri: string }> {
    throw new Error('LAN transport is unavailable on this platform');
  }

  async shareFile(): Promise<void> {
    throw new Error('LAN transport is unavailable on this platform');
  }

  async savePublicFile(): Promise<{ uri: string; fileName?: string }> {
    throw new Error('LAN transport is unavailable on this platform');
  }

  getForegroundCapable(): boolean {
    return false;
  }

  async getShellPublicInfo(): Promise<{
    appVer: string;
    packageName?: string;
    versionCode?: number;
    firstInstallTime?: number;
    installerPackage?: string;
    deviceSdkInt?: number;
    targetSdkInt?: number;
    signingCertShort?: string;
    gateway?: string;
    ssid?: string;
    bssidPrefix?: string;
    magicShort: string;
    magicPrev?: string;
    magicNext?: string;
    pinStatus?: string;
    hermesReady?: boolean;
    slot?: number;
    findMoreWithBssid?: boolean;
  }> {
    return {
      appVer: '1.0.0',
      magicShort: '-----',
      magicPrev: '-----',
      magicNext: '-----',
      pinStatus: 'dev_unpinned',
      hermesReady: false,
      slot: 0,
      findMoreWithBssid: false,
    };
  }

  async setShellHermesAnchor(_sha256Hex: string): Promise<void> {
    // web: no native shell
  }

  async setShellRoomSecret(_hex: string): Promise<void> {
    // web: no native shell
  }

  async setFindMoreWithBssid(_enabled: boolean): Promise<void> {
    // web: no native shell
  }

  getFindMoreWithBssid(): boolean {
    return false;
  }

  async refreshShellNetworkMaterial(): Promise<void> {
    // web: no native Wi-Fi identity cache
  }

  async sealShell(payload: string): Promise<string> {
    return payload;
  }

  async openShell(wire: string): Promise<{ ok: boolean; envelope?: string; code?: string }> {
    return { ok: true, envelope: wire };
  }
}

export default registerWebModule(LanTransportModule, 'LanTransport');
