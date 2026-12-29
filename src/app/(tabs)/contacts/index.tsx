import { AppAlert as Alert } from '@/components/app-alert';
import { requireNativeModule } from 'expo';
import {router, Stack, useFocusEffect, type Href } from 'expo-router';
import { useCallback, useEffect, useMemo, useState } from 'react';
import { FlatList, StyleSheet, Platform} from 'react-native';
import { useSQLiteContext } from 'expo-sqlite';
import { GestureHandlerRootView } from 'react-native-gesture-handler';

import { NativeDirectoryList } from 'chat-thread';
import { ActivityNoticeBanner } from '@/components/activity-notice-banner';
import { AppButton, EmptyState } from '@/components/ui';
import { PersonGroupRecordRow } from '@/components/person-group-record-row';
import { openProfile } from '@/utils/profile-transition';
import { ScanIcon } from '@/components/qr-icons';
import { SearchBar } from '@/components/search-bar';
import { useTheme } from '@/hooks/use-theme';
import { useActivityNotices, useApp } from '@/providers/app-provider';
import { isPeerOnline } from '@/services/channel-online';
import {
  dismissActivityNoticesByKindKey,
  type ActivityNotice,
} from '@/services/activity-notices';
import { acceptFriend, rejectFriend } from '@/services/messaging';
import {
  expireStaleIncomingFriendRequests,
  isIncomingFriendRequestExpired,
} from '@/services/friend-request-ttl';
import { createConversationId } from '@/utils/ids';
import { openP2pChat } from '@/utils/chat-open';

type NativeFriendNoticeActions = {
  updateFriendRelationshipFromProfileNative: (peerIdentityId: string, decision: 'accept' | 'reject') => Promise<boolean>;
};
const nativeFriendNoticeActions = Platform.OS === 'android'
  ? requireNativeModule<NativeFriendNoticeActions>('ChatThread')
  : null;

/** FEAT-02 TTL — shared constant in friend-request-ttl.ts */

