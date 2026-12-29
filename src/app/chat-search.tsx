import { useCallback, useEffect, useRef, useState } from 'react';
import { ActivityIndicator, FlatList, Keyboard, Text, View } from 'react-native';
import { InteractionPressable as Pressable } from '@/components/interaction-pressable';
import { useFocusEffect, useLocalSearchParams } from 'expo-router';
import { Stack } from 'expo-router';
import { useSQLiteContext } from 'expo-sqlite';
import { useSafeAreaInsets } from 'react-native-safe-area-context';

import { SearchBar } from '@/components/search-bar';
import { repo } from '@/db/repository';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { parseChatFileDescriptor } from '@/services/chat-files';
import { displayTextFromPlaintext } from '@/services/chat-reply';
import type { Message } from '@/types/models';
import { chatPushScreenOptions } from '@/constants/chat-navigation';
import { openGroupChat, openP2pChat, preloadGroupChat, preloadP2pChat } from '@/utils/chat-open';

const PAGE_SIZE = 40;

function searchSnippet(text: string, query: string) {
  const at = text.toLowerCase().indexOf(query.trim().toLowerCase());
  const start = Math.max(0, at - 45);
  const end = Math.min(text.length, Math.max(at, 0) + query.trim().length + 100);
  return `${start > 0 ? '…' : ''}${text.slice(start, end)}${end < text.length ? '…' : ''}`;
}

