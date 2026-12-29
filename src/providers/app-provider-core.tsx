import { createContext, use, useCallback, useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { AppState, Platform, Pressable, Text, View } from 'react-native';
import { requireNativeModule } from 'expo';
import * as Application from 'expo-application';
import type { SQLiteDatabase } from 'expo-sqlite';
import * as Network from 'expo-network';
import { LanTransportNative } from 'lan-transport';

import { AppEntryController } from '@/components/app-entry-controller';
import { parseDiscoveredPeerMetadataResult, parseNativeContactSnapshot, repo } from '@/db/repository';
import {
  createIdentity,
  deleteIdentity,
  ensureAppInstance,
  getActiveIdentity,
  listIdentities,
  renameIdentity,
  setActiveIdentity,
  setIdentityAvatar,
} from '@/services/identity';
import {
  dismissActivityNoticeAndGetSnapshot,
  getActivityNoticeSnapshot,
  syncFriendActivityNotice,
  recordGroupJoinedNoticeForGroup,
  syncGroupJoinIncomingNotices,
  parseActivityNoticeSnapshot,
  type ActivityNotice,
} from '@/services/activity-notices';
import { announceGroupToPeer, applyGroupSync } from '@/services/groups';
import { republishLocalAnnouncements } from '@/services/files';
import {
  bindChatFileProgressListener,
  flushPendingChatFilePulls,
  republishChatFileAnnouncements,
} from '@/services/chat-files';
import { handleInboundAck, handleInboundMessage } from '@/services/inbox';
import { bindInboxTick } from '@/utils/inbox-tick';
import { registerChatLayoutMetaPersister } from '@/utils/chat-row-height-cache';
import { clearPeerTransportDead, notePeerDiscoveryLive, PEER_DISCOVERY_ONLINE_MS, recordGroupHeartbeatSeen, setDiscoveryActive } from '@/services/channel-online';
import { pushIdentityAndGroupHeartbeats } from '@/services/lan-heartbeat';
import { broadcastNicknameUpdate } from '@/services/lan-system';
import { lanTransport } from '@/services/lan-transport';
import { syncDiscoveredPeerMetadata } from '@/services/messaging';
import { flushPendingOutbox } from '@/services/outbox';
import { flushNativeChatOutboxNow } from '@/services/native-chat-commit';
import { deriveIdentityId } from '@/utils/crypto';
import { diag } from '@/utils/diag';
import type {
  AppInstance,
  Contact,
  Conversation,
  DiscoveredGroup,
  DiscoveredPeer,
  Group,
  GroupMember,
  Identity,
} from '@/types/models';

type NativeChatThreadEvents = {
  getActivityBadgeSnapshot: () => Promise<string>;
  setFriendRequestExpiryActive: (active: boolean) => Promise<void>;
  requestGroupPeerHello: (ownerId: string, peerId: string, groupId: string) => Promise<boolean>;
  requestGroupPeerHellosForGroup: (ownerId: string, groupId: string) => Promise<boolean>;
  addListener: {
    (name: 'onFriendRequestsExpired', listener: (event: { count: number }) => void): { remove(): void };
    (name: 'onNativeAckCommitted', listener: (event: { ownerIdentityId: string }) => void): { remove(): void };
    (name: 'onNativeInboundChatCommitted', listener: (event: { ownerIdentityId: string; conversationId: string; groupId?: string | null; activitySnapshot?: string }) => void): { remove(): void };
    (name: 'onNativeInboundControlCommitted', listener: (event: {
      ownerIdentityId: string;
      kind: 'projection_changed' | 'group_join_pending' | 'group_joined' | 'group_roster_changed' |
        'friend_rejected' | 'friend_accepted' | 'friend_incoming' | 'nickname_updated' | 'group_member_nickname_updated' | 'group_announce';
      groupId?: string;
      peerIdentityId?: string;
      nickname?: string;
      contactSnapshotResolved?: boolean;
      contactSnapshot?: string | null;
      activitySnapshot?: string;
    }) => void): { remove(): void };
    (name: 'onNativePlazaPacketCommitted', listener: (event: {
      ownerId?: string;
      activitySnapshot?: string;
    }) => void): { remove(): void };
    (name: 'onNativeGroupSyncCommitted', listener: (event: { ownerIdentityId: string }) => void): { remove(): void };
    (name: 'onNativePeerMetadataSynced', listener: (event: { ownerIdentityId: string; result: string }) => void): { remove(): void };
    (name: 'onNativeGroupSyncError', listener: (event: { ownerIdentityId: string; message: string }) => void): { remove(): void };
  };
};

// The Android provider intentionally does not acquire Expo SQLite context.
// Keep the legacy cross-platform callbacks typed, but make any accidental
// Android fallback access fail immediately and visibly instead of silently
// opening a second database path.
const ANDROID_SQLITE_UNAVAILABLE = new Proxy({} as SQLiteDatabase, {
  get(_target, property) {
    throw new Error(`Expo SQLite access is disabled on Android AppProvider (${String(property)}); use the native repository API`);
  },
});
const nativeChatThreadEvents = Platform.OS === 'android'
  ? requireNativeModule<NativeChatThreadEvents>('ChatThread')
  : null;

type AppContextValue = {
  ready: boolean;
  instance: AppInstance | null;
  identities: Identity[];
  identityCount: number;
  activeIdentity: Identity | null;
  contacts: Contact[];
  groups: Group[];
  /** Cached roster snapshot used by group and peer briefs to avoid late UI fill-in. */
  groupMembers: GroupMember[];
  discoveredPeers: DiscoveredPeer[];
  discoveredGroups: DiscoveredGroup[];
  isForegroundCapable: boolean;
  lanAvailable: boolean;
  lanPresenceActive: boolean;
  /** Bumps when inbound messages / ACKs / friend / group events land — screens should reload. */
  inboxRevision: number;
  /** Bumps on Wi‑Fi / connectivity changes — refresh lan_bound online state. */
  networkRevision: number;
  contactsBadgeCount: number;
  groupsBadgeCount: number;
  /** Sum of conversation unread_count for Chats tab badge. */
  chatsUnreadCount: number;
  /** Joined Plaza unread count from the local activity snapshot. */
  plazaUnreadCount: number | null;
  /** Cached Chats tab rows — loaded at app start, refreshed on inbox. */
  conversations: import('@/types/models').Conversation[];
  dismissNotice: (id: string) => Promise<void>;
  nativeNoticeDismissed: (snapshot?: string) => Promise<void>;
  /** Recompute tab badges (unread + activity notices). */
  refreshBadges: (nativeSnapshot?: string) => Promise<void>;
  /** Reload visible conversation list for Chats tab. */
  refreshConversations: () => Promise<void>;
  refresh: () => Promise<void>;
  createNewIdentity: (nickname: string, avatarId?: number, migrationBootstrap?: boolean, activate?: boolean) => Promise<Identity>;
  switchIdentity: (identityId: string) => Promise<void>;
  completeMigrationTakeover: (targetIdentityId: string, bootstrapIdentityId: string | null, importedIdentityIds: string[]) => Promise<void>;
  renameActiveIdentity: (nickname: string) => Promise<void>;
  renameIdentityById: (identityId: string, nickname: string) => Promise<void>;
  setAvatarById: (identityId: string, avatarId: number) => Promise<void>;
  setActiveAvatar: (avatarId: number) => Promise<void>;
  deleteIdentityById: (identityId: string) => Promise<void>;
  startLanPresence: () => Promise<void>;
  stopLanPresence: () => Promise<void>;
};

const AppContext = createContext<AppContextValue | null>(null);
const ActivityNoticeContext = createContext<ActivityNotice[] | null>(null);

/**
 * BUG-22: per (groupId|peerIdentity) last remote view-Merkle-root we already
 * kicked a heartbeat-triggered DIFF for. Guards against re-triggering on every
 * heartbeat when a pair can't converge, while still reacting when the peer's
 * root actually changes (a real membership event). Module-scoped so it survives
 * re-renders for the app's lifetime.
 */
const groupHbDiffTriggeredRoot = new Map<string, string>();

function sameConversationRow(a: Conversation, b: Conversation): boolean {
  return (
    a.conversationId === b.conversationId &&
    a.kind === b.kind &&
    a.peerIdentityId === b.peerIdentityId &&
    a.groupId === b.groupId &&
    a.updatedAt === b.updatedAt &&
    a.lastMessagePreview === b.lastMessagePreview &&
    a.unreadCount === b.unreadCount
  );
}

/** Preserve unchanged row identities so returning to Chats only repaints the changed thread. */
function stabilizeConversationRows(
  previous: Conversation[],
  incoming: Conversation[]
): Conversation[] {
  if (previous.length === 0) return incoming;
  const byId = new Map(previous.map((row) => [row.conversationId, row]));
  let changed = previous.length !== incoming.length;
  const stable = incoming.map((row, index) => {
    const old = byId.get(row.conversationId);
    if (old && sameConversationRow(old, row)) {
      if (previous[index] !== old) changed = true;
      return old;
    }
    changed = true;
    return row;
  });
  return changed ? stable : previous;
}

/** Merge announces for the same groupId — keep every announcer so Join can pick any member. */
function mergeDiscoveredGroup(
  prev: DiscoveredGroup[],
  incoming: DiscoveredGroup
): DiscoveredGroup[] {
  const existing = prev.find((g) => g.groupId === incoming.groupId);
  const nextAnnouncer =
    incoming.hostIdentityId &&
    incoming.host &&
    incoming.host !== '0.0.0.0' &&
    incoming.port > 0
      ? {
          identityId: incoming.hostIdentityId,
          host: incoming.host,
          port: incoming.port,
        }
      : null;
  const mergedAnnouncers = new Map<string, { identityId: string; host: string; port: number }>();
  for (const a of existing?.announcers ?? []) {
    if (a.identityId && a.host && a.port > 0) mergedAnnouncers.set(a.identityId, a);
  }
  if (nextAnnouncer) mergedAnnouncers.set(nextAnnouncer.identityId, nextAnnouncer);
  const merged: DiscoveredGroup = {
    ...incoming,
    // Keep first-seen name/type/epoch unless incoming has stronger fields.
    groupName: incoming.groupName || existing?.groupName || incoming.groupId.slice(0, 8),
    // UI-11: keep a stable display host:port (first good announcer) so the
    // card doesn't flip between A/B addresses every gadv tick. Prefer existing.
    host:
      (existing?.host && existing.host !== '0.0.0.0' && (existing.port ?? 0) > 0
        ? existing.host
        : incoming.host) ||
      incoming.host,
    port:
      existing?.host && existing.host !== '0.0.0.0' && (existing.port ?? 0) > 0
        ? existing.port
        : incoming.port,
    announcers: [...mergedAnnouncers.values()],
    // BUG-33: refresh freshness in place — do NOT move the row to the end
    // (that made CG1/CG2 swap order on every gadv tick).
    discoveredAt: Date.now(),
  };
  if (!existing) return [...prev, merged];
  return prev.map((g) => (g.groupId === incoming.groupId ? merged : g));
}

/**
 * Current Android builds read discovery state back from the native snapshot;
 * lifecycle events also reconcile transitions initiated outside AppProvider.
 * Android mirrors the native lifecycle state; iOS uses the requested state.
 */
function setDiscoveryStateFallback(setState: (running: boolean) => void, running: boolean) {
  if (Platform.OS === 'android') {
    const nativeRunning = lanTransport.isDiscoveryRunning();
    if (nativeRunning !== null) setState(nativeRunning);
    return;
  }
  setState(running);
}

export function AppProviderCore({ children, db: providedDb }: { children: ReactNode; db: SQLiteDatabase | null }) {
  const db = providedDb ?? ANDROID_SQLITE_UNAVAILABLE;
  const [ready, setReady] = useState(false);
  const [startupError, setStartupError] = useState<string | null>(null);
  const [startupAttempt, setStartupAttempt] = useState(0);
  const [instance, setInstance] = useState<AppInstance | null>(null);
  const [identities, setIdentities] = useState<Identity[]>([]);
  const [identityCount, setIdentityCount] = useState(0);
  const [activeIdentity, setActiveIdentityState] = useState<Identity | null>(null);
  const [contacts, setContacts] = useState<Contact[]>([]);
  const [groups, setGroups] = useState<Group[]>([]);
  const [groupMembers, setGroupMembers] = useState<GroupMember[]>([]);
  const [discoveredPeers, setDiscoveredPeers] = useState<DiscoveredPeer[]>([]);
  const [discoveredGroups, setDiscoveredGroups] = useState<DiscoveredGroup[]>([]);
  const [isForegroundCapable, setIsForegroundCapable] = useState(true);
  const [lanAvailable, setLanAvailable] = useState(false);
  const [lanPresenceActive, setLanPresenceActive] = useState(
    () => lanTransport.isDiscoveryRunning() ?? false
  );
  const [inboxRevision, setInboxRevision] = useState(0);
  const [networkRevision, setNetworkRevision] = useState(0);
  const [activityNotices, setActivityNotices] = useState<ActivityNotice[]>([]);
  const [contactsBadgeCount, setContactsBadgeCount] = useState(0);
  const [groupsBadgeCount, setGroupsBadgeCount] = useState(0);
  const [chatsUnreadCount, setChatsUnreadCount] = useState(0);
  const [plazaUnreadCount, setPlazaUnreadCount] = useState<number | null>(null);
  const [conversations, setConversations] = useState<Conversation[]>([]);
  const discoveredPeersRef = useRef<DiscoveredPeer[]>([]);
  const instanceRef = useRef<AppInstance | null>(null);
  const nativeBootstrapStartupRef = useRef<ReturnType<typeof repo.getAppProviderBootstrapSnapshot> | null>(null);
  const nativeBootstrapStartupCompleteRef = useRef(false);
  const lanPresenceActiveRef = useRef(false);
  const activeIdentityRef = useRef<Identity | null>(null);
  const groupsRef = useRef<Group[]>([]);
  const contactsRef = useRef<Contact[]>([]);

  const bumpInbox = useCallback(() => {
    if (Platform.OS === 'android') return;
    setInboxRevision((n) => n + 1);
  }, []);

  useEffect(() => {
    if (Platform.OS === 'android') return;
    bindInboxTick(bumpInbox);
    return () => bindInboxTick(null);
  }, [bumpInbox]);

  useEffect(() => {
    discoveredPeersRef.current = discoveredPeers;
  }, [discoveredPeers]);

  useEffect(() => {
    instanceRef.current = instance;
  }, [instance]);

  useEffect(() => {
    lanPresenceActiveRef.current = lanPresenceActive;
    // BUG-16: group channel "online" requires discovery to be active.
    setDiscoveryActive(lanPresenceActive);
  }, [lanPresenceActive]);

  // Android's native engine owns discovery lifecycle. The React value is only
  // a UI/heartbeat mirror and is reconciled from native start/stop events,
  // including starts initiated while another native surface is active.
  useEffect(() => {
    const unsubscribe = lanTransport.onDiscoveryStateChanged(({ running, identityId }) => {
      if (Platform.OS === 'android' && identityId) {
        const activeId = activeIdentityRef.current?.identityId;
        if (activeId && activeId !== identityId) {
          // Identity lifecycle commits and starts LAN natively before the
          // provider refreshes its cached owner. Resolve that race from the
          // native active-identity row, while still rejecting delayed events
          // belonging to the previous identity.
          void repo.getActiveIdentityWithEncKey().then((nativeIdentity) => {
            if (nativeIdentity?.identityId !== identityId) return;
            activeIdentityRef.current = nativeIdentity;
            setLanPresenceActive(running);
          }).catch(() => undefined);
          return;
        }
      }
      setLanPresenceActive(running);
    });
    return () => { unsubscribe(); };
  }, []);

  useEffect(() => {
    activeIdentityRef.current = activeIdentity;
  }, [activeIdentity]);

  useEffect(() => {
    groupsRef.current = groups;
  }, [groups]);

  useEffect(() => {
    contactsRef.current = contacts;
  }, [contacts]);

  const flushAllPending = useCallback(
    async (peers: DiscoveredPeer[], selfIdentityId: string) => {
      if (Platform.OS === 'android') {
        const nativeCount = await flushNativeChatOutboxNow();
        if (nativeCount !== null) return nativeCount;
      }
      // Ensure our outgoing chat files are announced before peers start pulling.
      if (Platform.OS !== 'android') {
        try {
          await republishChatFileAnnouncements({ db, senderIdentityId: selfIdentityId });
        } catch {
          // best-effort
        }
      }
      const inst = instanceRef.current;
      const flushed = await flushPendingOutbox({
        db,
        selfIdentityId,
        discoveredPeers: peers,
        selfInstallationId: inst?.installationId,
        deferChatFilePulls: true,
      });
      // Keep the independent pull-recovery lane alive even when a delivery
      // preflight fails; the outbox's standalone callers run it themselves.
      try {
        await flushPendingChatFilePulls({ db, selfIdentityId, discoveredPeers: peers });
      } catch {
        // best-effort
      }
      return flushed;
    },
    [db]
  );

  const refreshActivity = useCallback(async (nativeSnapshot?: string) => {
    try {
      const resolvedSnapshot = nativeSnapshot ?? (Platform.OS === 'android'
        ? await nativeChatThreadEvents!.getActivityBadgeSnapshot()
        : undefined);
      const snapshot = resolvedSnapshot
        ? parseActivityNoticeSnapshot(resolvedSnapshot)
        : await getActivityNoticeSnapshot(db);
      if (Platform.OS !== 'android') setActivityNotices(snapshot.notices);
      setContactsBadgeCount(snapshot.counts.contacts);
      setGroupsBadgeCount(snapshot.counts.groups);
      setChatsUnreadCount(snapshot.chatsUnread);
      setPlazaUnreadCount(snapshot.plazaUnread);
    } catch {
      // table may not exist until migrate finishes
    }
  }, [db]);

  const dismissNotice = useCallback(
    async (id: string) => {
      const snapshot = await dismissActivityNoticeAndGetSnapshot(db, id);
      if (snapshot) {
        if (Platform.OS !== 'android') setActivityNotices(snapshot.notices);
        setContactsBadgeCount(snapshot.counts.contacts);
        setGroupsBadgeCount(snapshot.counts.groups);
        setChatsUnreadCount(snapshot.chatsUnread);
        setPlazaUnreadCount(snapshot.plazaUnread);
      } else {
        await refreshActivity();
      }
      bumpInbox();
    },
    [bumpInbox, db, refreshActivity]
  );

  const nativeNoticeDismissed = useCallback(async (rawSnapshot?: string) => {
    if (rawSnapshot) {
      try {
        const snapshot = parseActivityNoticeSnapshot(rawSnapshot);
        if (Platform.OS !== 'android') setActivityNotices(snapshot.notices);
        setContactsBadgeCount(snapshot.counts.contacts);
        setGroupsBadgeCount(snapshot.counts.groups);
        setChatsUnreadCount(snapshot.chatsUnread);
        setPlazaUnreadCount(snapshot.plazaUnread);
      } catch {
        await refreshActivity();
      }
    } else {
      await refreshActivity();
    }
    bumpInbox();
  }, [bumpInbox, refreshActivity]);

  const getNativeBootstrapSnapshot = useCallback(async () => {
    const appVersion = Application.nativeApplicationVersion ?? '1.0.0';
    if (Platform.OS !== 'android') {
      return repo.getAppProviderBootstrapSnapshot(appVersion);
    }
    if (!nativeBootstrapStartupRef.current) {
      nativeBootstrapStartupRef.current = repo.getAppProviderBootstrapSnapshot(appVersion, true);
    }
    if (!nativeBootstrapStartupCompleteRef.current) {
      try {
        const startupRequest = nativeBootstrapStartupRef.current;
        if (!startupRequest) throw new Error('Native startup snapshot was not initialized');
        const snapshot = await startupRequest;
        nativeBootstrapStartupCompleteRef.current = true;
        return snapshot;
      } catch (error) {
        nativeBootstrapStartupRef.current = null;
        throw error;
      }
    }
    return repo.getAppProviderBootstrapSnapshot(appVersion, false);
  }, []);

  const refreshConversations = useCallback(async () => {
    // Android Chats reads its canonical rows directly from native SQLite;
    // AppProvider keeps no duplicate JS conversation projection there.
    if (Platform.OS === 'android') return;
    const selfId = activeIdentityRef.current?.identityId;
    if (!selfId) {
      setConversations([]);
      return;
    }
    const { loadVisibleConversations } = await import('@/services/conversations-list');
    const rows = await loadVisibleConversations(db, selfId, groupsRef.current);
    setConversations((previous) => stabilizeConversationRows(previous, rows));
  }, [db]);

  const refresh = useCallback(async () => {
    const nativeBootstrap = await getNativeBootstrapSnapshot();
    const appInstance = Platform.OS === 'android'
      ? nativeBootstrap?.instance ?? await repo.ensureAppInstanceNative(Application.nativeApplicationVersion ?? '1.0.0')
      : nativeBootstrap?.instance ?? await ensureAppInstance(db);
    if (!appInstance) throw new Error('App instance is unavailable from the Android native store');
    instanceRef.current = appInstance;
    if (Platform.OS === 'android') {
      // Native ensureAppInstance also refreshes current_ip from primary Wi-Fi
      // LinkProperties in the same owner-side SQLite transaction.
      setInstance(appInstance);
    } else {
      const ip = await Network.getIpAddressAsync().catch(() => null);
      if (ip && ip !== appInstance.currentIp) {
        const next = { ...appInstance, currentIp: ip };
        await repo.upsertAppInstance(db, next);
        setInstance(next);
      } else {
        setInstance(appInstance);
      }
    }

    if (Platform.OS !== 'android') {
      try {
        const { expireStaleIncomingFriendRequests } = await import(
          '@/services/friend-request-ttl'
        );
        await expireStaleIncomingFriendRequests(db);
      } catch {
        // best-effort
      }
    }

    let nextActive = nativeBootstrap ? nativeBootstrap.activeIdentity : await getActiveIdentity(db);
    const appDirectoryOmitted = Platform.OS === 'android' && nativeBootstrap?.directoryOmitted === true;
    const nativeDirectory = appDirectoryOmitted ? null : nativeBootstrap ?? await repo.getAppProviderDirectorySnapshot(nextActive?.identityId ?? null);
    const nextIdentities = Platform.OS === 'android'
      ? []
      : nativeDirectory?.identities ?? await listIdentities(db);
    const nextIdentityCount = nativeBootstrap?.identityCount ?? nativeDirectory?.identityCount ?? nativeDirectory?.identities.length ?? nextIdentities.length;
    if (nativeBootstrap && nextActive) {
      const active = nextActive;
      const index = nextIdentities.findIndex((identity) => identity.identityId === active.identityId);
      if (index >= 0) nextIdentities[index] = active;
    }
    const [nextGroups, nextContacts, nextGroupMembers] = appDirectoryOmitted
      ? [[], [], []]
      : nativeDirectory
      ? [nativeDirectory.groups, nativeDirectory.contacts, nativeDirectory.groupMembers]
      : await Promise.all([
          nextActive ? repo.listGroupsForIdentity(db, nextActive.identityId) : Promise.resolve([]),
          repo.listContacts(db),
          repo.listAllGroupMembers(db),
        ]);
    setIdentities(nextIdentities);
    setIdentityCount(nextIdentityCount);
    activeIdentityRef.current = nextActive;
    setActiveIdentityState(nextActive);
    // Keep ref in sync before conversations reload — otherwise leave-group
    // still filters with the pre-leave roster and can resurrect chat rows.
    groupsRef.current = nextGroups;
    setGroups(nextGroups);
    setContacts(nextContacts);
    setGroupMembers(nextGroupMembers);
    setLanAvailable(lanTransport.isNativeAvailable());
    if (nativeBootstrap) {
      const activity = parseActivityNoticeSnapshot(JSON.stringify(nativeBootstrap.activity));
      if (Platform.OS !== 'android') setActivityNotices(activity.notices);
      setContactsBadgeCount(activity.counts.contacts);
      setGroupsBadgeCount(activity.counts.groups);
      setChatsUnreadCount(activity.chatsUnread);
      setPlazaUnreadCount(activity.plazaUnread ?? null);
    } else {
      await refreshActivity();
    }
    await refreshConversations();
  }, [db, getNativeBootstrapSnapshot, refreshActivity, refreshConversations]);

  useEffect(() => {
    if (!ready) return;
    void refreshConversations();
  }, [inboxRevision, ready, refreshConversations]);

  useEffect(() => {
    let mounted = true;
    setStartupError(null);
    (async () => {
      // agent.14 §7.7.1: inject Hermes anchor before any LAN seal/open (one-way).
      try {
        const { ensureHermesAnchorReady } = await import('@/utils/security-seed');
        await ensureHermesAnchorReady();
      } catch (error) {
        // Keep local app startup available, but fail closed for LAN. Discovery
        // and package-seed derivation require the injected same-package anchor.
        diag('security-seed', 'anchor-injection-failed', {
          errorType: error instanceof Error ? error.name : 'unknown',
          errorMessage: error instanceof Error ? error.message.slice(0, 120) : 'unknown',
        });
        await lanTransport.stopDiscovery().catch(() => undefined);
        setDiscoveryStateFallback(setLanPresenceActive, false);
        setDiscoveryActive(false);
      }
      if (Platform.OS !== 'android') {
        try {
          const { restoreFindMoreWithBssidToNative } = await import('@/services/find-more-bssid');
          await restoreFindMoreWithBssidToNative();
        } catch {
          // preference restore is best-effort
        }
        try {
          const { restoreRoomPassphraseToNative } = await import('@/services/room-passphrase');
          await restoreRoomPassphraseToNative();
        } catch {
          // room passphrase restore is best-effort
        }
      }
      await refresh();
      if (mounted) setReady(true);
    })().catch((error: unknown) => {
      const message = error instanceof Error ? error.message : String(error);
      diag('chat/db', 'app-bootstrap-failed', { error: message.slice(0, 200) });
      if (mounted) setStartupError(message);
    });
    return () => {
      mounted = false;
    };
  }, [refresh, startupAttempt]);

  useEffect(() => {
    /** Throttle announce/sync per peer to avoid discover↔sync storms (and nickname flicker loops). */
    const lastPeerSyncAt = new Map<string, number>();
    const PEER_SYNC_COOLDOWN_MS = 20_000;
    const nativeOwnsDiscoveryDirectory = Platform.OS === 'android';
    const projectPeers = (transform: (previous: DiscoveredPeer[]) => DiscoveredPeer[]) => {
      const next = transform(discoveredPeersRef.current);
      discoveredPeersRef.current = next;
      if (!nativeOwnsDiscoveryDirectory) setDiscoveredPeers(next);
    };
    const refreshAndroidDiscoveryProjection = () => {
      const identityId = activeIdentityRef.current?.identityId;
      if (Platform.OS !== 'android' || !identityId || !LanTransportNative?.getDiscoverySnapshot) return false;
      try {
        const snapshot = JSON.parse(LanTransportNative.getDiscoverySnapshot(identityId)) as {
          running?: boolean; peers?: DiscoveredPeer[]; groups?: DiscoveredGroup[];
        };
        const nextPeers = snapshot.running ? snapshot.peers ?? [] : [];
        const nextGroups = snapshot.running
          ? (snapshot.groups ?? []).filter((group) => !groupsRef.current.some((own) => own.groupId === group.groupId))
          : [];
        discoveredPeersRef.current = nextPeers;
        if (!nativeOwnsDiscoveryDirectory) {
          setDiscoveredPeers(nextPeers);
          setDiscoveredGroups(nextGroups);
        }
        return true;
      } catch {
        return false;
      }
    };

    const unsubPeer = lanTransport.onPeerDiscovered(async (peer) => {
      const selfId = activeIdentityRef.current?.identityId;
      if (selfId && peer.identityId === selfId) return;
      // LanTransport commits the Android peer into NativeDiscoverySnapshot
      // before emitting this complete peer projection. Apply this event delta
      // directly instead of reading/parsing the entire snapshot on every
      // periodic peer-liveness refresh.

      // Native Android discovery now clears delivery backoff and starts its
      // scheduler pass before this UI projection event crosses into JavaScript.
      const prevPeer = discoveredPeersRef.current.find((p) => p.identityId === peer.identityId);
      const endpointChanged =
        !!peer.host &&
        peer.port > 0 &&
        (!prevPeer || prevPeer.host !== peer.host || prevPeer.port !== peer.port);
      const identityMetaChanged =
        !prevPeer ||
        (peer.publicKey?.trim() && peer.publicKey !== prevPeer.publicKey) ||
        (peer.nickname?.trim() &&
          peer.nickname !== prevPeer.nickname &&
          peer.nickname !== peer.identityId.slice(0, 8));
      // BUG-36: peer was past the online TTL (or missing) and is fresh again.
      const wasStale =
        !prevPeer ||
        Date.now() - (prevPeer.discoveredAt || 0) > PEER_DISCOVERY_ONLINE_MS;

      if (peer.host && peer.port > 0) {
        if (Platform.OS !== 'android') {
          clearPeerTransportDead(peer.identityId);
          notePeerDiscoveryLive(peer.identityId);
        }
        if (Platform.OS !== 'android' && (endpointChanged || !prevPeer || wasStale)) {
          try {
            const { forceDueDeliveriesForPeer } = await import('@/services/message-deliveries');
            await forceDueDeliveriesForPeer(db, peer.identityId);
          } catch {
            // best-effort
          }
        }
      }

      // BUG-34: native re-emits liveness ~every 8s on unchanged host:port.
      // Only refresh discoveredAt (+ light flush). Skip contact upsert / group
      // announce storm.
      if (prevPeer && !endpointChanged && !identityMetaChanged) {
        const next = discoveredPeersRef.current.map((p) =>
          p.identityId === peer.identityId
            ? {
                ...p,
                host: peer.host || p.host,
                port: peer.port > 0 ? peer.port : p.port,
                quicPort: peer.quicPort ?? p.quicPort,
                discoveredAt: Date.now(),
              }
            : p
        );
        projectPeers(() => next);
        if (Platform.OS !== 'android') {
          void (async () => {
            const identity = activeIdentityRef.current;
            if (!identity) return;
            const flushed = await flushAllPending(next, identity.identityId);
            if (flushed > 0) bumpInbox();
          })();
        }
        return;
      }

      let nextPeers: DiscoveredPeer[] = [];
      projectPeers((previous) => {
        nextPeers = [
          ...previous.filter((p) => p.identityId !== peer.identityId),
          { ...peer, discoveredAt: Date.now() },
        ];
        return nextPeers;
      });
      if (Platform.OS !== 'android') {
        const identity = activeIdentityRef.current;
        if (identity) void flushAllPending(nextPeers, identity.identityId).then((n) => { if (n > 0) bumpInbox(); });
      }

      const nativeMetadataSync = nativeOwnsDiscoveryDirectory;
      if (nativeMetadataSync) return;

      const peerSync = await syncDiscoveredPeerMetadata(db, {
        identityId: peer.identityId,
        publicKey: peer.publicKey?.trim() ?? '',
        nickname: peer.nickname,
        installationId: peer.installationId,
      });
      const contact = peerSync.contact;
      // Roster may still hold an older identityId for the same person (reinstall /
      // stale invite). Rewrite those rows onto the live peer so Members matches Contacts.
      if (!peerSync.rosterReconciliationHandled) {
        try {
          const reconciled = await repo.reconcileGroupMembersForPeer(db, {
            identityId: peer.identityId,
            publicKey: contact.publicKey,
            nickname: contact.nickname,
          });
          if (reconciled) bumpInbox();
        } catch {
          // best-effort
        }
      } else if (peerSync.rosterReconciled) {
        bumpInbox();
      }
      setContacts((previous) => {
        const found = previous.some((item) => item.identityId === contact.identityId);
        return found
          ? previous.map((item) => item.identityId === contact.identityId ? contact : item)
          : [contact, ...previous];
      });

      // Android's native peer-discovery scheduler announces owned groups,
      // broadcasts the authoritative roster, and requests peer rosters. RN
      // stops after applying the visible peer/contact projection.
      if (Platform.OS === 'android') return;

      const now = Date.now();
      const last = lastPeerSyncAt.get(peer.identityId) ?? 0;
      const withinCooldown = now - last < PEER_SYNC_COOLDOWN_MS;

      // Soft-announce is cheap and must not wait on sync cooldown — otherwise a
      // group created while peers are already online stays invisible on Discover.
      const identity = await getActiveIdentity(db);
      const appInstance = await repo.getAppInstance(db);
      if (!identity || !appInstance) return;
      const myGroups = await repo.listGroupsForIdentity(db, identity.identityId);
      const endpoint = await lanTransport.getLocalEndpoint();
      const host = endpoint?.host ?? appInstance.currentIp;
      const port = endpoint?.port ?? 0;
      if (host && port > 0) {
        for (const group of myGroups) {
          try {
            await announceGroupToPeer({
              group,
              selfIdentityId: identity.identityId,
              selfInstallationId: appInstance.installationId,
              peerIdentityId: peer.identityId,
              host,
              port,
            });
          } catch {
            // best-effort
          }
        }
      }

      if (withinCooldown) return;
      lastPeerSyncAt.set(peer.identityId, now);

      // Full membership sync is throttled — do NOT connectPeer here
      // (that used to overwrite nicknames).
      if (!host || port <= 0) return;
      for (const group of myGroups) {
        const peersForSync = discoveredPeersRef.current.some((p) => p.identityId === peer.identityId)
          ? discoveredPeersRef.current
          : [...discoveredPeersRef.current, { ...peer, discoveredAt: Date.now() }];
        try {
          const { broadcastGroupSync, requestGroupRosterFromPeer } = await import(
            '@/services/groups'
          );
          // Push our roster…
          await broadcastGroupSync({
            db,
            groupId: group.groupId,
            reason: 'bootstrap',
            initiatedBy: identity.identityId,
            discoveredPeers: peersForSync,
          });
          // …and ask them to push theirs (covers missed join while we were offline).
          await requestGroupRosterFromPeer({
            selfIdentityId: identity.identityId,
            selfInstallationId: appInstance.installationId,
            peerIdentityId: peer.identityId,
            groupId: group.groupId,
            host: peer.host,
            port: peer.port,
          });
        } catch {
          // best-effort
        }
        try {
          const { sendViewSyncRootToPeer } = await import('@/services/protocol-control');
          await sendViewSyncRootToPeer({
            db,
            groupId: group.groupId,
            selfIdentityId: identity.identityId,
            selfInstallationId: appInstance.installationId,
            peerIdentityId: peer.identityId,
          });
        } catch {
          // best-effort
        }
        // agent.27: no BD key_restore on peer discover — group chat uses pairwise sessions.
      }
    });

    const unsubLost = lanTransport.onPeerLost((identityId) => {
      if (refreshAndroidDiscoveryProjection()) return;
      if (nativeOwnsDiscoveryDirectory) return;
      projectPeers((prev) => prev.filter((p) => p.identityId !== identityId));
      setDiscoveredGroups((prev) =>
        prev.flatMap((g) => {
          const announcers = (g.announcers ?? []).filter((a) => a.identityId !== identityId);
          const hostStill = !!g.hostIdentityId && g.hostIdentityId !== identityId;
          if (!hostStill && announcers.length === 0) return [];
          if (!hostStill && announcers[0]) {
            const next = announcers[0];
            return [
              {
                ...g,
                announcers,
                hostIdentityId: next.identityId,
                host: next.host,
                port: next.port,
              },
            ];
          }
          return [{ ...g, announcers }];
        })
      );
      // Do not markPeerTransportDead here: native peer TTL is QUIC idhb (~30s)
      // (flaky multicast). Transport-dead belongs to TCP send failures only
      // (messaging/outbox). Otherwise a brief hb gap freezes 1:1 for 60s.
    });

    const unsubGroup = lanTransport.onGroupDiscovered((group) => {
      if (refreshAndroidDiscoveryProjection()) return;
      if (nativeOwnsDiscoveryDirectory) return;
      console.info(`[gadv] js group=${group.groupId.slice(0, 8)} host=${(group.hostIdentityId ?? '').slice(0, 8)}`);
      // Skip if we already belong — Discover shows own groups separately.
      if (groupsRef.current.some((g) => g.groupId === group.groupId)) {
        console.info(`[gadv] js skip own group=${group.groupId.slice(0, 8)}`);
        return;
      }
      // Same-cohort only: announcer must currently be heartbeat-visible.
      const announcerLive = discoveredPeersRef.current.some(
        (p) => p.identityId === group.hostIdentityId
      );
      if (!announcerLive) {
        console.info(`[gadv] js skip peer-not-live host=${(group.hostIdentityId ?? '').slice(0, 8)}`);
        return;
      }
      setDiscoveredGroups((prev) => mergeDiscoveredGroup(prev, {
        groupId: group.groupId,
        groupName: group.groupName,
        groupType: group.groupType === 'lan_bound' ? 'lan_bound' : 'lan_unbound',
        groupEpoch: group.groupEpoch,
        host: group.host,
        port: group.port,
        hostIdentityId: group.hostIdentityId,
        discoveredAt: Date.now(),
      }));
    });

    const refreshGroupDirectory = async (identityId: string) => {
      if (Platform.OS === 'android') {
        groupsRef.current = [];
        setGroups([]);
        setGroupMembers([]);
        return;
      }
      const snapshot = await repo.getAppProviderDirectorySnapshot(identityId);
      if (snapshot) {
        groupsRef.current = snapshot.groups;
        setGroups(snapshot.groups);
        setGroupMembers(snapshot.groupMembers);
        return;
      }
      const [nextGroups, nextMembers] = await Promise.all([
        repo.listGroupsForIdentity(db, identityId),
        repo.listAllGroupMembers(db),
      ]);
      groupsRef.current = nextGroups;
      setGroups(nextGroups);
      setGroupMembers(nextMembers);
    };

    const unsubMessage = lanTransport.onMessageReceived(async (envelope) => {
      // Android already hydrates these values into provider refs before LAN
      // presence starts. Avoid reopening Expo SQLite for every native ingress
      // event; keep the repository reads as a defensive fallback and for iOS.
      // Native Android bootstrap populated these refs before discovery starts.
      // Do not reopen Expo SQLite from the inbox callback if lifecycle state is
      // temporarily absent; the native gate already owns the authoritative
      // sender and installation lookup for Android packets.
      const identity = Platform.OS === 'android'
        ? activeIdentityRef.current
        : await getActiveIdentity(db);
      const appInstance = Platform.OS === 'android'
        ? instanceRef.current
        : await repo.getAppInstance(db);
      if (!identity || !appInstance) return;
      const result = await handleInboundMessage({
        db,
        selfIdentityId: identity.identityId,
        selfPublicKey: identity.publicKey,
        selfNickname: identity.nickname,
        selfInstallationId: appInstance.installationId,
        envelope,
        discoveredPeers: discoveredPeersRef.current,
      });
      if (result.kind === 'ignored') return;
      if (result.kind === 'system_projection_changed') {
        await refreshActivity();
        bumpInbox();
        return;
      }
      if (result.kind === 'group_roster_changed') {
        await refreshGroupDirectory(identity.identityId);
        await refreshActivity();
        bumpInbox();
        return;
      }
      if (result.kind === 'group_member_nickname_updated') {
        await refreshGroupDirectory(identity.identityId);
        bumpInbox();
        return;
      }
      if (result.kind === 'friend_incoming') {
        if (result.nativeCommitted !== true) await syncFriendActivityNotice(db, 'friend_incoming', result.peerIdentityId);
      }
      if (result.kind === 'friend_accepted') {
        if (result.nativeCommitted !== true) await syncFriendActivityNotice(db, 'friend_accepted', result.peerIdentityId);
      }
      if (result.kind === 'friend_rejected') {
        if (result.nativeCommitted !== true) {
          const { dismissActivityNoticesByKindKey } = await import('@/services/activity-notices');
          await dismissActivityNoticesByKindKey(db, 'friend_incoming', result.peerIdentityId);
        }
      }
      if (
        result.kind === 'friend_accepted' ||
        result.kind === 'friend_incoming' ||
        result.kind === 'friend_rejected'
      ) {
        setContacts(await repo.listContacts(db));
      }
      if (result.kind === 'nickname_updated') {
        setContacts(await repo.listContacts(db));
        projectPeers((prev) =>
          prev.map((p) =>
            p.identityId === result.peerIdentityId
              ? { ...p, nickname: result.nickname }
              : p
          )
        );
      }
      if (result.kind === 'group_join_pending') {
        if (result.nativeCommitted !== true) await syncGroupJoinIncomingNotices(db, result.groupId);
      }
      if (result.kind === 'group_joined') {
        if (result.nativeCommitted !== true) await recordGroupJoinedNoticeForGroup(db, result.groupId);
        await refreshGroupDirectory(identity.identityId);
        // Mutual membership is now local. Android asks the native hello state
        // machine to initiate the pairwise roots; other platforms keep JS.
        if (result.nativeCommitted === true) {
          // Native invite admission already broadcasts the committed roster
          // and starts the group-peer exchange; this is only a UI projection.
        } else if (Platform.OS === 'android') {
          void nativeChatThreadEvents!.requestGroupPeerHellosForGroup(identity.identityId, result.groupId).catch((error) => {
            diag('gpeer-hello', 'native-group-initiate-failed', {
              group: result.groupId.slice(0, 8),
              error: error instanceof Error ? error.message.slice(0, 160) : String(error).slice(0, 160),
            });
          });
        } else {
          void (async () => {
            try {
              const { establishGroupPeerKeyExchangesForGroup } = await import('@/services/group-peer-hello');
              await establishGroupPeerKeyExchangesForGroup({
                db,
                selfIdentityId: identity.identityId,
                selfPublicKey: identity.publicKey,
                groupId: result.groupId,
              });
            } catch {
              // background exchange logs its own failures
            }
          })();
        }
        // Android's native one-second QUIC heartbeat scheduler reads the
        // current group Merkle roots and signs them from SQLite/Keystore.
        // Keep the JS refresh only on platforms without that owner.
        if (Platform.OS !== 'android') {
          try {
            const { pushIdentityAndGroupHeartbeats } = await import('@/services/lan-heartbeat');
            const inst = instanceRef.current;
            if (inst) {
              await pushIdentityAndGroupHeartbeats({
                db,
                identity,
                installationId: inst.installationId,
                groups: await repo.listGroupsForIdentity(db, identity.identityId),
                discoveredPeers: discoveredPeersRef.current,
                contacts: contactsRef.current,
              });
            }
          } catch {
            // best-effort
          }
        }
      }
      if (result.kind === 'group_announce') {
        if (Platform.OS === 'android') {
          // Android has already checked sender liveness and local membership
          // before recording this in NativeDiscoverySnapshot.
          refreshAndroidDiscoveryProjection();
        } else {
          const alreadyMember = await repo.getGroup(db, result.group.groupId);
          if (!alreadyMember) {
            const announcerLive = discoveredPeersRef.current.some(
              (p) => p.identityId === result.group.hostIdentityId
            );
            if (announcerLive) {
              setDiscoveredGroups((prev) => mergeDiscoveredGroup(prev, result.group));
            }
          }
        }
      }
      await refreshActivity();
      bumpInbox();
    });

    const unsubAck = Platform.OS === 'android' ? () => undefined : lanTransport.onAckReceived(async (ack) => {
      const identity = activeIdentityRef.current;
      if (!identity) return;
      await handleInboundAck({ db, selfIdentityId: identity.identityId, ack });
      bumpInbox();
    });
    const nativeAckCommit = Platform.OS === 'android'
      ? nativeChatThreadEvents!.addListener('onNativeAckCommitted', ({ ownerIdentityId }) => {
        if (ownerIdentityId === activeIdentityRef.current?.identityId) bumpInbox();
      })
      : undefined;

    const unsubGroupHeartbeat = lanTransport.onGroupHeartbeat((hb) => {
      // agent.14 §4.4: native already verified the signature — just record freshness.
      // Android's verified native event already carries the key-bound identity
      // ID; avoid hashing the same key a second time in Hermes. Keep deriving
      // it on iOS where verification and identity binding remain in JS.
      const identityId = Platform.OS === 'android'
        ? (hb.identityId ?? deriveIdentityId(hb.identityPub))
        : deriveIdentityId(hb.identityPub);
      // Android's LanTransport event ingress already records group freshness and
      // peer liveness in NativeDiscoverySnapshot before bridging the event to RN.
      if (Platform.OS !== 'android') {
        recordGroupHeartbeatSeen(hb.groupId, identityId, hb.ts);
        if (identityId) notePeerDiscoveryLive(identityId, hb.ts);
      }
      void (async () => {
        const identity = activeIdentityRef.current;
        if (!identity || identityId === identity.identityId) return;
        if (Platform.OS !== 'android') {
          try {
            const { ensureGroupPeerHellosForPeer } = await import('@/services/group-peer-hello');
            await ensureGroupPeerHellosForPeer({
              db,
              selfIdentityId: identity.identityId,
              selfPublicKey: identity.publicKey,
              peerIdentityId: identityId,
            });
          } catch {
            // best-effort
          }
        }
      })();
      // BUG-22 / heartbeat-as-supplementary-membership: a peer's signed group
      // The Android native heartbeat receiver now compares the signed remote
      // view root against SQLite and starts the native system-message exchange.
      // Keep this repository/protocol coordinator only for the iOS path.
      if (Platform.OS !== 'android' || !hb.nativeReconciled) void (async () => {
        const identity = activeIdentityRef.current;
        const inst = instanceRef.current;
        if (!identity || !inst) return;
        if (identityId === identity.identityId) return;
        try {
          const has = await repo.getGroup(db, hb.groupId);
          if (!has) return;
          // agent.27: generation mismatch no longer triggers BD heal.
          const { computeGroupMergleRoot, clearDiffProgress } = await import(
            '@/services/group-view-sync'
          );
          const localRoot = await computeGroupMergleRoot(db, hb.groupId);
          if (localRoot === hb.mergleRoot) return;
          // Only act once per DISTINCT remote root value for this (group, peer):
          // avoids re-triggering on every heartbeat when a pair genuinely can't
          // converge (would be a hot loop), while still reacting immediately when
          // the peer's root actually changes (e.g. a member re-joined).
          const key = `${hb.groupId}|${identityId}`;
          if (groupHbDiffTriggeredRoot.get(key) === hb.mergleRoot) return;
          groupHbDiffTriggeredRoot.set(key, hb.mergleRoot);
          // A changed remote root is fresh progress information — drop any grown
          // no-progress backoff for this pair so the DIFF fires now.
          clearDiffProgress(hb.groupId, identityId);
          const { sendViewSyncRootToPeer } = await import('@/services/protocol-control');
          await sendViewSyncRootToPeer({
            db,
            groupId: hb.groupId,
            selfIdentityId: identity.identityId,
            selfInstallationId: inst.installationId,
            peerIdentityId: identityId,
          });
        } catch {
          // best-effort
        }
      })();
    });

    const unsubQuicSessionReady = Platform.OS === 'android' ? () => undefined : lanTransport.onQuicSessionReady((payload) => {
      void (async () => {
        const identity = activeIdentityRef.current;
        if (!identity) return;
        // Android's native heartbeat scheduler reads the authoritative roster
        // and signs/pushes heartbeats for every live QUIC link. Keep this
        // per-link repository implementation only on non-Android platforms.
        if (Platform.OS !== 'android') {
          const inst = instanceRef.current;
          if (!inst) return;
          const { pushQuicLinkHeartbeatsForPeer } = await import('@/services/lan-quic-heartbeat');
          await pushQuicLinkHeartbeatsForPeer({
            db,
            identity,
            peerIdentityId: payload.peerIdentityId,
            quicFinger: payload.quicFinger,
            groups: groupsRef.current,
            discoveredPeers: discoveredPeersRef.current,
            installationId: inst.installationId,
          });
        }
        if (Platform.OS !== 'android') {
          try {
            const { ensureGroupPeerHellosForPeer } = await import('@/services/group-peer-hello');
            await ensureGroupPeerHellosForPeer({
              db,
              selfIdentityId: identity.identityId,
              selfPublicKey: identity.publicKey,
              peerIdentityId: payload.peerIdentityId,
            });
          } catch {
            // best-effort
          }
        }
      })();
    });

    const unsubGroupPeerHello = Platform.OS === 'android' ? () => undefined : lanTransport.onGroupPeerHello((hello) => {
      // Android's native inbound dispatcher owns this event and never installs
      // a React/SQLite/DH listener. This handler exists only for iOS.
      void (async () => {
        const identity = activeIdentityRef.current;
        if (!identity) {
          diag('gpeer-hello', 'js-skip', { reason: 'no-identity' });
          return;
        }
        if (hello.fromIdentityId === identity.identityId) return;
        try {
          const { handleInboundGroupPeerHello } = await import('@/services/group-peer-hello');
          await handleInboundGroupPeerHello({
            db,
            selfIdentityId: identity.identityId,
            selfPublicKey: identity.publicKey,
            hello,
          });
        } catch (e) {
          diag('gpeer-hello', 'js-handle-error', {
            peer: hello.fromIdentityId.slice(0, 8),
            group: hello.groupId.slice(0, 8),
            err: e instanceof Error ? e.message : String(e),
          });
        }
      })();
    });

    const unsubGroupSync = Platform.OS === 'android' ? () => undefined : lanTransport.onGroupSync(async (sync) => {
      const identity = await getActiveIdentity(db);
      if (!identity) return;
      await applyGroupSync({
        db,
        selfIdentityId: identity.identityId,
        sync,
        discoveredPeers: discoveredPeersRef.current,
      });
      await refreshGroupDirectory(identity.identityId);
      bumpInbox();
    });
    const nativeGroupSyncCommit = Platform.OS === 'android'
      ? nativeChatThreadEvents!.addListener('onNativeGroupSyncCommitted', ({ ownerIdentityId }) => {
        if (ownerIdentityId !== activeIdentityRef.current?.identityId) return;
        void (async () => {
          await refreshGroupDirectory(ownerIdentityId);
          bumpInbox();
        })().catch((error) => diag('group-sync', 'native-refresh-failed', {
          error: error instanceof Error ? error.message.slice(0, 160) : String(error).slice(0, 160),
        }));
      })
      : undefined;
    const nativePeerMetadataCommit = Platform.OS === 'android'
      ? nativeChatThreadEvents!.addListener('onNativePeerMetadataSynced', ({ ownerIdentityId, result }) => {
        if (ownerIdentityId !== activeIdentityRef.current?.identityId) return;
        try {
          const peerSync = parseDiscoveredPeerMetadataResult(result);
          setContacts((previous) => {
            const found = previous.some((item) => item.identityId === peerSync.contact.identityId);
            return found
              ? previous.map((item) => item.identityId === peerSync.contact.identityId ? peerSync.contact : item)
              : [peerSync.contact, ...previous];
          });
          if (peerSync.rosterReconciled) bumpInbox();
        } catch (error) {
          diag('peer-discovery', 'native-metadata-event-invalid', {
            error: error instanceof Error ? error.message.slice(0, 120) : String(error).slice(0, 120),
          });
        }
      })
      : undefined;
    const nativeInboundChatCommit = Platform.OS === 'android'
      ? nativeChatThreadEvents!.addListener('onNativeInboundChatCommitted', ({ ownerIdentityId, groupId, activitySnapshot }) => {
        if (ownerIdentityId !== activeIdentityRef.current?.identityId) return;
        if (activitySnapshot) {
          try {
            const snapshot = parseActivityNoticeSnapshot(activitySnapshot);
            if (Platform.OS !== 'android') setActivityNotices(snapshot.notices);
            setContactsBadgeCount(snapshot.counts.contacts);
            setGroupsBadgeCount(snapshot.counts.groups);
            setChatsUnreadCount(snapshot.chatsUnread);
            setPlazaUnreadCount(snapshot.plazaUnread);
          } catch (error) {
            diag('inbox', 'native-activity-snapshot-invalid', {
              error: error instanceof Error ? error.message.slice(0, 120) : String(error).slice(0, 120),
            });
            void refreshActivity();
          }
        } else {
          void refreshActivity();
        }
        if (groupId) {
          void refreshGroupDirectory(ownerIdentityId).catch((error) => diag('inbox', 'native-group-refresh-failed', {
            error: error instanceof Error ? error.message.slice(0, 160) : String(error).slice(0, 160),
          }));
        }
        bumpInbox();
      })
      : undefined;
    const nativePlazaPacketCommit = Platform.OS === 'android'
      ? nativeChatThreadEvents!.addListener('onNativePlazaPacketCommitted', ({ ownerId, activitySnapshot }) => {
        if (ownerId !== activeIdentityRef.current?.identityId) return;
        if (!activitySnapshot) {
          void refreshActivity();
          return;
        }
        try {
          const snapshot = parseActivityNoticeSnapshot(activitySnapshot);
          setContactsBadgeCount(snapshot.counts.contacts);
          setGroupsBadgeCount(snapshot.counts.groups);
          setChatsUnreadCount(snapshot.chatsUnread);
          setPlazaUnreadCount(snapshot.plazaUnread);
        } catch (error) {
          diag('plaza', 'native-activity-snapshot-invalid', {
            error: error instanceof Error ? error.message.slice(0, 120) : String(error).slice(0, 120),
          });
          void refreshActivity();
        }
      })
      : undefined;
    const nativeInboundControlCommit = Platform.OS === 'android'
      ? nativeChatThreadEvents!.addListener('onNativeInboundControlCommitted', (event) => {
        if (event.ownerIdentityId !== activeIdentityRef.current?.identityId) return;
        void (async () => {
          const refreshCommittedActivity = async () => {
            if (!event.activitySnapshot) {
              await refreshActivity();
              return;
            }
            const snapshot = parseActivityNoticeSnapshot(event.activitySnapshot);
            if (Platform.OS !== 'android') setActivityNotices(snapshot.notices);
            setContactsBadgeCount(snapshot.counts.contacts);
            setGroupsBadgeCount(snapshot.counts.groups);
            setChatsUnreadCount(snapshot.chatsUnread);
            setPlazaUnreadCount(snapshot.plazaUnread);
          };
          if (event.kind === 'projection_changed') {
            await refreshCommittedActivity();
            bumpInbox();
            return;
          }
          if (event.kind === 'group_roster_changed' && event.groupId) {
            await refreshGroupDirectory(event.ownerIdentityId);
            await refreshCommittedActivity();
            bumpInbox();
            return;
          }
          if (event.kind === 'group_member_nickname_updated' && event.groupId) {
            await refreshGroupDirectory(event.ownerIdentityId);
            bumpInbox();
            return;
          }
          if (event.kind === 'group_announce') refreshAndroidDiscoveryProjection();
          if (event.kind === 'friend_rejected' || event.kind === 'friend_accepted' || event.kind === 'friend_incoming') {
            if (event.contactSnapshotResolved && event.peerIdentityId) {
              const contact = event.contactSnapshot ? parseNativeContactSnapshot(event.contactSnapshot) : null;
              setContacts((previous) => contact
                ? previous.some((item) => item.identityId === contact.identityId)
                  ? previous.map((item) => item.identityId === contact.identityId ? contact : item)
                  : [contact, ...previous]
                : previous.filter((item) => item.identityId !== event.peerIdentityId));
            } else {
              setContacts(await repo.listContacts(db));
            }
          }
          if (event.kind === 'nickname_updated' && event.peerIdentityId && event.nickname) {
            if (event.contactSnapshotResolved) {
              const contact = event.contactSnapshot ? parseNativeContactSnapshot(event.contactSnapshot) : null;
              setContacts((previous) => contact
                ? previous.map((item) => item.identityId === contact.identityId ? contact : item)
                : previous.filter((item) => item.identityId !== event.peerIdentityId));
            } else {
              setContacts(await repo.listContacts(db));
            }
            projectPeers((previous) => previous.map((peer) =>
              peer.identityId === event.peerIdentityId ? { ...peer, nickname: event.nickname! } : peer));
          }
          if (event.kind === 'group_joined') await refreshGroupDirectory(event.ownerIdentityId);
          await refreshCommittedActivity();
          bumpInbox();
        })().catch((error) => diag('inbox', 'native-control-projection-failed', {
          kind: event.kind,
          error: error instanceof Error ? error.message.slice(0, 160) : String(error).slice(0, 160),
        }));
      })
      : undefined;
    const nativeGroupSyncError = Platform.OS === 'android'
      ? nativeChatThreadEvents!.addListener('onNativeGroupSyncError', ({ ownerIdentityId, message }) => {
        if (ownerIdentityId === activeIdentityRef.current?.identityId) diag('group-sync', 'native-commit-failed', { message: message.slice(0, 160) });
      })
      : undefined;
    const unsubFg = lanTransport.onForegroundChanged((fg) => {
      setIsForegroundCapable(fg);
      if (fg && Platform.OS !== 'android') {
        void (async () => {
          const identity = await getActiveIdentity(db);
          if (!identity) return;
          setDiscoveredPeers((peers) => {
            void flushAllPending(peers, identity.identityId).then((n) => {
              if (n > 0) bumpInbox();
            });
            return peers;
          });
        })();
      }
    });

    const appSub = AppState.addEventListener('change', (state) => {
      // Android's Expo module lifecycle callback is the source of truth for
      // foreground capability. Keep AppState here for integrity refresh and
      // the non-Android fallback, but don't race a second JS mirror against it.
      if (Platform.OS !== 'android') {
        if (state !== 'active') {
          setIsForegroundCapable(false);
        } else {
          setIsForegroundCapable(lanTransport.isForegroundCapable());
        }
      }
      if (state === 'active') {
        // agent.30 — opportunistic Integrity when returning to foreground (skip if unavailable).
        void import('@/services/play-integrity').then(({ maybeRefreshPlayIntegrity }) => {
          void maybeRefreshPlayIntegrity();
        });
      }
    });

    const onNetworkChanged = (connected: boolean) => {
      setNetworkRevision((n) => n + 1);
      if (connected) {
        void import('@/services/play-integrity').then(({ maybeRefreshPlayIntegrity }) => {
          void maybeRefreshPlayIntegrity();
        });
      }
      if (Platform.OS !== 'android') void (async () => {
        const identity = await getActiveIdentity(db);
        if (!identity) return;
        setDiscoveredPeers((peers) => {
          void flushAllPending(peers, identity.identityId).then((n) => {
            if (n > 0) bumpInbox();
          });
          return peers;
        });
      })();
    };
    const netSub = Platform.OS === 'android'
      ? LanTransportNative?.addListener('onNetworkChanged', (event) => onNetworkChanged(event.connected))
      : Network.addNetworkStateListener((net) => onNetworkChanged(Boolean(net.isConnected)));

    return () => {
      unsubPeer();
      unsubLost();
      unsubGroup();
      unsubMessage();
      unsubAck();
      nativeAckCommit?.remove();
      unsubGroupHeartbeat();
      unsubGroupPeerHello();
      unsubQuicSessionReady();
      unsubGroupSync();
      nativeGroupSyncCommit?.remove();
      nativePeerMetadataCommit?.remove();
      nativeInboundChatCommit?.remove();
      nativePlazaPacketCommit?.remove();
      nativeInboundControlCommit?.remove();
      nativeGroupSyncError?.remove();
      unsubFg();
      appSub.remove();
      netSub?.remove();
    };
  }, [bumpInbox, db, flushAllPending, refreshActivity]);

  const createNewIdentity = useCallback(
    async (nickname: string, avatarId?: number, migrationBootstrap = false, activate = true) => {
      const resumeLan = lanPresenceActiveRef.current;
      if (!activate) {
        const identity = await createIdentity(db, nickname, avatarId as 1 | 2 | 3 | undefined, false, false);
        await refresh();
        return identity;
      }
      const nativeOwnsIdentityLifecycle = Platform.OS === 'android';
      if (!nativeOwnsIdentityLifecycle) {
        await lanTransport.stopDiscovery();
        setDiscoveryStateFallback(setLanPresenceActive, false);
      }
      discoveredPeersRef.current = [];
      setDiscoveredPeers([]);
      setDiscoveredGroups([]);
      const identity = await createIdentity(db, nickname, avatarId as 1 | 2 | 3 | undefined, migrationBootstrap);
      await refresh();
      bumpInbox();
      if (resumeLan) {
        // The native identity transaction already restarted discovery under
        // the new owner. Its lifecycle event updates the React projection.
        if (nativeOwnsIdentityLifecycle) return identity;
        if (Platform.OS === 'android') {
          const nativeOwner = await lanTransport.startActiveDiscovery();
          if (nativeOwner) {
            setLanAvailable(lanTransport.isNativeAvailable());
            setDiscoveryStateFallback(setLanPresenceActive, true);
            return identity;
          }
        }
        const appInstance = await repo.getAppInstance(db);
        if (appInstance) {
          await lanTransport.startDiscovery({
            identityId: identity.identityId,
            publicKey: identity.publicKey,
            nickname: identity.nickname,
            installationId: appInstance.installationId,
            serviceType: '_qutiscytale._tcp.',
          });
          setLanAvailable(lanTransport.isNativeAvailable());
          setDiscoveryStateFallback(setLanPresenceActive, true);
        }
      }
      return identity;
    },
    [bumpInbox, db, refresh]
  );

  const switchIdentity = useCallback(
    async (identityId: string) => {
      const resumeLan = lanPresenceActiveRef.current;
      const previousIdentityId = activeIdentityRef.current?.identityId ?? null;
      const nativeOwnsIdentityLifecycle = Platform.OS === 'android';
      // Android activateIdentity now owns stop → SQLite owner switch → resume
      // on the native lifecycle lane. Keep this orchestration for iOS and old
      // Android modules only.
      if (!nativeOwnsIdentityLifecycle) {
        await lanTransport.stopDiscovery();
        setDiscoveryStateFallback(setLanPresenceActive, false);
      }
      discoveredPeersRef.current = [];
      setDiscoveredPeers([]);
      setDiscoveredGroups([]);
      try {
        // On current Android, activateIdentity performs the transport handoff
        // before committing the new owner. Older modules and iOS were stopped
        // above to keep packets from crossing the identity boundary.
        await setActiveIdentity(db, identityId);
      } catch (error) {
        // Native activation already attempts restoration on failure; this
        // idempotent retry also covers older modules and a transient restart error.
        if (!nativeOwnsIdentityLifecycle && resumeLan && previousIdentityId) {
          const nativeOwner = await lanTransport.startActiveDiscovery().catch(() => null);
          if (nativeOwner === previousIdentityId) {
            setLanAvailable(lanTransport.isNativeAvailable());
            setDiscoveryStateFallback(setLanPresenceActive, true);
          } else if (nativeOwner === null) {
            const previousIdentity = await getActiveIdentity(db).catch(() => null);
            const appInstance = await repo.getAppInstance(db).catch(() => null);
            if (previousIdentity?.identityId === previousIdentityId && appInstance) {
              await lanTransport.startDiscovery({
                identityId: previousIdentity.identityId,
                publicKey: previousIdentity.publicKey,
                nickname: previousIdentity.nickname,
                installationId: appInstance.installationId,
                serviceType: '_qutiscytale._tcp.',
              }).catch(() => undefined);
              setLanAvailable(lanTransport.isNativeAvailable());
              setDiscoveryStateFallback(setLanPresenceActive, true);
            }
          }
        }
        throw error;
      }
      await refresh();
      bumpInbox();
      if (resumeLan) {
        if (nativeOwnsIdentityLifecycle) return;
        if (Platform.OS === 'android') {
          const nativeOwner = await lanTransport.startActiveDiscovery();
          if (nativeOwner) {
            setLanAvailable(lanTransport.isNativeAvailable());
            setDiscoveryStateFallback(setLanPresenceActive, true);
            return;
          }
        }
        const identity = await getActiveIdentity(db);
        const appInstance = await repo.getAppInstance(db);
        if (identity && appInstance) {
          await lanTransport.startDiscovery({
            identityId: identity.identityId,
            publicKey: identity.publicKey,
            nickname: identity.nickname,
            installationId: appInstance.installationId,
            serviceType: '_qutiscytale._tcp.',
          });
          setLanAvailable(lanTransport.isNativeAvailable());
          setDiscoveryStateFallback(setLanPresenceActive, true);
        }
      }
    },
    [bumpInbox, db, refresh]
  );

  const completeMigrationTakeover = useCallback(async (targetIdentityId: string, bootstrapIdentityId: string | null, importedIdentityIds: string[]) => {
    const resumeLan = lanPresenceActiveRef.current;
    const previousIdentityId = activeIdentityRef.current?.identityId ?? null;
    const nativeOwnsIdentityLifecycle = Platform.OS === 'android';
    if (!nativeOwnsIdentityLifecycle) {
      await lanTransport.stopDiscovery();
      setDiscoveryStateFallback(setLanPresenceActive, false);
    }
    discoveredPeersRef.current = [];
    setDiscoveredPeers([]);
    setDiscoveredGroups([]);
    const committed = await repo.completeMigrationTakeoverNative({ targetIdentityId, bootstrapIdentityId, importedIdentityIds });
    if (!committed) {
      await setActiveIdentity(db, targetIdentityId);
      if (bootstrapIdentityId && bootstrapIdentityId !== targetIdentityId && !importedIdentityIds.includes(bootstrapIdentityId)) {
        await repo.setIdentityStatus(db, bootstrapIdentityId, 'archived');
        await repo.setSetting(db, 'migrationBootstrapIdentityId', '');
      }
    } else if (previousIdentityId && previousIdentityId !== targetIdentityId) {
      const { clearGroupPeerSessions } = await import('@/services/group-peer-session');
      clearGroupPeerSessions();
    }
    await refresh();
    bumpInbox();
    if (resumeLan) {
      if (committed && nativeOwnsIdentityLifecycle) return;
      if (Platform.OS === 'android') {
        const nativeOwner = await lanTransport.startActiveDiscovery();
        if (nativeOwner) {
          setLanAvailable(lanTransport.isNativeAvailable());
          setDiscoveryStateFallback(setLanPresenceActive, true);
          return;
        }
      }
      const identity = await getActiveIdentity(db);
      const appInstance = await repo.getAppInstance(db);
      if (identity && appInstance) {
        await lanTransport.startDiscovery({
          identityId: identity.identityId,
          publicKey: identity.publicKey,
          nickname: identity.nickname,
          installationId: appInstance.installationId,
          serviceType: '_qutiscytale._tcp.',
        });
        setLanAvailable(lanTransport.isNativeAvailable());
        setDiscoveryStateFallback(setLanPresenceActive, true);
      }
    }
  }, [bumpInbox, db, refresh]);

  const renameIdentityById = useCallback(
    async (identityId: string, nickname: string) => {
      const trimmed = nickname.trim();
      if (!trimmed) throw new Error('Nickname cannot be empty');
      const nativeManaged = Platform.OS === 'android';
      const target = nativeManaged ? null : await repo.getIdentity(db, identityId);
      if (!nativeManaged && (!target || target.status !== 'active')) {
        throw new Error('Identity not found');
      }

      await renameIdentity(db, identityId, trimmed);

      if (!nativeManaged) {
        const active = await getActiveIdentity(db);
        if (active?.identityId === identityId) {
          const appInstance = await repo.getAppInstance(db);
          try {
            await lanTransport.updateDiscoveryIdentity({ nickname: trimmed });
          } catch {
            // Discovery may be stopped.
          }
          const peerIds = discoveredPeers.map((p) => p.identityId);
          if (appInstance && peerIds.length > 0) {
            await broadcastNicknameUpdate({
              selfIdentityId: identityId,
              selfInstallationId: appInstance.installationId,
              selfPublicKey: target!.publicKey,
              nickname: trimmed,
              peerIdentityIds: peerIds,
            });
          }
        }
      }

      await refresh();
      bumpInbox();
    },
    [bumpInbox, db, discoveredPeers, refresh]
  );

  const renameActiveIdentity = useCallback(
    async (nickname: string) => {
      const identity = await getActiveIdentity(db);
      if (!identity) throw new Error('No active identity');
      await renameIdentityById(identity.identityId, nickname);
    },
    [db, renameIdentityById]
  );

  const setAvatarById = useCallback(
    async (identityId: string, avatarId: number) => {
      await setIdentityAvatar(db, identityId, avatarId);
      await refresh();
      bumpInbox();
    },
    [bumpInbox, db, refresh]
  );

  const setActiveAvatar = useCallback(
    async (avatarId: number) => {
      const identity = await getActiveIdentity(db);
      if (!identity) throw new Error('No active identity');
      await setAvatarById(identity.identityId, avatarId);
    },
    [db, setAvatarById]
  );

  const deleteIdentityById = useCallback(
    async (identityId: string) => {
      const deletingActive = activeIdentityRef.current?.identityId === identityId;
      const resumeLan = deletingActive && lanPresenceActiveRef.current;
      const nativeOwnsIdentityLifecycle = Platform.OS === 'android';
      if (deletingActive) {
        if (!nativeOwnsIdentityLifecycle) {
          await lanTransport.stopDiscovery();
          setDiscoveryStateFallback(setLanPresenceActive, false);
          setDiscoveryActive(false);
        }
        discoveredPeersRef.current = [];
        setDiscoveredPeers([]);
        setDiscoveredGroups([]);
      }
      try {
        await deleteIdentity(db, identityId);
      } catch (error) {
        if (!nativeOwnsIdentityLifecycle && resumeLan) {
          try {
            if (Platform.OS === 'android') {
              const owner = await lanTransport.startActiveDiscovery();
              if (owner) {
                setDiscoveryActive(true);
                setLanAvailable(lanTransport.isNativeAvailable());
                setDiscoveryStateFallback(setLanPresenceActive, true);
              }
            } else {
              const identity = await getActiveIdentity(db);
              const appInstance = instanceRef.current ?? await repo.getAppInstance(db);
              if (identity && appInstance) {
                await lanTransport.startDiscovery({
                  identityId: identity.identityId,
                  publicKey: identity.publicKey,
                  nickname: identity.nickname,
                  installationId: appInstance.installationId,
                  serviceType: '_qutiscytale._tcp.',
                });
                setDiscoveryActive(true);
                setLanAvailable(lanTransport.isNativeAvailable());
                setDiscoveryStateFallback(setLanPresenceActive, true);
              }
            }
          } catch {
            // Preserve the original identity-deletion error; the lifecycle state remains stopped.
          }
        }
        throw error;
      }
      await refresh();
      if (resumeLan) {
        if (nativeOwnsIdentityLifecycle) return;
        try {
          if (Platform.OS === 'android') {
            const owner = await lanTransport.startActiveDiscovery();
            if (owner) {
              setDiscoveryActive(true);
              setLanAvailable(lanTransport.isNativeAvailable());
              setDiscoveryStateFallback(setLanPresenceActive, true);
            }
          } else {
            const identity = activeIdentityRef.current;
            const appInstance = instanceRef.current ?? await repo.getAppInstance(db);
            if (identity && appInstance) {
              await lanTransport.startDiscovery({
                identityId: identity.identityId,
                publicKey: identity.publicKey,
                nickname: identity.nickname,
                installationId: appInstance.installationId,
                serviceType: '_qutiscytale._tcp.',
              });
              setDiscoveryActive(true);
              setLanAvailable(lanTransport.isNativeAvailable());
              setDiscoveryStateFallback(setLanPresenceActive, true);
            }
          }
        } catch {
          // Identity archival already committed; let the user restart discovery from the UI.
        }
      }
    },
    [db, refresh]
  );

  const startLanPresence = useCallback(async () => {
    if (Platform.OS === 'android') {
      const nativeOwner = await lanTransport.startActiveDiscovery();
      if (nativeOwner) {
        setDiscoveryActive(true);
        setLanAvailable(lanTransport.isNativeAvailable());
        setDiscoveryStateFallback(setLanPresenceActive, true);
        // NativeChatOutboxScheduler receives the native discovery-start signal
        // and owns Android's first pass as well as subsequent retry passes.
        return;
      }
      return;
    }
    const identity = await getActiveIdentity(db);
    const appInstance = (await repo.getAppInstance(db)) ?? instance;
    if (!identity || !appInstance) return;

    // Migration / import used to call this while Discover was already on.
    // Native startDiscovery stops+restarts the engine (new TCP port), which
    // races migHello / helloAck against a stale peer endpoint. If already
    // present, only refresh heartbeats + flush — do not bounce the stack.
    if (lanPresenceActiveRef.current && lanTransport.isNativeAvailable()) {
      try {
        const myGroups = await repo.listGroupsForIdentity(db, identity.identityId);
        await pushIdentityAndGroupHeartbeats({
          db,
          identity,
          installationId: appInstance.installationId,
          groups: myGroups,
          discoveredPeers: discoveredPeersRef.current,
          contacts: contactsRef.current,
        });
        const flushed = await flushAllPending(
          discoveredPeersRef.current,
          identity.identityId
        );
        if (flushed > 0) bumpInbox();
      } catch {
        // best-effort refresh
      }
      return;
    }

    await lanTransport.startDiscovery({
      identityId: identity.identityId,
      publicKey: identity.publicKey,
      nickname: identity.nickname,
      installationId: appInstance.installationId,
      serviceType: '_qutiscytale._tcp.',
    });
    setDiscoveryActive(true);
    await republishLocalAnnouncements({
      db,
      senderIdentityId: identity.identityId,
    });
    await republishChatFileAnnouncements({
      db,
      senderIdentityId: identity.identityId,
    });
    setLanAvailable(lanTransport.isNativeAvailable());
    setDiscoveryStateFallback(setLanPresenceActive, true);
    const flushed = await flushAllPending(discoveredPeers, identity.identityId);
    if (flushed > 0) bumpInbox();

    // agent.14 §4.4: seed the group-hb batch right away (periodic effect refreshes it).
    try {
      const myGroups = await repo.listGroupsForIdentity(db, identity.identityId);
      await pushIdentityAndGroupHeartbeats({
        db,
        identity,
        installationId: appInstance.installationId,
        groups: myGroups,
        discoveredPeers,
        contacts: contactsRef.current,
      });
    } catch {
      // best-effort
    }
  }, [bumpInbox, db, discoveredPeers, flushAllPending, instance]);

  useEffect(() => {
    if (!ready) return;
    return bindChatFileProgressListener({ onUpdate: bumpInbox });
  }, [ready, bumpInbox]);

  // Persist LegendList-measured row heights into messages.layout_meta (merge w/ih).
  useEffect(() => {
    // Android Chat is rendered and measured by NativeChatThreadView. Keep this
    // RN/Expo-SQLite writer only for the non-Android list implementations.
    if (!ready || Platform.OS === 'android') return;
    const pending = new Map<string, ReturnType<typeof setTimeout>>();
    registerChatLayoutMetaPersister((messageId, patch) => {
      const prev = pending.get(messageId);
      if (prev) clearTimeout(prev);
      pending.set(
        messageId,
        setTimeout(() => {
          pending.delete(messageId);
          void repo.mergeMessageLayoutMeta(db, messageId, patch).catch(() => {
            // best-effort row geometry cache persistence
          });
        }, 400)
      );
    });
    return () => {
      registerChatLayoutMetaPersister(null);
      for (const t of pending.values()) clearTimeout(t);
      pending.clear();
    };
  }, [ready, db]);

  // Android schedules signed identity/group heartbeats in the native LAN module;
  // the native module owns start, foreground resume and periodic ticks. Other
  // platforms retain their existing heartbeat implementation here.
  useEffect(() => {
    if (Platform.OS === 'android') return;
    if (!ready || !lanPresenceActive) return;
    const tick = () => {
      if (AppState.currentState !== 'active') return;
      const identity = activeIdentityRef.current;
      const inst = instanceRef.current;
      if (!identity || !inst) return;
      void pushIdentityAndGroupHeartbeats({
        db,
        identity,
        installationId: inst.installationId,
        groups: groupsRef.current,
        discoveredPeers: discoveredPeersRef.current,
        contacts: contactsRef.current,
      });
    };
    tick();
    const appSub = AppState.addEventListener('change', (state) => {
      if (state === 'active') tick();
    });
    return () => appSub.remove();
  }, [ready, lanPresenceActive, db]);

  // agent.14 §6: periodic outbox flush (backoff-aware), not only on peer discover.
  useEffect(() => {
    // Android's ChatThread foreground scheduler owns durable file recovery,
    // pending LAN actions, and the delivery retry pass from native SQLite.
    if (Platform.OS === 'android') return;
    if (!ready || !lanPresenceActive) return;
    const tick = () => {
      const identity = activeIdentityRef.current ?? activeIdentity;
      const inst = instanceRef.current ?? instance;
      if (!identity || !inst) return;
      void flushAllPending(discoveredPeersRef.current, identity.identityId)
        .then((n) => {
          if (n > 0) bumpInbox();
        })
        .catch((e) => {
          console.warn('[outbox] flush tick failed', e);
        });
    };
    const id = setInterval(tick, 10_000);
    return () => clearInterval(id);
  }, [ready, lanPresenceActive, flushAllPending, bumpInbox, activeIdentity, instance]);

  // FEAT-02: expire stale incoming friend requests app-wide (not only while
  // Contacts is focused), so Accept/Reject disappears after the 10min TTL.
  useEffect(() => {
    if (!ready) return;
    if (Platform.OS === 'android') {
      const event = nativeChatThreadEvents!.addListener('onFriendRequestsExpired', ({ count }) => {
        if (count > 0) void refresh().catch(() => undefined);
      });
      void nativeChatThreadEvents!.setFriendRequestExpiryActive(true);
      return () => {
        event?.remove();
        void nativeChatThreadEvents!.setFriendRequestExpiryActive(false);
      };
    }
    const tick = () => {
      void (async () => {
        try {
          const { expireStaleIncomingFriendRequests } = await import(
            '@/services/friend-request-ttl'
          );
          const n = await expireStaleIncomingFriendRequests(db);
          if (n > 0) await refresh();
        } catch {
          // best-effort
        }
      })();
    };
    const id = setInterval(tick, 15_000);
    return () => clearInterval(id);
  }, [ready, db, refresh]);

  const stopLanPresence = useCallback(async () => {
    // Sync module flag immediately (before React effect) so Online checks
    // during the same tick cannot still see discoveryActive=true (BUG-41).
    setDiscoveryActive(false);
    await lanTransport.stopDiscovery();
    setDiscoveryStateFallback(setLanPresenceActive, false);
    discoveredPeersRef.current = [];
    setDiscoveredPeers([]);
  }, []);

  const value = useMemo<AppContextValue>(
    () => ({
      ready,
      instance,
      identities,
      identityCount,
      activeIdentity,
      contacts,
      groups,
      groupMembers,
      discoveredPeers,
      discoveredGroups,
      isForegroundCapable,
      lanAvailable,
      lanPresenceActive,
      inboxRevision,
      networkRevision,
      contactsBadgeCount,
      groupsBadgeCount,
      chatsUnreadCount,
      plazaUnreadCount,
      conversations,
      dismissNotice,
      nativeNoticeDismissed,
      refreshBadges: refreshActivity,
      refreshConversations,
      refresh,
      createNewIdentity,
      switchIdentity,
      completeMigrationTakeover,
      renameActiveIdentity,
      renameIdentityById,
      setAvatarById,
      setActiveAvatar,
      deleteIdentityById,
      startLanPresence,
      stopLanPresence,
    }),
    [
      ready,
      instance,
      identities,
      identityCount,
      activeIdentity,
      contacts,
      groups,
      groupMembers,
      discoveredPeers,
      discoveredGroups,
      isForegroundCapable,
      lanAvailable,
      lanPresenceActive,
      inboxRevision,
      networkRevision,
      contactsBadgeCount,
      groupsBadgeCount,
      chatsUnreadCount,
      plazaUnreadCount,
      conversations,
      dismissNotice,
      nativeNoticeDismissed,
      refreshActivity,
      refreshConversations,
      refresh,
      createNewIdentity,
      switchIdentity,
      completeMigrationTakeover,
      renameActiveIdentity,
      renameIdentityById,
      setAvatarById,
      setActiveAvatar,
      deleteIdentityById,
      startLanPresence,
      stopLanPresence,
    ]
  );

  if (!ready && startupError) {
    return (
      <View style={{ flex: 1, alignItems: 'center', justifyContent: 'center', padding: 24, gap: 16 }}>
        <Text>Unable to start the app.</Text>
        <Pressable accessibilityRole="button" onPress={() => {
          setStartupError(null);
          setStartupAttempt((attempt) => attempt + 1);
        }}>
          <Text>Retry</Text>
        </Pressable>
      </View>
    );
  }

  return (
    <ActivityNoticeContext.Provider value={activityNotices}>
      <AppContext.Provider value={value}>
        {children}
        <AppEntryController
          ready={ready}
          hasIdentity={!!activeIdentity}
          lanPresenceActive={lanPresenceActive}
          startLanPresence={startLanPresence}
        />
      </AppContext.Provider>
    </ActivityNoticeContext.Provider>
  );
}

export function useApp() {
  const ctx = use(AppContext);
  if (!ctx) {
    throw new Error('useApp must be used within AppProvider');
  }
  return ctx;
}

export function useActivityNotices() {
  const ctx = use(ActivityNoticeContext);
  if (ctx === null) throw new Error('useActivityNotices must be used within AppProvider');
  return ctx;
}
