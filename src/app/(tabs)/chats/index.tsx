import { AppAlert as Alert } from '@/components/app-alert';
import {router, Stack, useFocusEffect } from 'expo-router';
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { ActivityIndicator, FlatList, Keyboard, StyleSheet, Text, View} from 'react-native';
import { GestureHandlerRootView } from 'react-native-gesture-handler';
import { useSQLiteContext } from 'expo-sqlite';
import { GroupConversationRow, P2pConversationRow } from '@/components/chat-conversation-row';
import { PlazaEntries } from '@/components/plaza-entries';
import { usePlazas } from '@/providers/plaza-provider';
import { SearchBar } from '@/components/search-bar';
import { ListRow } from '@/components/list-row';
import { EmptyState, StatusPill } from '@/components/ui';
import { Spacing } from '@/constants/theme';
import { repo } from '@/db/repository';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { isGroupChannelOnline, isPeerOnline } from '@/services/channel-online';
import { sendFriendRequest } from '@/services/messaging';
import type { Conversation, Message } from '@/types/models';
import {
  chatCacheKeyForConversation,
  chatCacheKeyForGroup,
  clearChatSessionSnapshot,
} from '@/utils/chat-session-cache';
import { cancelWarmVisibleChatSessions, scheduleWarmVisibleChatSessions, type ChatWarmProgress } from '@/utils/chat-session-prefetch';
import { beginChatOpenPerf } from '@/utils/chat-open-perf';
import { openGroupChat, openP2pChat, preloadGroupChat, preloadP2pChat, touchWarmGroupSession, touchWarmP2pSession } from '@/utils/chat-open';
import { deferAfterPaint } from '@/utils/defer-after-paint';
import { filterVisibleConversations } from '@/services/conversations-list';
import { displayTextFromPlaintext } from '@/services/chat-reply';
import { chatFileKind, chatFileKindLabel } from '@/services/chat-file-preview';
import { parseChatFileDescriptor } from '@/services/chat-files';

type SearchHit = {
  message: Message;
  title: string;
  preview: string;
};

