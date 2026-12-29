import { AppAlert as Alert } from '@/components/app-alert';
import {router, Stack } from 'expo-router';
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { FlatList, Platform, StyleSheet, Text, View} from 'react-native';
import { NativeDirectoryList } from 'chat-thread';
import { InteractionPressable as Pressable } from '@/components/interaction-pressable';
import Svg, { Circle, Path, Rect } from 'react-native-svg';

import { BssidSegmentControl, DiscoverRadarPad, useDiscoverTopBudget } from '@/components/discover-radar-card';
import { PersonGroupRecordRow } from '@/components/person-group-record-row';
import type { PlazaEntryListItem } from '@/components/plaza-entries';
import { AppButton, EmptyState } from '@/components/ui';
import { Spacing } from '@/constants/theme';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { isPeerOnline } from '@/services/channel-online';
import { usePlazas } from '@/providers/plaza-provider';
import { loadAutoDiscoverPref, saveAutoDiscoverPref } from '@/services/app-entry-prefs';
import {
  disableFindMoreWithBssid,
  enableFindMoreWithBssidFlow,
  loadFindMoreWithBssidPref,
  getBssidLocationState,
} from '@/services/find-more-bssid';
import { lanTransport } from '@/services/lan-transport';
import type { DiscoveredGroup, DiscoveredPeer } from '@/types/models';
import type { PlazaInfo } from '@/services/plaza-protocol';
import { openProfile } from '@/utils/profile-transition';
import { formatPlazaName } from '@/utils/plaza-name';

type DiscoverPeerRow = DiscoveredPeer & { kind: 'peer'; isSelf?: boolean };
type DiscoverGroupRow = DiscoveredGroup & { kind: 'group'; isOwn?: boolean };
type DiscoverPlazaRow = PlazaEntryListItem & { kind: 'plaza'; info?: PlazaInfo };
type DiscoverRow = DiscoverPeerRow | DiscoverGroupRow | DiscoverPlazaRow;
type DiscoverFilter = 'all' | 'person' | 'bound' | 'unbound' | 'market';

function DiscoverFilterIcon({ filter, color }: { filter: DiscoverFilter; color: string }) {
  if (filter === 'all') return <Svg width={22} height={22} viewBox="0 0 24 24" fill="none" stroke={color} strokeWidth={1.8}>
    <Rect x={3} y={3} width={7} height={7} rx={1.5} /><Rect x={14} y={3} width={7} height={7} rx={1.5} />
    <Rect x={3} y={14} width={7} height={7} rx={1.5} /><Rect x={14} y={14} width={7} height={7} rx={1.5} />
  </Svg>;
  if (filter === 'person') return <Svg width={22} height={22} viewBox="0 0 24 24" fill="none" stroke={color} strokeWidth={1.8} strokeLinecap="round" strokeLinejoin="round">
    <Circle cx={12} cy={7.5} r={3.5} /><Path d="M5 21v-2a7 7 0 0 1 14 0v2z" />
  </Svg>;
  if (filter === 'bound') return <Svg width={22} height={22} viewBox="0 0 24 24" fill="none" stroke={color} strokeWidth={1.55} strokeLinecap="round" strokeLinejoin="round">
    <Circle cx={12} cy={12} r={10.2} /><Circle cx={12} cy={8.2} r={2.2} fill={color} stroke="none" />
    <Circle cx={7.5} cy={9.5} r={1.6} fill={color} stroke="none" /><Circle cx={16.5} cy={9.5} r={1.6} fill={color} stroke="none" />
    <Path d="M7.5 17.5v-.6a4.5 4.5 0 0 1 9 0v.6M3.8 17v-.5a2.8 2.8 0 0 1 3.1-2.8M17.1 13.7a2.8 2.8 0 0 1 3.1 2.8v.5" />
  </Svg>;
  if (filter === 'unbound') return <Svg width={22} height={22} viewBox="0 0 24 24" fill="none" stroke={color} strokeWidth={1.8} strokeLinecap="round" strokeLinejoin="round">
    <Circle cx={12} cy={6.5} r={2.7} /><Circle cx={5.5} cy={9.5} r={2} /><Circle cx={18.5} cy={9.5} r={2} />
    <Path d="M6.5 19v-.8a5.5 5.5 0 0 1 11 0v.8M1.5 18.5v-.7a3 3 0 0 1 3.5-3M19 14.8a3 3 0 0 1 3.5 3v.7" />
  </Svg>;
  return <Svg width={22} height={22} viewBox="0 0 24 24" fill="none" stroke={color} strokeWidth={1.7} strokeLinecap="round" strokeLinejoin="round">
    <Circle cx={12} cy={12} r={9.5} /><Path d="M2.8 9h18.4M2.8 15h18.4M12 2.5c2.3 2.6 3.5 5.8 3.5 9.5s-1.2 6.9-3.5 9.5c-2.3-2.6-3.5-5.8-3.5-9.5S9.7 5.1 12 2.5z" />
  </Svg>;
}

