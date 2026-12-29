import { createContext, use, useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { requireNativeModule } from 'expo';
import type { SQLiteDatabase } from 'expo-sqlite';
import { Platform } from 'react-native';
import { repo } from '@/db/repository';
import { LanTransportNative } from 'lan-transport';
import { useApp } from '@/providers/app-provider';
import { plazaRepo, type PlazaMessage, type PlazaSubscription } from '@/services/plazas';
import { isChatTargetBlocked } from '@/services/chat-blocks';
import { warmPlazaMessages } from '@/services/plaza-media';
import { parsePlazaPacket, validPlazaInfo, type PlazaFile, type PlazaInfo, type PlazaPacket, type PlazaQuote, type PlazaLikePacket } from '@/services/plaza-protocol';
import { randomHex } from '@/utils/crypto';

export type PlazaContextValue = {
  plazas: PlazaSubscription[];
  discovered: (PlazaInfo & { nickname: string; seenAt: number })[];
  messages: Record<string, PlazaMessage[]>;
  likes: Record<string, { counts: Record<string, number>; mine: string[] }>;
  historyVersions: Record<string, number>;
  online: boolean; enabled: boolean; error: string | null;
  setEnabled(enabled: boolean): void;
  join(info: PlazaInfo, nickname?: string): Promise<void>;
  leave(id: string): Promise<void>;
  clear(id: string): Promise<void>;
  loadRoom(id: string): Promise<{ messages: PlazaMessage[]; likes: { counts: Record<string, number>; mine: string[] } } | null>;
  reading(id: string | null): void;
  send(id: string, text: string, quote?: PlazaQuote, asset?: { uri: string; name?: string; mimeType?: string; width?: number; height?: number }): Promise<void>;
  like(id: string, targetMessageId: string): Promise<boolean>;
};
const PlazaContext = createContext<PlazaContextValue | null>(null);
const PLAZA_UDP_ENABLED_SETTING = 'qc.plazaUdpEnabled.v1';
let nextPlazaSessionGeneration = 0;
type NativePlazaPacketEvents = {
  addListener(name: 'onNativePlazaPacketError', listener: (event: { message: string }) => void): { remove(): void };
};
const nativePlazaPacketEvents = Platform.OS === 'android'
  ? requireNativeModule<NativePlazaPacketEvents>('ChatThread')
  : null;

export function PlazaProviderCore({ children, db }: { children: ReactNode; db: SQLiteDatabase | null }) {
  const { activeIdentity } = useApp();
  return <PlazaSession key={activeIdentity?.identityId ?? 'none'} db={db}>{children}</PlazaSession>;
}

function PlazaSession({ children, db }: { children: ReactNode; db: SQLiteDatabase | null }) {
  const { activeIdentity, ready, networkRevision, refreshBadges } = useApp();
  const owner = activeIdentity?.identityId ?? '';
  const nativeAndroidOwnsDirectory = Platform.OS === 'android';
  const nativeAndroidServicesMissing = Platform.OS === 'android' &&
    (!plazaRepo.hasNativeRead() || !plazaRepo.hasNativeIncomingPacketProcessor() ||
      !LanTransportNative?.syncPlazasFromLocalState || !LanTransportNative.setPlazaUdpEnabled);
  const [plazas, setPlazas] = useState<PlazaSubscription[]>([]);
  const [discovered, setDiscovered] = useState<PlazaContextValue['discovered']>([]);
  const [messages, setMessages] = useState<PlazaContextValue['messages']>({});
  const [likes, setLikes] = useState<PlazaContextValue['likes']>({});
  const [historyVersions, setHistoryVersions] = useState<Record<string, number>>({});
  const [connectedKey, setConnectedKey] = useState<string | null>(null);
  const [nativeSession, setNativeSession] = useState<{ ownerIdentityId: string | null; enabled: boolean; configured: boolean } | null>(null);
  const [enabled, setEnabled] = useState(true);
  const [error, setError] = useState<string | null>(() =>
    nativeAndroidServicesMissing ? 'Native Plaza services are unavailable. Update the app to continue.' : null
  );
  const readingRef = useRef<string | null>(null);
  const subscriptionsRef = useRef(plazas);
  const projectionOwnerRef = useRef(owner);
  const discoveredContentRef = useRef('');
  const roomRefreshDirtyRef = useRef(new Set<string>());
  const roomRefreshActiveRef = useRef(new Set<string>());
  const applyMessageProjection = useCallback((plazaId: string, rows: PlazaMessage[]) => {
    // On current Android, native directory/feed views read their rows from
    // SQLite and subscribe to NativeChatChanges. The RN row/message projection
    // remains only for iOS.
    if (nativeAndroidOwnsDirectory) return;
    setMessages((previous) => ({ ...previous, [plazaId]: rows }));
    void warmPlazaMessages(rows).catch(() => undefined);
  }, [nativeAndroidOwnsDirectory]);
  const applyLikeProjection = useCallback((plazaId: string, snapshot: { counts: Record<string, number>; mine: string[] }) => {
    // The Android native feed reads reaction counts and the local reaction set
    // from SQLite when it refreshes. Retain this projection only for the iOS
    // React Native feed.
    if (Platform.OS !== 'android') setLikes((previous) => ({ ...previous, [plazaId]: snapshot }));
  }, []);
  useLayoutEffect(() => { subscriptionsRef.current = plazas; }, [plazas]);
  const alive = useRef(true);
  useLayoutEffect(() => {
    readingRef.current = null;
  }, [owner]);
  const applyDiscoveredSnapshot = useCallback((snapshot: string) => {
    if (nativeAndroidOwnsDirectory) return;
    try {
      const next = JSON.parse(snapshot) as PlazaContextValue['discovered'];
      // Native refreshes the 12-second expiry clock every three seconds. Keep
      // seenAt fresh in the native source of truth, but avoid rerendering every
      // Plaza consumer unless the visible directory actually changes.
      const contentKey = JSON.stringify(next.map(({ plazaId, name, nickname }) => [plazaId, name, nickname]));
      if (contentKey === discoveredContentRef.current) return;
      discoveredContentRef.current = contentKey;
      setDiscovered(next);
    } catch {
      // Ignore malformed snapshots; the next native publication repairs state.
    }
  }, [nativeAndroidOwnsDirectory]);
  useEffect(() => {
    alive.current = true;
    return () => {
      alive.current = false;
      // Android discovery/session ownership is process-native. A React remount
      // (including an active-identity key change) must not stop the session;
      // the native identity transaction already fences and reconfigures it.
      if (Platform.OS !== 'android') {
        void LanTransportNative?.stopPlazas(owner || undefined, ++nextPlazaSessionGeneration);
      }
    };
  }, [owner]);
  const sendingRef = useRef(false);
  const enabledTouchedRef = useRef(false);
  const refreshLane = useRef<Promise<void>>(Promise.resolve());
  const ids = plazas.filter((p) => p.joined).map((p) => p.plazaId).sort().join(',');
  const subscriptionRevision = Platform.OS === 'android' && LanTransportNative?.syncPlazasFromLocalState ? 'native' : ids;
  const advertMetadata = Platform.OS === 'android' ? '' : JSON.stringify(plazas.filter((p) => p.joined).map(({ plazaId, name, nickname }) => ({ plazaId, name, nickname })));
  // Android subscription membership is applied directly by the native
  // mutation/transport path. Keep connection state stable while RN refreshes
  // the visible directory after a join or leave.
  const connectionKey = `${owner}:${networkRevision}:${subscriptionRevision}`;
  const sessionEnabledRevision = Platform.OS === 'android' ? 'native' : String(enabled);
  const online = !!LanTransportNative && enabled && ready && (Platform.OS === 'android'
    ? nativeSession?.ownerIdentityId === owner && nativeSession.enabled && nativeSession.configured
    : connectedKey === connectionKey);

  useEffect(() => {
    if (!owner) return;
    // Android restores the authoritative UDP preference with the native Plaza
    // session snapshot below; do not issue a duplicate Expo SQLite read.
    if (Platform.OS === 'android') return;
    let disposed = false;
    enabledTouchedRef.current = false;
    void repo.getSetting(db, PLAZA_UDP_ENABLED_SETTING).then((value) => {
      if (disposed || enabledTouchedRef.current) return;
      if (value === '0' || value === '1') setEnabled(value === '1');
    }).catch((e) => { if (!disposed) setError(String(e)); });
    return () => { disposed = true; };
  }, [db, owner, refreshBadges]);

  const refresh = useCallback(() => {
    const task = refreshLane.current.then(async () => {
      if (!owner || !alive.current) return;
      // Current Android directory surfaces query the native SQLite owner;
      // hydrating the same subscription array into React has no Android UI consumer.
      if (nativeAndroidOwnsDirectory) return;
      // Keep startup/lifecycle refreshes to the directory only. Room history
      // and likes are loaded when a Plaza route opens, so a large subscription
      // list cannot hydrate every feed before the user visits it.
      const subscriptions = await plazaRepo.subscriptions(db, owner);
      if (!alive.current || projectionOwnerRef.current !== owner) return;
      setPlazas(subscriptions);
    });
    refreshLane.current = task.then(() => undefined, () => undefined);
    return task;
  }, [db, nativeAndroidOwnsDirectory, owner]);

  const applyRoomSnapshot = useCallback((plazaId: string, snapshot: { subscription: PlazaSubscription | null; messages: PlazaMessage[]; likes: { counts: Record<string, number>; mine: string[] } }) => {
    if (nativeAndroidOwnsDirectory) return;
    if (snapshot.subscription) {
      setPlazas((previous) => {
        const next = previous.filter((plaza) => plaza.plazaId !== plazaId);
        next.push(snapshot.subscription!);
        return next.sort((a, b) => b.updatedAt - a.updatedAt);
      });
    }
    applyMessageProjection(plazaId, snapshot.messages);
    applyLikeProjection(plazaId, snapshot.likes);
  }, [applyLikeProjection, applyMessageProjection, nativeAndroidOwnsDirectory]);

  const refreshRoom = useCallback((plazaId: string) => {
    const task = refreshLane.current.then(async () => {
      if (!owner || !alive.current || projectionOwnerRef.current !== owner) return null;
      const snapshot = await plazaRepo.roomSnapshot(db, owner, plazaId);
      if (!alive.current || projectionOwnerRef.current !== owner) return null;
      applyRoomSnapshot(plazaId, snapshot);
      return { messages: snapshot.messages, likes: snapshot.likes };
    });
    refreshLane.current = task.then(() => undefined, () => undefined);
    return task;
  }, [applyRoomSnapshot, db, owner]);

  const scheduleRoomRefresh = useCallback((plazaId: string) => {
    roomRefreshDirtyRef.current.add(plazaId);
    const pump = () => {
      if (roomRefreshActiveRef.current.has(plazaId)) return;
      roomRefreshActiveRef.current.add(plazaId);
      void (async () => {
        while (roomRefreshDirtyRef.current.delete(plazaId)) {
          await refreshRoom(plazaId);
        }
      })().catch((e) => setError(String(e))).finally(() => {
        roomRefreshActiveRef.current.delete(plazaId);
        // A packet may arrive between the last dirty check and finally.
        if (roomRefreshDirtyRef.current.has(plazaId)) pump();
      });
    };
    pump();
  }, [refreshRoom]);

  useEffect(() => {
    if (!ready || !owner) return;
    // Current Android V2 bootstrap has already recovered stranded Plaza sends
    // in its native startup lane. Other platforms use repository recovery.
    const recover = Platform.OS === 'android'
      ? Promise.resolve()
      : plazaRepo.recoverInterrupted(db, owner);
    void recover.then(refresh).catch((e) => setError(String(e)));
  }, [db, owner, ready, refresh]);

  useEffect(() => {
    if (!LanTransportNative || !owner) return;
    let disposed = false;
    // One ordered persistence lane prevents simultaneous packets losing unread/list updates.
    let inbox = Promise.resolve();
    const publishProcessedPacket = (result: NonNullable<Awaited<ReturnType<typeof plazaRepo.processIncomingPacketNative>>>) => {
      if (result.discardUri) return;
      if (result.kind !== 'inserted' || !result.plazaId || disposed) return;
      const snapshot = result.roomSnapshot;
      const subscription = result.subscriptionSnapshot !== undefined
        ? result.subscriptionSnapshot
        : snapshot?.subscription;
      if (!nativeAndroidOwnsDirectory && result.subscriptionSnapshot === null) {
        setPlazas((previous) => previous.filter((plaza) => plaza.plazaId !== result.plazaId));
      } else if (!nativeAndroidOwnsDirectory && subscription) {
        setPlazas((previous) => previous
          .map((plaza) => plaza.plazaId === result.plazaId ? subscription : plaza)
          .sort((a, b) => b.updatedAt - a.updatedAt));
      }
      if (snapshot) {
        applyMessageProjection(result.plazaId!, snapshot.messages);
        applyLikeProjection(result.plazaId!, snapshot.likes);
      } else if (result.latestMessageSnapshot) {
        applyMessageProjection(result.plazaId!, [result.latestMessageSnapshot]);
      } else if (readingRef.current === result.plazaId) {
        scheduleRoomRefresh(result.plazaId);
      } else if (!result.subscriptionSnapshot) {
        // If the lightweight subscription lookup failed, refresh only the
        // directory; inactive feed history must remain unloaded.
        void refresh().catch((error) => setError(String(error)));
      }
      void refreshBadges().catch((error) => setError(String(error)));
    };
    // Current Android builds deliver UDP packets directly to ChatThread's
    // native persistence handler. Keep this JS ingress only for iOS and older
    // Android binaries that do not expose the native packet processor; otherwise
    // the provider retains an unused second receive pipeline and SQLite writer.
    const hasNativeAndroidIngress = Platform.OS === 'android';
    const subscription = hasNativeAndroidIngress ? null : LanTransportNative.addListener('onPlazaPacket', ({ json, uri }) => {
      inbox = inbox.then(async () => {
        if (disposed) return;
        if (Platform.OS === 'android') {
          const result = await plazaRepo.processIncomingPacketNative(owner, json, uri);
          if (result) {
            if (result.discardUri && uri) await LanTransportNative!.removePlazaFiles([uri]);
            publishProcessedPacket(result);
            return;
          }
          // A current native module owns validation and persistence. A null
          // result from that implementation is not permission to run the old
          // JS/Expo-SQLite writer; only older binaries without the API may
          // enter the compatibility path below.
          if (plazaRepo.hasNativeIncomingPacketProcessor()) {
            throw new Error('Native Plaza packet processor returned no result.');
          }
        }
        // Android's native UDP ingress validator rejects malformed envelopes
        // before emitting this event; keep JS responsible for routing only.
        const packet = JSON.parse(json) as PlazaPacket | PlazaLikePacket;
        // Blocking is local to this installation. Do not persist posts, likes,
        // or attachment bytes from a plaza the user has blocked.
        if (packet.type !== 'advert' && await isChatTargetBlocked(db, owner, 'plaza', packet.plazaId)) {
          if (uri) await LanTransportNative!.removePlazaFiles([uri]);
          return;
        }
        if (packet.type === 'advert') {
          // Native transport publishes an expiring authoritative directory snapshot.
          return;
        }
        if (packet.type === 'like') {
          if (uri || !subscriptionsRef.current.some((p) => p.plazaId === packet.plazaId && p.joined)) {
            if (uri) await LanTransportNative!.removePlazaFiles([uri]);
            return;
          }
          const nativelyPersisted = await plazaRepo.persistIncomingLikeNative(owner, packet);
          if (nativelyPersisted === null) await plazaRepo.insertLike(db, owner, packet, false);
          if (!disposed) await refreshRoom(packet.plazaId);
          return;
        }
        if (!subscriptionsRef.current.some((p) => p.plazaId === packet.plazaId && p.joined) || !!packet.file !== !!uri) {
          if (uri) await LanTransportNative!.removePlazaFiles([uri]); return;
        }
        const inserted = await plazaRepo.insert(db, owner, { packet, uri, mine: false, status: 'received', receivedAt: Date.now(), replyCount: 0 }, readingRef.current === packet.plazaId);
        if (!inserted && uri) await LanTransportNative!.removePlazaFiles([uri]);
        if (!disposed) await refreshRoom(packet.plazaId);
      }).catch(async (e) => {
        if (uri) await LanTransportNative?.removePlazaFiles([uri]).catch(() => undefined);
        if (!disposed) setError(String(e));
      });
    });
    const nativeError = nativePlazaPacketEvents?.addListener('onNativePlazaPacketError', ({ message }) => {
      if (!disposed) setError(message);
    });
    const failed = LanTransportNative.addListener('onPlazaReceiveFailed', () => {
      // LanTransport reports failures only for packets associated with its
      // active joined subscription set; Android no longer mirrors that set in JS.
      if (!disposed) setError('A plaza message lost UDP packets and could not be received. It will not be retried.');
    });
    const directory = LanTransportNative.addListener('onPlazaDirectoryChanged', ({ snapshot }) => {
      if (!disposed) applyDiscoveredSnapshot(snapshot);
    });
    const sessionState = LanTransportNative.addListener('onPlazaSessionStateChanged', (state) => {
      if (disposed) return;
      if (state.ownerIdentityId && state.ownerIdentityId !== owner) return;
      setNativeSession(state);
      if (state.ownerIdentityId === owner) setEnabled(state.enabled);
    });
    return () => { disposed = true; subscription?.remove(); failed.remove(); directory.remove(); nativeError?.remove(); sessionState.remove(); };
  }, [applyDiscoveredSnapshot, applyLikeProjection, applyMessageProjection, db, nativeAndroidOwnsDirectory, owner, refresh, refreshBadges, refreshRoom, scheduleRoomRefresh]);

  useEffect(() => {
    if (Platform.OS !== 'android' || !LanTransportNative?.syncPlazasFromLocalState || !ready || !owner) return;
    let disposed = false;
    // One initial bootstrap hydrates native session state. Network, app
    // foreground, identity, and subscription changes reconcile in native.
    void LanTransportNative.syncPlazasFromLocalState().then((state) => {
      if (disposed) return;
      setNativeSession(state);
      setEnabled(state.enabled);
      // A successful local-state reconciliation means an earlier packet error
      // is stale. Otherwise Discovery keeps showing that old SQLite failure
      // indefinitely even after the native Plaza session recovers.
      setError(null);
    }).catch((e) => { if (!disposed) setError(e instanceof Error ? e.message : String(e)); });
    return () => { disposed = true; };
  }, [owner, ready]);

  useEffect(() => {
    let disposed = false;
    if (!LanTransportNative) return;
    if (Platform.OS === 'android') return;
    const sessionGeneration = ++nextPlazaSessionGeneration;
    if (!ready || !owner) {
      void LanTransportNative.stopPlazas(owner || undefined, sessionGeneration).then(() => {
        if (!disposed) { setConnectedKey(null); applyDiscoveredSnapshot('[]'); }
      });
      return () => { disposed = true; };
    }
    if (!enabled) {
      void LanTransportNative.stopPlazas(owner, sessionGeneration).then(() => {
        if (!disposed) { setConnectedKey(null); applyDiscoveredSnapshot('[]'); }
      });
      return () => { disposed = true; };
    }
    // UDP is independent of QUIC verification / ordinary-group discovery.
    // Native configure updates the subscription set in place; stopping first
    // recreated the socket and erased the live directory on every join/leave.
    void LanTransportNative.configurePlazas(subscriptionRevision ? subscriptionRevision.split(',') : [], owner, sessionGeneration).then((configured) => {
      if (!configured) {
        if (!disposed) { setConnectedKey(null); setError(null); applyDiscoveredSnapshot('[]'); }
        return;
      }
      if (!disposed) { setConnectedKey(connectionKey); setError(null); }
    })
      .catch((e) => { if (!disposed) setError(e instanceof Error ? e.message : String(e)); });
    return () => { disposed = true; };
    // A system picker temporarily backgrounds the Activity. Do not tear down
    // sockets just because a user is selecting the attachment to send.
  }, [applyDiscoveredSnapshot, connectionKey, db, owner, ready, sessionEnabledRevision, subscriptionRevision]);

  useEffect(() => {
    if (Platform.OS === 'android' || !ready || !owner || !LanTransportNative) return;
    // Android performs this orphan cleanup in LanTransport's native session
    // startup lane. Keep the URI query only for iOS and older Android modules.
    let disposed = false;
    const prune = async () => {
      if (Platform.OS === 'android' && LanTransportNative!.prunePlazaFilesFromLocalState) {
        await LanTransportNative!.prunePlazaFilesFromLocalState();
        return;
      }
      const rows = await repo.listMigrationPlazaMediaUris(db);
      if (disposed) return;
      const files = rows as Array<{ local_uri: string | null }>;
      await LanTransportNative!.prunePlazaFiles(files.flatMap((file) => file.local_uri ? [file.local_uri] : []));
    };
    void prune().catch((e) => { if (!disposed) setError(e instanceof Error ? e.message : String(e)); });
    return () => { disposed = true; };
  }, [db, owner, ready]);

  useEffect(() => {
    if (!online || !LanTransportNative?.setPlazaAdverts) return;
    if (Platform.OS === 'android') return;
    void LanTransportNative.setPlazaAdverts(advertMetadata).catch((e) => {
      if (alive.current) setError(e instanceof Error ? e.message : String(e));
    });
  }, [advertMetadata, online]);

  const join = useCallback(async (info: PlazaInfo, nickname?: string) => {
    if (!owner || !validPlazaInfo(info)) throw new Error('Invalid plaza');
    const nick = (nickname ?? activeIdentity?.nickname ?? 'Anonymous').trim().slice(0, 40);
    if (!nick) throw new Error('Choose a nickname');
    await plazaRepo.join(db, owner, info, nick);
    if (Platform.OS === 'android' && plazaRepo.hasNativeRead()) {
      // Native Plaza feeds observe the committed SQLite mutation themselves.
      // Refresh only the directory row instead of bridging a room history and
      // likes snapshot back into the provider after a membership change.
      await refresh();
      return;
    }
    await refreshRoom(info.plazaId);
  }, [activeIdentity?.nickname, db, owner, refresh, refreshRoom]);

  const send = useCallback<PlazaContextValue['send']>(async (id, text, quote, asset) => {
    if (!plazaRepo.hasNativePacketSend() && await isChatTargetBlocked(db, owner, 'plaza', id)) throw new Error('This plaza is blocked. Unblock it before posting.');
    // Native Android sends commit drafts and queue transport work independently.
    // Keep the old single-send guard only for JS fallback paths; it otherwise
    // disables the composer while a prior native attachment is still copying.
    const serializeFallback = !(Platform.OS === 'android' &&
      (plazaRepo.hasNativeAttachmentSend() || plazaRepo.hasNativeMessageSend()));
    if (serializeFallback && sendingRef.current) throw new Error('Wait for the current UDP send to finish.');
    const senderOwner = owner;
    if (serializeFallback) sendingRef.current = true;
    let nativeCommitHandled = false;
    let row: PlazaMessage | null = null;
    try {
      if (asset && plazaRepo.hasNativeAttachmentSend()) {
        const messageId = await plazaRepo.sendAttachmentNative(senderOwner, id, text, quote, asset);
        if (!messageId) throw new Error('Native Plaza attachment sender is unavailable.');
        nativeCommitHandled = true;
        return;
      }
      let file: PlazaFile | undefined;
      let uri: string | null = null;
      if (asset) {
        const transport = LanTransportNative;
        if (!transport) throw new Error('Plaza transport is unavailable.');
        const prepared = await transport.preparePlazaFile(asset.uri);
        uri = prepared.uri;
        file = { name: (asset.name || 'Attachment').slice(0, 180), mime: (asset.mimeType || 'application/octet-stream').slice(0, 100),
          size: prepared.size, hash: prepared.hash, ...(prepared.width && prepared.height ? { width: prepared.width, height: prepared.height }
            : asset.width && asset.height ? { width: asset.width, height: asset.height } : {}) };
      }
      if (Platform.OS === 'android' && plazaRepo.hasNativeMessageSend()) {
        const messageId = await plazaRepo.sendMessageNative(senderOwner, id, text, quote, file, uri);
        if (!messageId) throw new Error('Native Plaza sender is unavailable.');
        nativeCommitHandled = true;
        return;
      }
      const p = subscriptionsRef.current.find((entry) => entry.plazaId === id && entry.joined);
      if (!p || !online || !LanTransportNative) throw new Error('Plaza is offline. Connect to Wi-Fi and enable Plaza UDP.');
      const packet: PlazaPacket = { v: 1, type: 'message', plazaId: p.plazaId, name: p.name,
        messageId: await randomHex(16), nickname: p.nickname, timestamp: Date.now(), text: text.trim(), ...(file ? { file } : {}), ...(quote ? { quote } : {}) };
      const wire = JSON.stringify(packet);
      if (!parsePlazaPacket(wire)) throw new Error('Message is invalid or too long (maximum 8,000 characters).');
      if (!alive.current) throw new Error('Active identity changed; message was not sent.');
      const sendingRow: PlazaMessage = { packet, uri, mine: true, status: 'sending', receivedAt: Date.now(), replyCount: 0 };
      row = sendingRow;
      await plazaRepo.insert(db, senderOwner, sendingRow, true);
      await refreshRoom(id);
      const nativeCommitted = await plazaRepo.sendPacketAndCommitNative(senderOwner, packet.messageId, wire, uri);
      if (nativeCommitted !== null) {
        if (!nativeCommitted) throw new Error('Native Plaza send failed.');
        nativeCommitHandled = true;
      } else {
        await LanTransportNative.sendPlazaPacket(wire, uri);
        await plazaRepo.status(db, senderOwner, packet.messageId, 'sent');
      }
    } catch (e) {
      if (row) await plazaRepo.status(db, senderOwner, row.packet.messageId, 'failed');
      throw e;
    } finally { if (serializeFallback) sendingRef.current = false; if (!nativeCommitHandled) await refreshRoom(id); }
  }, [applyLikeProjection, applyMessageProjection, db, nativeAndroidOwnsDirectory, online, owner, refreshRoom]);

  const like = useCallback<PlazaContextValue['like']>(async (id, targetMessageId) => {
    if (!plazaRepo.hasNativeLikeFromLocalState() && !plazaRepo.hasNativeLikeSend() && await isChatTargetBlocked(db, owner, 'plaza', id)) throw new Error('This plaza is blocked. Unblock it before reacting.');
    const serializeFallback = !(Platform.OS === 'android' &&
      (plazaRepo.hasNativeLikeFromLocalState() || plazaRepo.hasNativeLikeSend()));
    if (serializeFallback && sendingRef.current) throw new Error('Wait for the current UDP send to finish.');
    if (serializeFallback) sendingRef.current = true;
    let packet: PlazaLikePacket | null = null;
    try {
      if (plazaRepo.hasNativeLikeFromLocalState()) {
        const inserted = await plazaRepo.sendLikeFromLocalState(owner, id, targetMessageId);
        if (inserted !== null) {
          return inserted;
        }
      }
      const p = subscriptionsRef.current.find((entry) => entry.plazaId === id && entry.joined);
      if (!p || !online || !LanTransportNative) throw new Error('Plaza is offline. Connect to Wi-Fi and enable Plaza UDP.');
      packet = { v: 1, type: 'like', plazaId: p.plazaId, name: p.name, likeId: await randomHex(16),
        targetMessageId, nickname: p.nickname, timestamp: Date.now() };
      const parsed = parsePlazaPacket(JSON.stringify(packet));
      if (!parsed || parsed.type !== 'like') throw new Error('Like event is invalid.');
      const nativelyCommitted = await plazaRepo.sendLikeAndCommitNative(owner, JSON.stringify(packet));
      if (nativelyCommitted !== null) {
        return nativelyCommitted;
      }
      const inserted = await plazaRepo.insertLike(db, owner, packet, true);
      if (!inserted) return false;
      await refreshRoom(id);
      await LanTransportNative.sendPlazaPacket(JSON.stringify(packet), null);
      return true;
    } catch (e) {
      if (packet) await plazaRepo.removeLike(db, owner, id, packet.likeId).catch(() => undefined);
      if (Platform.OS !== 'android' || !plazaRepo.hasNativeLikeFromLocalState()) {
        await refreshRoom(id).catch(() => undefined);
      }
      throw e;
    } finally { if (serializeFallback) sendingRef.current = false; }
  }, [db, online, owner, refreshRoom]);

  const reading = useCallback((id: string | null) => {
    readingRef.current = id;
    if (!id || !owner) return;
    if (Platform.OS === 'android' && plazaRepo.hasNativeIncomingPacketProcessor()) {
      // The attached native feed owns Android's read target, clears unread in
      // the owner-validated mutation lane, and publishes the resulting badge
      // snapshot. Do not issue a parallel Expo SQLite read here.
      return;
    }
    // Opening a plaza only clears this room's unread marker. A full provider
    // refresh rereads every plaza's history and likes, which competes with the
    // opening transition and is unnecessary for that one-field update.
    const markRead = plazaRepo.hasNativeRead()
      ? plazaRepo.markReadNative(owner, id)
      : plazaRepo.read(db, owner, id);
    void markRead.then(() => {
      if (!alive.current || projectionOwnerRef.current !== owner) return;
      setPlazas((previous) => previous.map((plaza) => plaza.plazaId === id ? { ...plaza, unread: 0 } : plaza));
      void refreshBadges().catch((error) => setError(String(error)));
    }).catch((e) => {
      if (alive.current && projectionOwnerRef.current === owner) setError(String(e));
    });
  }, [db, owner]);
  const toggleEnabled = useCallback((next: boolean) => {
    enabledTouchedRef.current = true;
    setConnectedKey(null);
    setEnabled(next);
    if (Platform.OS === 'android' && LanTransportNative?.setPlazaUdpEnabled) {
      const sessionGeneration = ++nextPlazaSessionGeneration;
      void LanTransportNative.setPlazaUdpEnabled(next, sessionGeneration).then((state) => {
        if (!alive.current || sessionGeneration !== nextPlazaSessionGeneration) return;
        setNativeSession(state);
        setEnabled(state.enabled);
        if (state.ownerIdentityId === owner && state.enabled && state.configured) {
          setConnectedKey(connectionKey);
          setError(null);
        } else {
          setConnectedKey(null);
        }
      }).catch((e) => { if (alive.current) setError(e instanceof Error ? e.message : String(e)); });
      return;
    }
    if (Platform.OS === 'android') {
      setError('Native Plaza controls are unavailable. Update the app to continue.');
      return;
    }
    void repo.setSetting(db, PLAZA_UDP_ENABLED_SETTING, next ? '1' : '0')
      .catch((e) => setError(String(e)));
  }, [connectionKey, db, owner]);
  const value = useMemo<PlazaContextValue>(() => ({ plazas, discovered, messages, likes, historyVersions, online, enabled, error, setEnabled: toggleEnabled, join, send, like,
    leave: async (id) => {
      await plazaRepo.leave(db, owner, id);
      if (Platform.OS === 'android' && plazaRepo.hasNativeRead()) await refresh();
      else await refreshRoom(id);
      await refreshBadges();
    },
    clear: async (id) => {
      const uris = await plazaRepo.clear(db, owner, id);
      setHistoryVersions((previous) => ({ ...previous, [id]: (previous[id] ?? 0) + 1 }));
      if (uris.length) await LanTransportNative?.removePlazaFiles(uris);
      await refreshRoom(id);
      await refreshBadges();
    },
    loadRoom: refreshRoom,
    reading,
  }), [plazas, discovered, messages, likes, historyVersions, online, enabled, error, join, send, like, db, owner, refreshRoom, reading, toggleEnabled, applyRoomSnapshot, refreshBadges]);
  return <PlazaContext.Provider value={value}>{children}</PlazaContext.Provider>;
}
export function usePlazas() {
  const context = use(PlazaContext);
  if (!context) throw new Error('PlazaProvider missing');
  return context;
}
