import { router, useLocalSearchParams } from 'expo-router';
import { Stack } from 'expo-router';
import { useEffect, useMemo, useState } from 'react';
import { ActivityIndicator, FlatList, Keyboard, Text, View } from 'react-native';
import { useSQLiteContext } from 'expo-sqlite';

import { InteractionPressable as Pressable } from '@/components/interaction-pressable';
import { ProfileTabs } from '@/components/profile-layout';
import { SearchBar } from '@/components/search-bar';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { repo } from '@/db/repository';
import { parseChatFileDescriptor } from '@/services/chat-files';
import { displayTextFromPlaintext } from '@/services/chat-reply';
import { plazaRepo, type PlazaMessage } from '@/services/plazas';
import { createConversationId } from '@/utils/ids';
import type { Message } from '@/types/models';
import { chatPushScreenOptions } from '@/constants/chat-navigation';
import { openGroupChat, openP2pChat, preloadGroupChat, preloadP2pChat } from '@/utils/chat-open';

export type ProfileSearchScope = 'peer' | 'group' | 'plaza';
type TabKey = 'all' | 'messages' | 'photos' | 'media' | 'files' | 'members' | 'groups';
export type ProfileSearchResult = { kind: 'message'; message: Message } | { kind: 'plaza'; message: PlazaMessage } |
  { kind: 'member'; id: string; title: string; subtitle: string } | { kind: 'group'; id: string; title: string; subtitle: string };

export default function ProfileSearchScreen() {
  const params = useLocalSearchParams<{ scope?: string; targetId?: string; title?: string }>();
  const scope: ProfileSearchScope = params.scope === 'group' || params.scope === 'plaza' ? params.scope : 'peer';
  const targetId = typeof params.targetId === 'string' ? params.targetId : '';
  const title = typeof params.title === 'string' ? params.title : 'Chat';
  return <ProfileSearchPanel scope={scope} targetId={targetId} title={title} />;
}