const DISCOVER_FILTERS: { id: DiscoverFilter; label: string }[] = [
  { id: 'all', label: 'All' }, { id: 'person', label: 'People' },
  { id: 'bound', label: 'Bound groups' }, { id: 'unbound', label: 'Unbound groups' },
  { id: 'market', label: 'Market' },
];

export default function DiscoverScreen() {
  const theme = useTheme();
  const plazaState = usePlazas();
  const { topMax, padSize } = useDiscoverTopBudget();
  const {
    discoveredPeers,
    discoveredGroups,
    contacts,
    groups,
    activeIdentity,
    instance,
    lanAvailable,
    lanPresenceActive,
    startLanPresence,
    stopLanPresence,
    inboxRevision,
  } = useApp();
  const [scanning, setScanning] = useState(lanPresenceActive);
  const [listFilter, setListFilter] = useState<DiscoverFilter>('all'); // iOS legacy list only; Android filters natively.
  const listScrollOffset = useRef(0);
  const listViewportHeight = useRef(0);
  const [filterContentMinHeight, setFilterContentMinHeight] = useState(0);
  /** Which transition is in flight — do not derive label from `scanning` (lan sync races). */
  const [scanBusy, setScanBusy] = useState<'start' | 'stop' | null>(null);
  const [note, setNote] = useState<string | null>(null);
  const [findMoreOn, setFindMoreOn] = useState(false);
  const [locationGranted, setLocationGranted] = useState(false);
  const [bssidBusy, setBssidBusy] = useState(false);
  const scanInFlight = useRef(false);
  const bssidInFlight = useRef(false);
  const [wifiName, setWifiName] = useState<string | null>(null);
  const [bssidShort, setBssidShort] = useState<string | null>(null);
  const [localEndpoint, setLocalEndpoint] = useState<{ host: string; port: number } | null>(
    null
  );

  const bssidReady = findMoreOn && locationGranted;
  const plazaRows = useMemo<DiscoverRow[]>(() => {
    const own = new Map(plazaState.plazas.map((p) => [p.plazaId, p]));
    return [
      ...plazaState.discovered.filter((p) => !own.get(p.plazaId)?.joined).map((p) => ({
        kind: 'plaza' as const, plazaId: p.plazaId, name: p.name, own: own.get(p.plazaId),
        last: own.get(p.plazaId)?.latestMessage ?? undefined, info: p,
      })),
      ...plazaState.plazas.filter((p) => p.joined).map((p) => ({
        kind: 'plaza' as const, plazaId: p.plazaId, name: p.name, own: p,
        last: p.latestMessage ?? undefined,
      })),
    ];
  }, [plazaState.discovered, plazaState.plazas]);

  const refreshLocationState = useCallback(async () => {
    const pref = await loadFindMoreWithBssidPref();
    const perm = await getBssidLocationState();
    setFindMoreOn(pref);
    setLocationGranted(perm.granted);
  }, []);

  const refreshWifiInfo = useCallback(async () => {
    const [ssid, bssid] = await Promise.all([
      lanTransport.getWifiSsid(),
      lanTransport.getWifiBssid(),
    ]);
    setWifiName(ssid?.trim() || null);
    if (bssid) {
      // Prefix: first 3 octets, e.g. a1:b2:c3:d4:e5:f6 → a1:b2:c3
      const parts = bssid.toLowerCase().split(':').filter(Boolean);
      setBssidShort(parts.length >= 3 ? `${parts.slice(0, 3).join(':')}…` : bssid);
    } else {
      setBssidShort(null);
    }
  }, []);

  useEffect(() => {
    setScanning(lanPresenceActive);
  }, [lanPresenceActive]);

  useEffect(() => {
    if (!scanning) {
      setLocalEndpoint(null);
      return;
    }
    let cancelled = false;
    const refreshEndpoint = async () => {
      try {
        const ep = await lanTransport.getLocalEndpoint();
        if (cancelled) return;
        if (ep?.host && ep.port > 0) {
          setLocalEndpoint({ host: ep.host, port: ep.port });
        } else if (instance?.currentIp) {
          setLocalEndpoint({ host: instance.currentIp, port: 0 });
        }
      } catch {
        // best-effort
      }
    };
    void refreshEndpoint();
    const id = setInterval(() => void refreshEndpoint(), 5_000);
    return () => {
      cancelled = true;
      clearInterval(id);
    };
  }, [scanning, instance?.currentIp]);

  /**
   * When Discover is on we mirror what we advertise: ourselves + groups we
   * belong to, plus remote peers/groups. (UDP often will not loop our own
   * packets back; native also used to drop self hb — so we synthesize locally.)
   */
  const discoverRows = useMemo((): DiscoverRow[] => {
    if (Platform.OS === 'android' || !scanning) return [];

    const peerRows: DiscoverPeerRow[] = [];
    const selfId = activeIdentity?.identityId;
    if (activeIdentity && instance) {
      const host =
        localEndpoint?.host ||
        instance.currentIp ||
        discoveredPeers.find((p) => p.identityId === selfId)?.host ||
        '';
      const port =
        (localEndpoint?.port && localEndpoint.port > 0
          ? localEndpoint.port
          : discoveredPeers.find((p) => p.identityId === selfId)?.port) || 0;
      peerRows.push({
        kind: 'peer',
        isSelf: true,
        identityId: activeIdentity.identityId,
        publicKey: activeIdentity.publicKey,
        nickname: activeIdentity.nickname,
        installationId: instance.installationId,
        host: host || 'local',
        port,
        capabilities: ['msg', 'ack'],
        discoveredAt: Date.now(),
      });
    }
    for (const p of discoveredPeers) {
      if (selfId && p.identityId === selfId) continue;
      peerRows.push({ kind: 'peer', ...p });
    }

    const ownIds = new Set(groups.map((g) => g.groupId));
    const host =
      localEndpoint?.host || instance?.currentIp || 'local';
    const port = localEndpoint?.port && localEndpoint.port > 0 ? localEndpoint.port : 0;
    const groupRows: DiscoverGroupRow[] = groups.map((g) => ({
      kind: 'group',
      isOwn: true,
      groupId: g.groupId,
      groupName: g.groupName,
      groupType: g.groupType,
      groupEpoch: g.groupEpoch,
      host,
      port,
      hostIdentityId: selfId,
      announcers: selfId && host && port > 0 ? [{ identityId: selfId, host, port }] : [],
      discoveredAt: Date.now(),
    }));
    for (const g of discoveredGroups) {
      if (ownIds.has(g.groupId)) continue;
      const announcerLive =
        (g.hostIdentityId &&
          discoveredPeers.some((p) => p.identityId === g.hostIdentityId)) ||
        (g.announcers ?? []).some((a) =>
          discoveredPeers.some((p) => p.identityId === a.identityId)
        );
      if (!announcerLive) continue;
      groupRows.push({ kind: 'group', ...g });
    }

    return [...peerRows, ...groupRows];
  }, [
    scanning,
    activeIdentity,
    instance,
    localEndpoint,
    discoveredPeers,
    discoveredGroups,
    groups,
  ]);
  const listRows = useMemo(() => {
    const allRows = [...discoverRows, ...plazaRows];
    if (listFilter === 'all') return allRows;
    if (listFilter === 'market') return plazaRows;
    if (listFilter === 'person') return discoverRows.filter((row) => row.kind === 'peer');
    if (listFilter === 'bound') return discoverRows.filter((row) => row.kind === 'group' && row.groupType === 'lan_bound');
    return discoverRows.filter((row) => row.kind === 'group' && row.groupType !== 'lan_bound');
  }, [discoverRows, listFilter, plazaRows]);
  const filterCounts = useMemo<Record<DiscoverFilter, number>>(() => ({
    all: discoverRows.length + plazaRows.length,
    person: discoverRows.filter((row) => row.kind === 'peer').length,
    bound: discoverRows.filter((row) => row.kind === 'group' && row.groupType === 'lan_bound').length,
    unbound: discoverRows.filter((row) => row.kind === 'group' && row.groupType !== 'lan_bound').length,
    market: plazaRows.length,
  }), [discoverRows, plazaRows]);

  useEffect(() => {
    void refreshLocationState().catch(() => setNote('Could not load discovery preferences.'));
  }, [refreshLocationState, inboxRevision]);

  useEffect(() => {
    void refreshWifiInfo();
    const id = setInterval(() => void refreshWifiInfo(), 8_000);
    return () => clearInterval(id);
  }, [refreshWifiInfo, bssidReady, scanning]);

  async function toggleScan() {
    if (scanInFlight.current) return;
    scanInFlight.current = true;
    setNote(null);
    const stopping = scanning;
    // Flip UI to the final state immediately — no Starting… / Stopping… flash.
    setScanBusy(stopping ? 'stop' : 'start');
    setScanning(!stopping);
    try {
      if (stopping) {
        await stopLanPresence();
      } else {
        await startLanPresence();
        if (!lanTransport.isNativeAvailable()) {
          setNote('Native LAN not linked — use a custom Android build.');
        }
      }
    } catch {
      setScanning(stopping);
      setNote(stopping ? 'Could not stop discovery' : 'Could not start discovery');
    } finally {
      scanInFlight.current = false;
      setScanBusy(null);
    }
  }

  async function setBssid(enabled: boolean) {
    if (bssidInFlight.current) return;
    // The switch controls the persisted preference, not whether location
    // permission currently makes BSSID data available.
    if (enabled === findMoreOn) return;
    bssidInFlight.current = true;
    setBssidBusy(true);
    setNote(null);
    try {
      if (!enabled) {
        const confirmed = await new Promise<boolean>((resolve) => {
          Alert.alert(
            'Turn off BSSID?',
            'You will stay in the gateway-only cohort and may not see peers who keep BSSID on.',
            [
              { text: 'Cancel', style: 'cancel', onPress: () => resolve(false) },
              {
                text: 'Turn off',
                style: 'destructive',
                onPress: () => resolve(true),
              },
            ]
          );
        });
        if (confirmed) {
          await disableFindMoreWithBssid();
          await refreshLocationState();
          await refreshWifiInfo();
        }
      } else {
        const result = await enableFindMoreWithBssidFlow();
        await refreshLocationState();
        await refreshWifiInfo();
        if (!result.enabled) setNote(result.note);
      }
    } catch {
      setNote('Could not update BSSID discovery. Try again.');
    } finally {
      bssidInFlight.current = false;
      setBssidBusy(false);
    }
  }

  async function maybePromptAutoDiscover() {
    const auto = await loadAutoDiscoverPref();
    if (auto) return;
    Alert.alert('Auto discovery', 'Start discovery automatically on cold start?', [
      { text: 'Not now', style: 'cancel' },
      {
        text: 'Enable',
        onPress: () => {
          void saveAutoDiscoverPref(true);
        },
      },
    ]);
  }

  return (
    <>
      <Stack.Screen
        options={{
          title: 'Discover',
          headerShadowVisible: false,
        }}
      />
      <View style={[styles.screen, { backgroundColor: theme.background }]}>
        {Platform.OS === 'android' ? (
          <View style={{ flex: 1 }}>
            <NativeDirectoryList mode="discover" style={{ flex: 1 }} palette={JSON.stringify(theme)}
              sessionContext={JSON.stringify({ selfIdentityId: activeIdentity?.identityId ?? '', scanning, bssidOn: findMoreOn, bssidBusy, plazaOn: plazaState.enabled, plazaOnline: plazaState.online, scanBusy: !!scanBusy, wifiName: wifiName ?? '', bssidShort: bssidShort ?? '', note: note ?? plazaState.error ?? (!lanAvailable ? 'Native LAN: not linked' : '') })}
              onControlAction={({ nativeEvent }) => {
                if (nativeEvent.action === 'bssid') void setBssid(!!nativeEvent.enabled);
                else if (nativeEvent.action === 'plaza') plazaState.setEnabled(!!nativeEvent.enabled);
                else if (nativeEvent.action === 'scan' && !scanBusy) void (async () => { const wasOff = !scanning; await toggleScan(); if (wasOff) await maybePromptAutoDiscover(); })();
              }}
              onRowAction={(event) => {
                const { id, kind, nativeOpened } = event.nativeEvent;
                if (nativeOpened) return;
                if (kind === 'peer' && id === activeIdentity?.identityId) router.push('/(tabs)/me');
                else if (kind === 'peer' || kind === 'group') openProfile(kind, id, undefined, 'discover');
                else { const plaza = plazaRows.find((item) => item.kind === 'plaza' && item.plazaId === id); if (plaza?.kind === 'plaza') router.push({ pathname: '/plaza-info', params: { plazaId: id, name: plaza.name, source: 'discover' } }); }
              }} />
          </View>
        ) : (        <FlatList
          style={styles.list}
          contentContainerStyle={[styles.listContent, { minHeight: filterContentMinHeight }]}
          onLayout={({ nativeEvent }) => {
            listViewportHeight.current = nativeEvent.layout.height;
          }}
          onScroll={({ nativeEvent }) => {
            listScrollOffset.current = Math.max(0, nativeEvent.contentOffset.y);
          }}
          scrollEventThrottle={16}
          contentInsetAdjustmentBehavior="automatic"
          removeClippedSubviews={false}
          data={listRows}
          keyExtractor={(item) =>
            item.kind === 'peer' ? `peer:${item.identityId}` : item.kind === 'group' ? `group:${item.groupId}` : `plaza:${item.plazaId}`
          }
          ListHeaderComponent={
            <>
            <View style={[styles.header, { maxHeight: topMax }]}>
              <DiscoverRadarPad
                active={scanning}
                bssidOn={findMoreOn}
                wifiName={wifiName}
                bssidShort={bssidShort}
                size={padSize}
              />
              <View style={styles.controls}>
                <View style={styles.toggleRow}>
                  <BssidSegmentControl
                    on={findMoreOn}
                    busy={bssidBusy}
                    onSet={(enabled) => void setBssid(enabled)}
                  />
                  <BssidSegmentControl
                    label="PLAZA"
                    accessibilityLabel="Plaza UDP"
                    on={plazaState.enabled}
                    busy={false}
                    onSet={(enabled) => plazaState.setEnabled(enabled)}
                  />
                </View>
                {plazaState.error ? <Text style={{ color: theme.danger, paddingHorizontal: Spacing.three }}>{plazaState.error}</Text> : null}
                <AppButton
                  title={scanning ? 'Discovery Running' : 'Discovery Stop'}
                  variant={scanning ? 'success' : 'muted'}
                  quietPress
                  onPress={() => {
                    if (scanBusy) return;
                    void (async () => {
                      const wasOff = !scanning;
                      await toggleScan();
                      if (wasOff) await maybePromptAutoDiscover();
                    })();
                  }}
                />
              </View>
              {note ? <Text style={{ color: theme.textSecondary }}>{note}</Text> : null}
              {!lanAvailable ? (
                <Text style={{ color: theme.textSecondary }}>Native LAN: not linked</Text>
              ) : null}
            </View>
            <View style={styles.listSummary} accessibilityLiveRegion="polite">
              <Text style={[styles.listSummaryText, { color: theme.textSecondary }]}>
                {filterCounts[listFilter]} found · {DISCOVER_FILTERS.find(({ id }) => id === listFilter)?.label ?? 'All'}
              </Text>
            </View>
            <View style={[styles.listTabs, { backgroundColor: theme.background }]}>
              {DISCOVER_FILTERS.map(({ id, label }) => {
                const selected = listFilter === id;
                return (
                  <Pressable
                    key={id}
                    accessibilityRole="tab"
                    accessibilityState={{ selected }}
                    accessibilityLabel={`${label}, ${filterCounts[id]} found`}
                    testID={`discover-filter-${id}`}
                    android_ripple={{ color: 'transparent' }}
                    onPress={() => {
                      // Filtering can reduce content below the current scroll
                      // offset. Reserve that scroll range in this same render
                      // so native scrolling never clamps the filter bar upward.
                      setFilterContentMinHeight(Math.ceil(listScrollOffset.current + listViewportHeight.current));
                      console.info('[DiscoveryFilter] press', id, 'offset', listScrollOffset.current);
                      setListFilter(id);
                    }}
                    style={styles.listTabButton}>
                    <DiscoverFilterIcon filter={id} color={selected ? theme.text : theme.textSecondary} />
                    <Text style={[styles.listTabCount, { color: selected ? theme.text : theme.textSecondary }, selected && styles.listTabCountSelected]}>
                      {label}
                    </Text>
                  </Pressable>
                );
              })}
            </View>
            </>
          }
          ListEmptyComponent={
            <View style={[styles.listEmptyPanel, { borderColor: theme.border, backgroundColor: theme.backgroundElement }]}>
              {listFilter === 'market' ? (
                <EmptyState title="No plazas nearby" subtitle="Create one from Groups → +, or wait for an announcement on this Room." />
              ) : scanning ? (
                <EmptyState
                  title="Nothing discovered yet"
                  subtitle="Stay in the foreground on the same Wi‑Fi."
                />
              ) : (
                <EmptyState
                  title="Discovery is off"
                  subtitle="Start discovery to see yourself, your groups, and nearby peers."
                />
              )}
            </View>
          }
          renderItem={({ item }) => {
            if (item.kind === 'plaza') {
              return <PersonGroupRecordRow kind="plaza" title={formatPlazaName(item.name)} typeLabel="Public plaza"
                presence={plazaState.online ? 'Online' : 'Offline'}
                onPress={() => router.push({ pathname: '/plaza-info', params: { plazaId: item.plazaId, name: item.name, source: 'discover' } })} />;
            }
            if (item.kind === 'peer') {
              if (item.isSelf) {
                return <PersonGroupRecordRow kind="person" title={item.nickname} typeLabel="Your profile"
                  avatarId={activeIdentity?.avatarId} presence="You" onPress={() => router.push('/(tabs)/me')} />;
              }
              const contact = contacts.find((c) => c.identityId === item.identityId);
              const online = lanPresenceActive && !!contact && contact.status === 'accepted'
                ? isPeerOnline(item.identityId, discoveredPeers, contact.publicKey)
                : lanPresenceActive && discoveredPeers.some((peer) => peer.identityId === item.identityId);
              return <PersonGroupRecordRow kind="person" title={item.nickname}
                typeLabel={contact?.status === 'accepted' ? 'Contact' : `Nearby · ${contact?.status ?? 'new'}`}
                presence={online ? 'Online' : 'Offline'}
                onPress={() => openProfile('peer', item.identityId, undefined, 'discover')} />;
            }

            return <PersonGroupRecordRow kind="group" title={item.groupName}
              typeLabel={item.groupType === 'lan_bound' ? 'Bound group' : 'Unbound group'}
              presence={item.isOwn || groups.some((group) => group.groupId === item.groupId) ? 'Open' : 'Offline'}
              onPress={() => openProfile('group', item.groupId, undefined, 'discover')} />;
          }}
        />)}

      </View>
    </>
  );
}