export default function ContactsScreen() {
  const theme = useTheme();
  const db = useSQLiteContext();
  const {
    contacts,
    activeIdentity,
    instance,
    discoveredPeers,
    refresh,
    dismissNotice,
    nativeNoticeDismissed,
  } = useApp();
  const activityNotices = useActivityNotices();
  const [query, setQuery] = useState('');
  // Force Pending→Resend flip while staying on the screen.
  const [nowTick, setNowTick] = useState(() => Date.now());

  // Warm the profile route while this tab is visible, so its first record tap
  // doesn't pay for mounting the Expo JS-stack destination.
  useEffect(() => {
    if (Platform.OS !== 'android') router.prefetch('/(tabs)/contacts/peer-profile' as Href);
  }, []);

  useFocusEffect(
    useCallback(() => {
      void (async () => {
        await expireStaleIncomingFriendRequests(db);
        await refresh();
      })();
    }, [db, refresh])
  );

  useEffect(() => {
    const id = setInterval(() => {
      setNowTick(Date.now());
      // Android's foreground-scoped native expiry service owns the database
      // transaction and emits a refresh event; keep the DB fallback timer off.
      if (Platform.OS === 'android') return;
      // FEAT-02: expire incoming on the same cadence as Pending→Resend, so the
      // receiver does not keep Accept/Reject / banners after the request is void.
      void (async () => {
        const n = await expireStaleIncomingFriendRequests(db);
        if (n > 0) await refresh();
      })();
    }, 15_000);
    return () => clearInterval(id);
  }, [db, refresh]);

  const contactNotices = useMemo(
    () =>
      activityNotices.filter((n) => {
        if (n.tab !== 'contacts') return false;
        // FEAT-02: hide banners for expired incoming friend requests.
        if (n.kind === 'friend_incoming' && n.peerIdentityId) {
          const c = contacts.find((x) => x.identityId === n.peerIdentityId);
          if (c && isIncomingFriendRequestExpired(c, nowTick)) return false;
        }
        return true;
      }),
    [activityNotices, contacts, nowTick]
  );

  const filtered = useMemo(() => {
    const q = query.trim().toLowerCase();
    if (!q) return contacts;
    return contacts.filter((c) => {
      const hay = `${c.nickname} ${c.remark ?? ''} ${c.identityId} ${c.status}`.toLowerCase();
      return hay.includes(q);
    });
  }, [contacts, query]);

  async function onNoticePress(notice: ActivityNotice) {
    if (notice.kind === 'friend_accepted' && notice.peerIdentityId && activeIdentity) {
      await dismissNotice(notice.id);
      const conversationId = await createConversationId(
        activeIdentity.identityId,
        notice.peerIdentityId
      );
      await openP2pChat(db, conversationId, { from: 'contacts' });
      return;
    }
    // UI-21: banner must open Accept/Reject even when a prior friendship left a
    // stale accepted/discovered row (tap used to no-op — only friend_accepted handled).
    if (notice.kind === 'friend_incoming' && notice.peerIdentityId &&
      (Platform.OS === 'android' || (!!activeIdentity && !!instance))) {
      const peerId = notice.peerIdentityId;
      const contact = contacts.find((c) => c.identityId === peerId);
      const label = contact?.remark || contact?.nickname || notice.title || 'Friend request';
      if (Platform.OS !== 'android' && contact && contact.status !== 'incoming') {
        const { repo } = await import('@/db/repository');
        await repo.upsertContact(db, {
          ...contact,
          status: 'incoming',
          updatedAt: nowTick,
        });
        await refresh();
      }
      Alert.alert(label, 'Accept this friend request?', [
        { text: 'Cancel', style: 'cancel' },
        {
          text: 'Reject',
          style: 'destructive',
          onPress: () => { void applyFriendNoticeDecision(peerId, 'reject'); },
        },
        {
          text: 'Accept',
          onPress: () => { void applyFriendNoticeDecision(peerId, 'accept'); },
        },
      ]);
    }
  }

  async function applyFriendNoticeDecision(peerId: string, decision: 'accept' | 'reject') {
    try {
      if (Platform.OS === 'android') {
        const changed = await nativeFriendNoticeActions!.updateFriendRelationshipFromProfileNative(peerId, decision);
        if (!changed) throw new Error('This friend request is no longer available.');
      } else {
        if (!activeIdentity || !instance) throw new Error('Active identity unavailable');
        if (decision === 'accept') {
          await acceptFriend(db, {
            identityId: peerId,
            selfIdentityId: activeIdentity.identityId,
            selfPublicKey: activeIdentity.publicKey,
            selfEncPublicKey: activeIdentity.encPublicKey,
            selfNickname: activeIdentity.nickname,
            selfInstallationId: instance.installationId,
            discoveredPeers,
          });
        } else {
          await rejectFriend(db, {
            identityId: peerId,
            selfIdentityId: activeIdentity.identityId,
            selfInstallationId: instance.installationId,
            discoveredPeers,
          });
        }
        await dismissActivityNoticesByKindKey(db, 'friend_incoming', peerId);
      }
      await refresh();
    } catch (error) {
      Alert.alert('Could not update contact', error instanceof Error ? error.message : 'Unknown error');
    }
  }

  return (
    <GestureHandlerRootView style={styles.root}>
      <Stack.Screen
        options={{
          title: 'Contacts',
          headerShadowVisible: false,
          headerRight: Platform.OS === 'android' ? undefined : () => (
            <AppButton
              title="Scan"
              variant="ghost"
              style={{ minHeight: 36, paddingHorizontal: 8 }}
              onPress={() => router.push('/scan')}
              icon={<ScanIcon size={18} color={theme.text} />}
            />
          ),
        }}
      />
      {Platform.OS === 'android' ? (
        <Stack.Toolbar placement="right" tintColor={theme.tint}>
          <Stack.Toolbar.Button accessibilityLabel="Scan QR code" onPress={() => router.push('/scan')}>
            Scan
          </Stack.Toolbar.Button>
        </Stack.Toolbar>
      ) : null}
      <ActivityNoticeBanner
        notices={contactNotices}
        nativeTab="contacts"
        onPress={(n) => {
          void onNoticePress(n);
        }}
        onDismiss={(n) => {
          void dismissNotice(n.id);
        }}
        onDismissed={(snapshot) => { void nativeNoticeDismissed(snapshot); }}
      />
      {Platform.OS === 'android' ? <NativeDirectoryList mode="contacts" style={{ flex: 1 }}
        palette={JSON.stringify(theme)} sessionContext={JSON.stringify({ selfIdentityId: activeIdentity?.identityId ?? '',
          selfAvatarId: activeIdentity?.avatarId ?? 1,
        })} onRowAction={(event) => { if (!event.nativeEvent.nativeOpened) openProfile('peer', event.nativeEvent.id, undefined, 'contacts'); }} /> : <>
      <SearchBar
        value={query}
        onChangeText={setQuery}
        placeholder="Search contacts"
      />
      <FlatList
        data={filtered}
        keyExtractor={(item) => item.identityId}
        style={{ backgroundColor: theme.background, flex: 1 }}
        contentInsetAdjustmentBehavior="automatic"
        contentContainerStyle={filtered.length === 0 ? styles.empty : undefined}
        ListEmptyComponent={
          <EmptyState
            title={query.trim() ? 'No matches' : 'No contacts'}
            subtitle={
              query.trim()
                ? 'Try another name or identity id.'
              : 'Discover a peer or scan their identity QR, then open a contact to manage the relationship.'
            }
          />
        }
        renderItem={({ item }) => {
          const online = isPeerOnline(item.identityId, discoveredPeers, item.publicKey);
          const label = item.remark || item.nickname;
          const incomingExpired = isIncomingFriendRequestExpired(item, nowTick);
          const effectiveStatus =
            item.status === 'incoming' && incomingExpired ? 'discovered' : item.status;
          return (
            <PersonGroupRecordRow
              kind="person"
              title={label}
              typeLabel={effectiveStatus === 'accepted' ? 'Contact' : `Friend · ${effectiveStatus}`}
              presence={online ? 'Online' : 'Offline'}
              onPress={() => openProfile('peer', item.identityId, undefined, 'contacts')}
            />
          );
        }}
      />
      </>}
    </GestureHandlerRootView>
  );
}

const styles = StyleSheet.create({
  root: { flex: 1 },
  empty: { flexGrow: 1, justifyContent: 'center' },
});