export function ProfileSearchPanel({ scope, targetId, title, onSelectResult }: {
  scope: ProfileSearchScope;
  targetId: string;
  title: string;
  onSelectResult?: (result: ProfileSearchResult) => void;
}) {
  const db = useSQLiteContext();
  const theme = useTheme();
  const { activeIdentity, groups, groupMembers, contacts, discoveredPeers, lanPresenceActive } = useApp();
  const [query, setQuery] = useState('');
  const [tab, setTab] = useState<TabKey>('all');
  const [messages, setMessages] = useState<Message[]>([]);
  const [plazaMessages, setPlazaMessages] = useState<PlazaMessage[]>([]);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState(false);

  const tabs = useMemo(() => {
    const values: Array<{ key: TabKey; label: string }> = [
      { key: 'all', label: 'All' }, { key: 'messages', label: scope === 'plaza' ? 'Posts' : 'Messages' },
      { key: 'photos', label: 'Photos' }, { key: 'media', label: 'Media' }, { key: 'files', label: 'Files' },
    ];
    if (scope === 'group') values.push({ key: 'members', label: 'Members' });
    if (scope === 'peer') values.push({ key: 'groups', label: 'Groups' });
    return values;
  }, [scope]);

  useEffect(() => { if (!tabs.some((entry) => entry.key === tab)) setTab('all'); }, [tab, tabs]);

  useEffect(() => {
    let cancelled = false;
    const term = query.trim();
    if (!term || !activeIdentity || !targetId) {
      setMessages([]); setPlazaMessages([]); setLoading(false); setError(false);
      return () => { cancelled = true; };
    }
    setLoading(true); setError(false);
    const timer = setTimeout(() => {
      void (async () => {
        try {
          if (scope === 'plaza') {
            const rows = await plazaRepo.search(db, activeIdentity.identityId, targetId, term, 100);
            if (!cancelled) setPlazaMessages(rows);
          } else {
            const conversationId = scope === 'group' ? `group:${targetId}` : await createConversationId(activeIdentity.identityId, targetId);
            const rows = await repo.searchConversationMessages(db, conversationId, term, 100);
            if (!cancelled) setMessages(rows);
          }
        } catch { if (!cancelled) { setMessages([]); setPlazaMessages([]); setError(true); } }
        finally { if (!cancelled) setLoading(false); }
      })();
    }, 180);
    return () => { cancelled = true; clearTimeout(timer); };
  }, [activeIdentity, db, query, scope, targetId]);

  const extraResults = useMemo<ProfileSearchResult[]>(() => {
    const needle = query.trim().toLocaleLowerCase();
    if (!needle || !activeIdentity) return [];
    if (scope === 'group') return groupMembers.filter((member) => member.groupId === targetId &&
      `${member.nickname} ${member.identityId}`.toLocaleLowerCase().includes(needle))
      .map((member) => ({ kind: 'member', id: member.identityId, title: member.nickname, subtitle: member.identityId.slice(0, 12) }));
    if (scope === 'peer') {
      const selfGroups = new Set(groupMembers.filter((member) => member.identityId === activeIdentity.identityId).map((member) => member.groupId));
      return groups.filter((group) => selfGroups.has(group.groupId) &&
        `${group.groupName} ${group.groupId}`.toLocaleLowerCase().includes(needle))
        .map((group) => ({ kind: 'group', id: group.groupId, title: group.groupName, subtitle: 'Shared group' }));
    }
    return [];
  }, [activeIdentity, groupMembers, groups, query, scope, targetId]);

  const results = useMemo<ProfileSearchResult[]>(() => {
    const term = query.trim().toLocaleLowerCase();
    const messageRows: ProfileSearchResult[] = messages.filter((message) => {
      const file = parseChatFileDescriptor(message.plaintext);
      if (tab === 'messages' && file) return false;
      if (tab === 'photos' && !file?.mime.startsWith('image/')) return false;
      if (tab === 'media' && !(file?.mime.startsWith('image/') || file?.mime.startsWith('video/'))) return false;
      if (tab === 'files' && (!file || file.mime.startsWith('image/') || file.mime.startsWith('video/'))) return false;
      return displayTextFromPlaintext(message.plaintext).toLocaleLowerCase().includes(term);
    }).map((message) => ({ kind: 'message', message }));
    const plazaRows: ProfileSearchResult[] = plazaMessages.filter((message) => {
      const file = message.packet.file;
      if (tab === 'messages' && file) return false;
      if (tab === 'photos' && !file?.mime.startsWith('image/')) return false;
      if (tab === 'media' && !(file?.mime.startsWith('image/') || file?.mime.startsWith('video/'))) return false;
      if (tab === 'files' && (!file || file.mime.startsWith('image/') || file.mime.startsWith('video/'))) return false;
      return `${message.packet.text} ${file?.name ?? ''}`.toLocaleLowerCase().includes(term);
    }).map((message) => ({ kind: 'plaza', message }));
    if (tab === 'members' || tab === 'groups') return extraResults;
    return [...messageRows, ...plazaRows, ...extraResults];
  }, [extraResults, messages, plazaMessages, query, tab]);

  function openResult(result: ProfileSearchResult) {
    Keyboard.dismiss();
    if (onSelectResult) {
      onSelectResult(result);
      return;
    }
    if (result.kind === 'message') {
      if (scope === 'group') {
        openGroupChat(db, targetId, {
          group: groups.find((item) => item.groupId === targetId),
          selfId: activeIdentity?.identityId,
          lanPresenceActive,
          discoveredPeers,
          contacts,
          targetMessageId: result.message.messageId,
        }, 'chats');
      } else if (result.message.conversationId) {
        openP2pChat(db, result.message.conversationId, {
          title,
          targetMessageId: result.message.messageId,
        });
      } else {
        navigateToResult(result, scope, targetId, title);
      }
      return;
    }
    navigateToResult(result, scope, targetId, title);
  }

  return <View style={{ flex: 1, backgroundColor: theme.background }}>
    {!onSelectResult ? <Stack.Screen options={{ title: `Search · ${title}`, headerShown: true, ...chatPushScreenOptions }} /> : null}
    <SearchBar value={query} onChangeText={setQuery} placeholder={`Search ${title}`} />
    <ProfileTabs tabs={tabs} value={tab} onChange={(key) => setTab(key as TabKey)} />
    <Text style={{ color: theme.textSecondary, paddingHorizontal: 16, paddingVertical: 8, fontSize: 12 }}>
      {query.trim() ? `${results.length} local results` : 'Search messages, media, files and related people or groups'}
    </Text>
    <FlatList data={results} keyExtractor={(item, index) => item.kind === 'message' ? item.message.messageId :
      item.kind === 'plaza' ? item.message.packet.messageId : `${item.kind}:${item.id}:${index}`}
      keyboardShouldPersistTaps="handled" contentContainerStyle={{ paddingBottom: 24 }}
      ListEmptyComponent={!loading ? <Text style={{ color: error ? theme.danger : theme.textSecondary, padding: 24, textAlign: 'center' }}>
        {error ? 'Search failed. Try again.' : query.trim() ? 'No matching results' : 'Enter a keyword to search'}
      </Text> : null}
      ListFooterComponent={loading ? <ActivityIndicator color={theme.tint} style={{ padding: 16 }} /> : null}
      renderItem={({ item }) => {
        const rowTitle = item.kind === 'message' ? displayTextFromPlaintext(item.message.plaintext)
          : item.kind === 'plaza' ? item.message.packet.text || item.message.packet.file?.name || 'Post'
            : item.title;
        const rowSubtitle = item.kind === 'message' ? new Date(item.message.createdAt).toLocaleString()
          : item.kind === 'plaza' ? `${item.message.packet.nickname} · ${new Date(item.message.receivedAt).toLocaleString()}` : item.subtitle;
        return <Pressable accessibilityRole="button" onPressIn={() => {
          if (onSelectResult || item.kind !== 'message') return;
          if (scope === 'group') {
            preloadGroupChat(targetId, {
              group: groups.find((group) => group.groupId === targetId),
              selfId: activeIdentity?.identityId,
              lanPresenceActive,
              discoveredPeers,
              contacts,
              targetMessageId: item.message.messageId,
            }, 'chats');
          } else if (item.message.conversationId) {
            preloadP2pChat(item.message.conversationId, {
              title,
              targetMessageId: item.message.messageId,
            });
          }
        }} onPress={() => openResult(item)}
          style={({ pressed }) => ({ paddingHorizontal: 16, paddingVertical: 13, backgroundColor: pressed ? theme.backgroundSelected : theme.backgroundRecord, marginBottom: 1 })}>
          <Text numberOfLines={2} style={{ color: theme.text, fontSize: 15, fontWeight: '600' }}>{rowTitle}</Text>
          <Text numberOfLines={1} style={{ color: theme.textSecondary, fontSize: 12, marginTop: 4 }}>{rowSubtitle}</Text>
        </Pressable>;
      }} />
  </View>;
}

export function navigateToResult(result: ProfileSearchResult, scope: ProfileSearchScope, targetId: string, title: string) {
  if (result.kind === 'member') {
    router.push({ pathname: '/peer-profile', params: { identityId: result.id, source: 'group-member' } });
  } else if (result.kind === 'group') {
    router.push({ pathname: '/group-profile', params: { groupId: result.id, source: 'contacts' } });
  } else if (result.kind === 'plaza') {
    router.push({ pathname: '/plaza/[plazaId]', params: { plazaId: targetId, targetId: result.message.packet.messageId } });
  }
}