const styles = StyleSheet.create({
  screen: {
    flex: 1,
  },
  list: {
    flex: 1,
    backgroundColor: 'rgba(0,0,0,0)',
  },
  listContent: {
    flexGrow: 1,
    backgroundColor: 'rgba(0,0,0,0)',
  },
  header: {
    paddingHorizontal: Spacing.three,
    paddingTop: Spacing.two,
    paddingBottom: Spacing.two,
    gap: 0,
    overflow: 'visible',
  },
  controls: {
    gap: 6,
    marginTop: -28,
    zIndex: 3,
  },
  toggleRow: {
    flexDirection: 'row',
    justifyContent: 'space-around',
    alignItems: 'center',
    flexWrap: 'wrap',
    columnGap: 12,
  },
  listTabs: {
    marginHorizontal: Spacing.three,
    marginTop: Spacing.one,
    marginBottom: Spacing.two,
    padding: 4,
    flexDirection: 'row',
    gap: 0,
    minHeight: 52,
    overflow: 'hidden',
  },
  listSummary: {
    marginHorizontal: Spacing.three,
    marginTop: Spacing.one,
    marginBottom: 4,
    alignItems: 'flex-end',
  },
  listSummaryText: {
    fontSize: 12,
    lineHeight: 16,
    fontWeight: '600',
    fontVariant: ['tabular-nums'],
  },
  listTabButton: {
    flex: 1,
    minHeight: 52,
    borderRadius: 9,
    alignItems: 'center',
    justifyContent: 'center',
    gap: 1,
  },
  listTabCount: {
    fontSize: 10,
    lineHeight: 12,
    fontVariant: ['tabular-nums'],
  },
  listTabCountSelected: {
    fontWeight: '700',
  },
  compactMarkerRow: {
    minHeight: 18,
    flexDirection: 'row',
    alignItems: 'center',
    gap: 5,
  },
  compactMarkerLabel: {
    fontSize: 12,
    lineHeight: 16,
  },
  listPanelRow: {
    marginHorizontal: Spacing.three,
    marginBottom: Spacing.one,
    borderLeftWidth: StyleSheet.hairlineWidth,
    borderRightWidth: StyleSheet.hairlineWidth,
  },
  listPanelRowLast: {
    borderBottomWidth: StyleSheet.hairlineWidth,
    borderBottomLeftRadius: 14,
    borderBottomRightRadius: 14,
    overflow: 'hidden',
  },
  listEmptyPanel: {
    marginHorizontal: Spacing.three,
    borderWidth: StyleSheet.hairlineWidth,
    borderTopWidth: 0,
    borderBottomLeftRadius: 14,
    borderBottomRightRadius: 14,
    overflow: 'hidden',
  },
});