export default function ChatsScreen() {
  const theme = useTheme();
  const { plazas } = usePlazas();
  const db = useSQLiteContext();
  const {
    contacts,
    groups,
    groupMembers,
    discoveredPeers,
    isForegroundCapable,
    lanAvailable,
    lanPresenceActive,
    networkRevision,
    activeIdentity,
    instance,
    conversations,
    refresh,
    refreshBadges,
    refreshConversations,
  } = useApp();
  const [query, setQuery] = useState('');
  const [searchActive, setSearchActive] = useState(false);
  const [hits, setHits] = useState<SearchHit[]>([]);
  const [groupOnlineById, setGroupOnlineById] = useState<Record<string, boolean>>({});
  const [chatsFocused, setChatsFocused] = useState(false);
  const initialWarmCompletedRef = useRef(false);

  const groupIds = useMemo(() => new Set(groups.map((g) => g.groupId)), [groups]);

  const visibleConversations = useMemo(
    () => filterVisibleConversations(conversations, activeIdentity?.identityId, groupIds),
    [conversations, activeIdentity?.identityId, groupIds]
  );
  const warmSignature = useMemo(() => visibleConversations.map((item) =>
    [item.kind, item.conversationId, item.updatedAt, item.unreadCount, item.lastMessagePreview ?? ''].join(':')
  ).join('|'), [visibleConversations]);
  const [warmProgress, setWarmProgress] = useState<ChatWarmProgress & { signature: string }>(
    { signature: '', completed: 0, total: 0, ready: false }
  );
  const warmProgressRef = useRef(warmProgress);
  const reportWarmProgress = useCallback((signature: string, progress: ChatWarmProgress) => {
    if (progress.ready) initialWarmCompletedRef.current = true;
    const next = { ...progress, signature };
    warmProgressRef.current = next;
    setWarmProgress(next);
  }, []);
  const chatsWarmReady = visibleConversations.length === 0 ||
    (warmProgress.signature === warmSignature && warmProgress.ready);
  const showInitialWarmOverlay = !initialWarmCompletedRef.current && !chatsWarmReady && chatsFocused;

  const contactsById = useMemo(() => {
    const m = new Map<string, (typeof contacts)[number]>();
    for (const c of contacts) m.set(c.identityId, c);
    return m;
  }, [contacts]);

  const groupsById = useMemo(() => {
    const m = new Map<string, (typeof groups)[number]>();
    for (const g of groups) m.set(g.groupId, g);
    return m;
  }, [groups]);

  const addFriendFromConversation = useCallback(async (peerIdentityId: string | null | undefined) => {
    if (!peerIdentityId) return;
    if (!activeIdentity) return;
    if (!instance) throw new Error('App identity is not initialized');
    await sendFriendRequest(db, {
      identityId: peerIdentityId,
      selfIdentityId: activeIdentity.identityId,
      selfPublicKey: activeIdentity.publicKey,
      selfEncPublicKey: activeIdentity.encPublicKey,
      selfNickname: activeIdentity.nickname,
      selfInstallationId: instance.installationId,
      discoveredPeers,
    });
    await refresh();
  }, [activeIdentity, contactsById, db, discoveredPeers, instance, refresh]);

  const prewarmedNativeRoutesRef = useRef(new Set<string>());
  useEffect(() => {
    if (!chatsFocused) {
      prewarmedNativeRoutesRef.current.clear();
      return;
    }
    if (!chatsWarmReady || searchActive) return;
    // Keep the first visible rows ready for immediate entry. The session data
    // for every conversation is already warmed separately; prewarming only
    // three route trees bounds native view memory while covering common taps.
    const candidates = visibleConversations.slice(0, 3).flatMap((item) => {
      if (item.kind === 'group' && !item.groupId) return [];
      const targetId = item.kind === 'group' && item.groupId ? item.groupId : item.conversationId;
      const routeKey = `${item.kind}:${targetId}`;
      if (prewarmedNativeRoutesRef.current.has(routeKey)) return [];
      const group = item.kind === 'group' && item.groupId ? groupsById.get(item.groupId) : undefined;
      return [{ item, routeKey, group }];
    });
    if (candidates.length === 0) return;

    const prewarm = deferAfterPaint(() => {
      for (const { item, routeKey, group } of candidates) {
        if (item.kind === 'group' && item.groupId) {
          preloadGroupChat(item.groupId, {
            group,
            selfId: activeIdentity?.identityId,
            lanPresenceActive,
            discoveredPeers,
            contacts,
          }, 'chats');
        } else {
          const title = item.peerIdentityId
            ? contactsById.get(item.peerIdentityId)?.remark ||
              contactsById.get(item.peerIdentityId)?.nickname ||
              item.peerIdentityId.slice(0, 8)
            : 'Chat';
          preloadP2pChat(item.conversationId, { title, from: 'chats' });
        }
        prewarmedNativeRoutesRef.current.add(routeKey);
      }
    }, 'chats-first-screen-native-routes');
    return () => prewarm.cancel();
  }, [
    activeIdentity?.identityId,
    chatsFocused,
    chatsWarmReady,
    contacts,
    contactsById,
    discoveredPeers,
    groupsById,
    lanPresenceActive,
    searchActive,
    visibleConversations,
  ]);

  // Defer group channel online checks — never block list first paint.
  useEffect(() => {
    let cancelled = false;
    const task = deferAfterPaint(() => {
      void (async () => {
        if (!lanPresenceActive) {
          if (!cancelled) {
            const next: Record<string, boolean> = {};
            for (const g of groups) next[g.groupId] = false;
            setGroupOnlineById(next);
          }
          return;
        }
        const next: Record<string, boolean> = {};
        for (const g of groups) {
          next[g.groupId] = await isGroupChannelOnline(g, { discoveryOn: lanPresenceActive });
        }
        if (!cancelled) setGroupOnlineById(next);
      })();
    });
    return () => {
      cancelled = true;
      task.cancel();
    };
  }, [groups, lanPresenceActive, networkRevision]);

  useFocusEffect(useCallback(() => {
    setChatsFocused(true);
    if (visibleConversations.length === 0) {
      reportWarmProgress(warmSignature, { completed: 0, total: 0, ready: true });
      return () => setChatsFocused(false);
    }
    if (warmProgressRef.current.signature === warmSignature && warmProgressRef.current.ready) {
      return () => setChatsFocused(false);
    }
    reportWarmProgress(warmSignature, { completed: 0, total: visibleConversations.length, ready: false });
    scheduleWarmVisibleChatSessions(db, visibleConversations, {
      groups,
      selfId: activeIdentity?.identityId,
      lanPresenceActive,
      discoveredPeers,
      contacts,
    }, (progress) => reportWarmProgress(warmSignature, progress));
    return () => {
      setChatsFocused(false);
      cancelWarmVisibleChatSessions();
    };
  }, [
    activeIdentity?.identityId,
    contacts,
    db,
    discoveredPeers,
    groups,
    lanPresenceActive,
    visibleConversations,
    warmSignature,
    reportWarmProgress,
  ]));

  // Prefetch the unified chat route once.
  useEffect(() => {
    void import('@/app/chat/[conversationId]');
  }, []);

  useEffect(() => {
    let cancelled = false;
    (async () => {
      const q = query.trim();
      if (q.length < 1) {
        if (!cancelled) setHits([]);
        return;
      }
      const messages = await repo.searchMessages(db, q);
      if (cancelled) return;
      const selfId = activeIdentity?.identityId;
      const liveGroupIds = new Set(groups.map((g) => g.groupId));
      const visibleP2pIds = new Set(visibleConversations.filter((c) => c.kind === 'p2p').map((c) => c.conversationId));
      const next: SearchHit[] = messages
        .filter((message) => {
          if (!selfId) return false;
          if (message.groupId) return liveGroupIds.has(message.groupId);
          return !!message.conversationId && visibleP2pIds.has(message.conversationId);
        })
        .map((message) => {
          const descriptor = message.messageType === 'file' ? parseChatFileDescriptor(message.plaintext) : null;
          const preview = descriptor
            ? `${descriptor.mime.startsWith('image/') ? 'Photo' : chatFileKindLabel(chatFileKind(descriptor.mime, descriptor.fileName))} · ${descriptor.fileName}`
            : displayTextFromPlaintext(message.plaintext);
          if (message.groupId) {
            const group = groupsById.get(message.groupId);
            return {
              message,
              title: group?.groupName ?? `Group ${message.groupId.slice(0, 8)}`,
              preview,
            };
          }
          const peer =
            message.messageTo && message.isOutgoing
              ? message.messageTo
              : message.senderIdentityId;
          const contact = contactsById.get(peer);
          return {
            message,
            title: contact?.remark || contact?.nickname || peer.slice(0, 8),
            preview,
          };
        })
        .filter((hit) => {
          const file = hit.message.messageType === 'file' ? parseChatFileDescriptor(hit.message.plaintext) : null;
          return (file?.fileName ?? displayTextFromPlaintext(hit.message.plaintext)).toLocaleLowerCase().includes(q.toLocaleLowerCase());
        });
      setHits(next);
    })();
    return () => {
      cancelled = true;
    };
  }, [activeIdentity?.identityId, contactsById, db, groups, groupsById, query, visibleConversations]);

  const searching = searchActive;

  const emptyCopy = useMemo(
    () =>
      searching
        ? {
            title: 'No matching messages',
            subtitle: 'Try another keyword from chat history.',
          }
        : {
            title: 'No conversations yet',
            subtitle:
              'Discover peers on the same LAN, accept a contact, or join a group — threads appear here.',
          },
    [searching]
  );

  const confirmDeleteConversation = useCallback(
    (item: Conversation, title: string) => {
      Alert.alert(
        'Delete chat?',
        `This removes “${title}” and all chat messages stored on this device. Messages on other phones are not affected.`,
        [
          { text: 'Cancel', style: 'cancel' },
          {
            text: 'Delete',
            style: 'destructive',
            onPress: () => {
              void (async () => {
                if (item.kind === 'group' && item.groupId) {
                  clearChatSessionSnapshot(chatCacheKeyForGroup(item.groupId));
                  await repo.deleteConversation(db, item.conversationId, {
                    groupId: item.groupId,
                  });
                } else {
                  clearChatSessionSnapshot(chatCacheKeyForConversation(item.conversationId));
                  await repo.deleteConversation(db, item.conversationId);
                }
                await refreshConversations();
                await refreshBadges();
              })();
            },
          },
        ]
      );
    },
    [db, refreshBadges, refreshConversations]
  );

  const renderConversation = useCallback(
    ({ item }: { item: Conversation }) => {
      if (item.kind === 'group' && item.groupId) {
        const group = groupsById.get(item.groupId);
        const title = group?.groupName ?? 'Group';
        return (
          <GroupConversationRow
            item={item}
            group={group}
            groupMembers={groupMembers}
            online={groupOnlineById[item.groupId] ?? false}
            db={db}
            selfId={activeIdentity?.identityId}
            selfNickname={activeIdentity?.nickname}
            lanPresenceActive={lanPresenceActive}
            discoveredPeers={discoveredPeers}
            contacts={contacts}
            showKindIcon
            onLeave={() => confirmDeleteConversation(item, title)}
          />
        );
      }
      const contact = item.peerIdentityId
        ? contactsById.get(item.peerIdentityId)
        : undefined;
      const online =
        lanPresenceActive &&
        isPeerOnline(item.peerIdentityId ?? '', discoveredPeers, contact?.publicKey);
      const notFriend = contact?.status !== 'accepted';
      return (
        <P2pConversationRow
          item={item}
          contact={contact}
          selfId={activeIdentity?.identityId}
          selfNickname={activeIdentity?.nickname}
          contacts={contacts}
          online={online}
          notFriend={!!notFriend}
          db={db}
          showKindIcon
          onLeave={() =>
            confirmDeleteConversation(
              item,
              contact?.remark || contact?.nickname || item.peerIdentityId?.slice(0, 8) || 'Chat'
            )
          }
          onAddFriend={() => {
            void addFriendFromConversation(item.peerIdentityId).catch((error) =>
              Alert.alert('Could not add contact', error instanceof Error ? error.message : 'Unknown error')
            );
          }}
        />
      );
    },
    [
      activeIdentity,
      confirmDeleteConversation,
      contacts,
      contactsById,
      db,
      discoveredPeers,
      groupOnlineById,
      groupsById,
      addFriendFromConversation,
      lanPresenceActive,
    ]
  );

  return (
    <GestureHandlerRootView style={[styles.root, { backgroundColor: theme.background }]}>
      <Stack.Screen
        options={{
          title: 'Chats',
          headerShadowVisible: false,
          headerRight: () => (
            <View style={styles.headerRight}>
              <StatusPill
                label={
                  !isForegroundCapable
                    ? 'Foreground first'
                    : lanAvailable
                      ? 'LAN ready'
                      : 'LAN stub'
                }
                tone={lanAvailable && isForegroundCapable ? 'good' : 'warn'}
              />
            </View>
          ),
        }}
      />
      <View style={{ backgroundColor: theme.background, flex: 1, position: 'relative' }}>
        <SearchBar
          value={query}
          onChangeText={setQuery}
          placeholder="Search chat history"
          onActiveChange={setSearchActive}
        />
        {searchActive && query.trim() ? (
          <FlatList
            data={hits}
            ListHeaderComponent={<PlazaEntries includeLeft query={query} />}
            keyExtractor={(item) => item.message.messageId}
            contentInsetAdjustmentBehavior="automatic"
            keyboardShouldPersistTaps="handled"
            keyboardDismissMode="on-drag"
            showsVerticalScrollIndicator={false}
            style={{ backgroundColor: theme.background, flex: 1 }}
            contentContainerStyle={hits.length === 0 ? styles.emptyList : undefined}
            ListEmptyComponent={
              <EmptyState title={emptyCopy.title} subtitle={emptyCopy.subtitle} />
            }
            renderItem={({ item }) => (
              <ListRow
                separator="gap"
                title={item.title}
                subtitle={item.preview}
                badge={item.message.groupId ? 'Group' : 'Chat'}
                pressHighlight
                onPressIn={() => {
                  if (item.message.groupId) {
                    beginChatOpenPerf(item.message.groupId, 'group');
                    preloadGroupChat(item.message.groupId, {
                      group: groupsById.get(item.message.groupId),
                      selfId: activeIdentity?.identityId,
                      lanPresenceActive,
                      discoveredPeers,
                      contacts,
                      targetMessageId: item.message.messageId,
                    }, 'chats');
                    touchWarmGroupSession(db, item.message.groupId, {
                      group: groupsById.get(item.message.groupId),
                      selfId: activeIdentity?.identityId,
                      lanPresenceActive,
                      discoveredPeers,
                      contacts,
                    });
                  } else if (item.message.conversationId) {
                    beginChatOpenPerf(item.message.conversationId, 'p2p');
                    preloadP2pChat(item.message.conversationId, {
                      title: item.title,
                      targetMessageId: item.message.messageId,
                      from: 'chats',
                    });
                    touchWarmP2pSession(db, item.message.conversationId);
                  }
                }}
                onPress={() => {
                  Keyboard.dismiss();
                  if (item.message.groupId) {
                    openGroupChat(
                      db,
                      item.message.groupId,
                      {
                        group: groupsById.get(item.message.groupId),
                        selfId: activeIdentity?.identityId,
                        lanPresenceActive,
                        discoveredPeers,
                        contacts,
                        targetMessageId: item.message.messageId,
                      },
                      'chats'
                    );
                  } else if (item.message.conversationId) {
                    openP2pChat(db, item.message.conversationId, {
                      title: item.title,
                      targetMessageId: item.message.messageId,
                      from: 'chats',
                    });
                  }
                }}
              />
            )}
          />
        ) : (
          <FlatList
            data={visibleConversations}
            ListHeaderComponent={<PlazaEntries includeLeft query={query} />}
            keyExtractor={(item) => item.conversationId}
            contentInsetAdjustmentBehavior="automatic"
            showsVerticalScrollIndicator={false}
            style={{ backgroundColor: theme.background, flex: 1 }}
            contentContainerStyle={
              visibleConversations.length === 0 && plazas.length === 0 ? styles.emptyList : undefined
            }
            ListEmptyComponent={
              plazas.length === 0 ? <EmptyState title={emptyCopy.title} subtitle={emptyCopy.subtitle} /> : null
            }
            renderItem={renderConversation}
            initialNumToRender={12}
            maxToRenderPerBatch={8}
            windowSize={7}
            // The whole native-stack screen translates during chat push.
            // Android clipping recalculates against that transform and can
            // detach/reattach visible rows, producing text ghosting.
            removeClippedSubviews={false}
          />
        )}
      {showInitialWarmOverlay ? (
        <View style={[StyleSheet.absoluteFill, styles.warmOverlay, { backgroundColor: theme.background }]}>
          <View style={styles.warmContent}>
            <ActivityIndicator size="large" color={theme.tint} />
            <View style={styles.warmText}>
              <Text style={{ color: theme.text, fontWeight: '700', fontSize: 16 }}>Preparing chats</Text>
              <Text style={{ color: theme.textSecondary, fontSize: 13 }}>
                {warmProgress.completed} / {warmProgress.total}
              </Text>
            </View>
          </View>
        </View>
      ) : null}
      </View>
    </GestureHandlerRootView>
  );
}

const styles = StyleSheet.create({
  root: { flex: 1 },
  emptyList: { flexGrow: 1, justifyContent: 'center' },
  headerRight: { paddingRight: Spacing.two },
  warmOverlay: { zIndex: 2, alignItems: 'center', justifyContent: 'center', padding: Spacing.four },
  warmContent: { alignItems: 'center', justifyContent: 'center', gap: Spacing.three },
  warmText: { alignItems: 'center', gap: Spacing.one },
});
