import { AppAlert as Alert } from '@/components/app-alert';
import {Stack, router, useLocalSearchParams } from 'expo-router';
import { useEffect, useMemo, useState } from 'react';
import { Platform, StyleSheet, Text, View} from 'react-native';
import { useSQLiteContext } from 'expo-sqlite';

import { AppButton } from '@/components/ui';
import { Spacing } from '@/constants/theme';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { requestGroupJoin } from '@/services/groups';
import { lanTransport } from '@/services/lan-transport';
import type { GroupDiscoverPayload } from '@/types/models';
import { openGroupChat } from '@/utils/chat-open';
import { NativeGroupInvite } from 'chat-thread';

export default function InviteOpenScreen() {
  if (Platform.OS === 'android') return <AndroidGroupInviteScreen />;
  return <InviteOpenScreenRn />;
}

function AndroidGroupInviteScreen() {
  const theme = useTheme();
  const db = useSQLiteContext();
  const { payload: raw } = useLocalSearchParams<{ payload?: string }>();
  const { activeIdentity, discoveredPeers, contacts, lanPresenceActive, refresh, groups } = useApp();
  let payloadJson = '';
  try { payloadJson = raw ? decodeURIComponent(raw) : ''; } catch { payloadJson = ''; }
  return <>
    <Stack.Screen options={{ title: 'Group invite', presentation: 'modal' }} />
    <NativeGroupInvite style={{ flex: 1 }} model={JSON.stringify({ payloadJson, palette: theme })}
      onAction={({ nativeEvent }) => {
        if (nativeEvent.action === 'join-complete') {
          void refresh().catch(() => undefined).finally(() => router.replace('/(tabs)/discover'));
        } else if (nativeEvent.action === 'open' && nativeEvent.groupId && activeIdentity) {
          openGroupChat(db, nativeEvent.groupId, {
            group: groups.find((item) => item.groupId === nativeEvent.groupId),
            selfId: activeIdentity.identityId,
            lanPresenceActive,
            discoveredPeers,
            contacts,
          }, 'groups', true);
        }
      }} />
  </>;
}

function InviteOpenScreenRn() {
  const theme = useTheme();
  const db = useSQLiteContext();
  const { payload: raw } = useLocalSearchParams<{ payload?: string }>();
  const {
    activeIdentity,
    instance,
    discoveredPeers,
    contacts,
    lanAvailable,
    lanPresenceActive,
    startLanPresence,
    refresh,
    groups,
  } = useApp();
  const [busy, setBusy] = useState(false);
  const [nowTick, setNowTick] = useState(() => Date.now());

  useEffect(() => {
    const timer = setInterval(() => setNowTick(Date.now()), 15_000);
    return () => clearInterval(timer);
  }, []);

  const fallbackInvite = useMemo((): GroupDiscoverPayload | null => {
    if (!raw) return null;
    try {
      const parsed = JSON.parse(decodeURIComponent(raw)) as GroupDiscoverPayload;
      if (
        parsed?.kind !== 'group_discover' ||
        !/^[a-f0-9]{32}$/i.test(parsed.groupId) ||
        !/^[a-f0-9]{32}$/i.test(parsed.hostIdentityId) ||
        !Number.isFinite(parsed.expiredAt) ||
        parsed.expiredAt <= nowTick ||
        !parsed.groupName?.trim() ||
        !Number.isInteger(parsed.groupEpoch) || parsed.groupEpoch < 1 ||
        !['lan_bound', 'lan_unbound'].includes(parsed.groupType)
      ) return null;
      return parsed;
    } catch {
      return null;
    }
  }, [nowTick, raw]);

  const invite = fallbackInvite;
  const alreadyMember = Boolean(invite && groups.some((g) => g.groupId === invite.groupId));

  async function onRequestJoin() {
    if (!invite || !activeIdentity || !instance) return;
    if (alreadyMember) {
      if (!activeIdentity) return;
      openGroupChat(db, invite.groupId, {
        group: groups.find((item) => item.groupId === invite.groupId),
        selfId: activeIdentity.identityId,
        lanPresenceActive,
        discoveredPeers,
        contacts,
      }, 'groups', true);
      return;
    }
    setBusy(true);
    try {
      if (invite.expiredAt <= Date.now()) throw new Error('This invite has expired.');
      // Android's native QR/deep-link join operation now starts or reconciles
      // the active-owner discovery session before resolving endpoints/sending.
      if (lanAvailable && !lanPresenceActive) {
        await startLanPresence();
      }
      {
        const live = discoveredPeers.find((p) => p.identityId === invite.hostIdentityId);
        const host =
          (invite.host && invite.host !== '0.0.0.0' ? invite.host : undefined) ||
          (live?.host && live.host !== '0.0.0.0' ? live.host : undefined);
        const port =
          (typeof invite.port === 'number' && invite.port > 0 ? invite.port : undefined) ||
          (live && live.port > 0 ? live.port : undefined);
        if (!host || !port) {
          throw new Error(
            'Host offline or endpoint unknown — keep Discover on and ensure the inviter is online.'
          );
        }
        try {
          const { clearRelationStub } = await import('@/services/relation-stubs');
          await clearRelationStub({
            db,
            selfIdentityId: activeIdentity.identityId,
            peerOrGroupId: invite.groupId,
            relationType: 'group',
          });
        } catch {
          // best-effort
        }
        if (!lanTransport.canSendSystemMessageNative()) {
          try {
            await lanTransport.connectPeer(invite.hostIdentityId, host, port);
          } catch {
            // best-effort
          }
        }
        await requestGroupJoin({
          db,
          selfIdentityId: activeIdentity.identityId,
          selfInstallationId: instance.installationId,
          selfPublicKey: activeIdentity.publicKey,
          selfEncPublicKey: activeIdentity.encPublicKey,
          selfNickname: activeIdentity.nickname,
          memberIdentityId: invite.hostIdentityId,
          groupId: invite.groupId,
          host,
          port,
          discoveredPeers,
        });
      }
      await refresh();
      Alert.alert('Request sent', 'Wait for a member to Approve your join.');
      router.replace('/(tabs)/discover');
    } catch (e) {
      Alert.alert('Could not request join', e instanceof Error ? e.message : 'Unknown error');
    } finally {
      setBusy(false);
    }
  }

  return (
    <View style={[styles.wrap, { backgroundColor: theme.background }]}>
      <Stack.Screen options={{ title: 'Group invite', presentation: 'modal' }} />
      {!invite ? (
        <Text style={{ color: theme.textSecondary }}>Invalid invite link.</Text>
      ) : (
        <>
          <Text style={[styles.title, { color: theme.text }]}>{invite.groupName}</Text>
          <Text style={[styles.body, { color: theme.textSecondary }]}>
            {alreadyMember
              ? 'You are already a member of this group.'
              : 'This is a discovery invite. Requesting join still needs Approve from a member.'}
          </Text>
          <AppButton
            title={alreadyMember ? 'Open group' : busy ? 'Sending…' : 'Request join'}
            disabled={busy}
            onPress={() => void onRequestJoin()}
          />
        </>
      )}
    </View>
  );
}

const styles = StyleSheet.create({
  wrap: {
    flex: 1,
    padding: Spacing.three,
    gap: Spacing.three,
  },
  title: { fontSize: 22, fontWeight: '700' },
  body: { fontSize: 14, lineHeight: 20 },
});