export default function ChatSearchScreen() {
  const db = useSQLiteContext();
  const theme = useTheme();
  const insets = useSafeAreaInsets();
  const { activeIdentity, contacts, groups, discoveredPeers, lanPresenceActive } = useApp();
  const params = useLocalSearchParams<{ conversationId?: string; title?: string }>();
  const conversationId = typeof params.conversationId === 'string' ? params.conversationId : '';
  const title = typeof params.title === 'string' ? params.title : 'Chat';
  const [query, setQuery] = useState('');
  const [messages, setMessages] = useState<Message[]>([]);
  const [loading, setLoading] = useState(false);
  const [hasMore, setHasMore] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const generation = useRef(0);
  const busy = useRef(false);
  const opening = useRef(false);

  useFocusEffect(useCallback(() => { opening.current = false; }, []));

  const loadPage = useCallback(async (term: string, offset: number, token: number) => {
    if (busy.current || token !== generation.current) return;
    busy.current = true;
    setLoading(true);
    setError(null);
    try {
      const page = await repo.searchConversationMessages(db, conversationId, term, PAGE_SIZE + 1, offset);
      if (token !== generation.current) return;
      setHasMore(page.length > PAGE_SIZE);
      const rows = page.slice(0, PAGE_SIZE);
      setMessages((previous) => offset === 0 ? rows : [
        ...previous,
        ...rows.filter((row) => !previous.some((item) => item.messageId === row.messageId)),
      ]);
    } catch {
      if (token === generation.current) setError('Could not search messages. Tap to retry.');
    } finally {
      if (token === generation.current) {
        busy.current = false;
        setLoading(false);
      }
    }
  }, [conversationId, db]);

  useEffect(() => {
    const token = ++generation.current;
    busy.current = false;
    setMessages([]);
    setHasMore(false);
    setError(null);
    const term = query.trim();
    setLoading(Boolean(term && conversationId));
    const timer = setTimeout(() => {
      if (term && conversationId) void loadPage(term, 0, token);
    }, 200);
    return () => {
      clearTimeout(timer);
      generation.current++;
    };
  }, [conversationId, loadPage, query]);

  function openResult(message: Message) {
    if (opening.current) return;
    opening.current = true;
    Keyboard.dismiss();
    // Use the existing prepared Chat entry: it loads the target's surrounding
    // history before revealing the page and highlights the selected message.
    // Back returns to this search, preserving query and results.
    if (conversationId.startsWith('group:')) {
      const groupId = conversationId.slice('group:'.length);
      openGroupChat(db, groupId, {
        group: groups.find((item) => item.groupId === groupId),
        selfId: activeIdentity?.identityId,
        lanPresenceActive,
        discoveredPeers,
        contacts,
        targetMessageId: message.messageId,
      }, 'chat-search');
    } else {
      openP2pChat(db, conversationId, {
        title,
        targetMessageId: message.messageId,
        from: 'chat-search',
      });
    }
  }

  return (
    <View style={{ flex: 1, backgroundColor: theme.background }}>
      <Stack.Screen options={{ title: 'Search messages', headerShown: true, ...chatPushScreenOptions }} />
      <SearchBar value={query} onChangeText={setQuery} placeholder={`Search in ${title}`} />
      <Text style={{ paddingHorizontal: 16, paddingVertical: 8, color: theme.textSecondary, fontSize: 12 }}>
        {query.trim() ? `${messages.length}${hasMore ? '+' : ''} results · On this device` : 'Search text and file names saved on this device'}
      </Text>
      <FlatList
        data={messages}
        keyExtractor={(message) => message.messageId}
        contentInsetAdjustmentBehavior="automatic"
        keyboardShouldPersistTaps="handled"
        keyboardDismissMode="on-drag"
        contentContainerStyle={{ paddingBottom: insets.bottom + 16 }}
        onEndReachedThreshold={0.4}
        onEndReached={() => {
          if (hasMore && !error) void loadPage(query.trim(), messages.length, generation.current);
        }}
        ListEmptyComponent={!loading && !error ? (
          <Text style={{ color: theme.textSecondary, padding: 24, textAlign: 'center' }}>
            {query.trim() ? 'No matching messages' : 'Enter a keyword to find a message'}
          </Text>
        ) : null}
        ListFooterComponent={error ? (
          <Pressable accessibilityRole="button" onPress={() => void loadPage(query.trim(), messages.length, generation.current)}>
            <Text style={{ color: theme.danger, padding: 20, textAlign: 'center' }}>{error}</Text>
          </Pressable>
        ) : loading ? <ActivityIndicator color={theme.tint} style={{ padding: 20 }} /> : null}
        renderItem={({ item }) => {
          const contact = contacts.find((entry) => entry.identityId === item.senderIdentityId);
          const sender = item.isOutgoing ? activeIdentity?.nickname ?? 'You'
            : contact?.remark || contact?.nickname || item.senderIdentityId.slice(0, 8);
          const file = item.messageType === 'file' ? parseChatFileDescriptor(item.plaintext) : null;
          const text = file?.fileName ?? displayTextFromPlaintext(item.plaintext);
          return (
            <Pressable
              accessibilityRole="button"
              accessibilityLabel={`Go to message: ${text}`}
              onPressIn={() => {
                if (conversationId.startsWith('group:')) {
                  const groupId = conversationId.slice('group:'.length);
                  preloadGroupChat(groupId, {
                    group: groups.find((item) => item.groupId === groupId),
                    selfId: activeIdentity?.identityId,
                    lanPresenceActive,
                    discoveredPeers,
                    contacts,
                    targetMessageId: item.messageId,
                  }, 'chats');
                } else {
                  preloadP2pChat(conversationId, { title, targetMessageId: item.messageId, from: 'chats' });
                }
              }}
              onPress={() => openResult(item)}
              style={({ pressed }) => ({
                paddingHorizontal: 16, paddingVertical: 14, gap: 6,
                backgroundColor: pressed ? theme.backgroundSelected : theme.background,
                borderBottomWidth: 0.5, borderBottomColor: theme.border,
              })}>
              <View style={{ flexDirection: 'row', justifyContent: 'space-between', gap: 12 }}>
                <Text numberOfLines={1} style={{ color: theme.tint, fontWeight: '600', flex: 1 }}>{sender}</Text>
                <Text style={{ color: theme.textSecondary, fontSize: 12 }}>{new Date(item.createdAt).toLocaleString()}</Text>
              </View>
              <Text numberOfLines={3} style={{ color: theme.text, fontSize: 16 }}>{searchSnippet(text, query)}</Text>
            </Pressable>
          );
        }}
      />
    </View>
  );
}
