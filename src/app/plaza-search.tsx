import { router, Stack, useLocalSearchParams } from 'expo-router';
import { useEffect, useRef, useState } from 'react';
import { FlatList, Text, View } from 'react-native';
import { useSQLiteContext } from 'expo-sqlite';
import { SearchBar } from '@/components/search-bar';
import { ListRow } from '@/components/list-row';
import { AppButton } from '@/components/ui';
import { useApp } from '@/providers/app-provider';
import { useTheme } from '@/hooks/use-theme';
import { plazaRepo, type PlazaMessage } from '@/services/plazas';

export default function PlazaSearchScreen() {
  const { plazaId } = useLocalSearchParams<{ plazaId: string }>();
  const { activeIdentity } = useApp();
  const db = useSQLiteContext();
  const theme = useTheme();
  const [query, setQuery] = useState('');
  const [rows, setRows] = useState<PlazaMessage[]>([]);
  const [error, setError] = useState('');
  const [hasMore, setHasMore] = useState(false);
  const [loading, setLoading] = useState(false);
  const generation = useRef(0);
  const loadingRef = useRef(false);
  const loadedQuery = useRef('');
  useEffect(() => {
    let disposed = false;
    const token = ++generation.current;
    setRows([]); setHasMore(false); setError('');
    loadedQuery.current = '';
    loadingRef.current = !!activeIdentity && !!query.trim();
    setLoading(loadingRef.current);
    const timer = setTimeout(() => {
      if (!activeIdentity || !query.trim()) { loadingRef.current = false; setLoading(false); setRows([]); setHasMore(false); setError(''); return; }
      setLoading(true); loadingRef.current = true;
      void plazaRepo.search(db, activeIdentity.identityId, plazaId, query.trim(), 41).then((result) => {
        if (!disposed) { setRows(result.slice(0, 40)); setHasMore(result.length > 40); loadedQuery.current = query.trim(); setError(''); }
      }).catch((e) => { if (!disposed) setError(String(e)); }).finally(() => {
        if (token === generation.current) { loadingRef.current = false; setLoading(false); }
      });
    }, 200);
    return () => { disposed = true; clearTimeout(timer); if (generation.current === token) generation.current++; };
  }, [activeIdentity, db, plazaId, query]);
  const loadMore = async () => {
    const last = rows.at(-1);
    if (!activeIdentity || !last || !hasMore || loadingRef.current || loadedQuery.current !== query.trim()) return;
    const token = generation.current;
    loadingRef.current = true; setLoading(true);
    try {
      const more = await plazaRepo.search(db, activeIdentity.identityId, plazaId, query.trim(), 41, { time: last.receivedAt, id: last.packet.messageId });
      if (token === generation.current) { setRows((previous) => [...previous, ...more.slice(0, 40)]); setHasMore(more.length > 40); setError(''); }
    } catch (e) { if (token === generation.current) setError(String(e)); }
    finally { if (token === generation.current) { loadingRef.current = false; setLoading(false); } }
  };
  return <View style={{ flex: 1, backgroundColor: theme.background }}>
    <Stack.Screen options={{ title: 'Search plaza' }} />
    <SearchBar value={query} onChangeText={setQuery} placeholder="Search local messages / files" />
    {error ? <Text selectable style={{ color: theme.danger }}>{error}</Text> : null}
    <FlatList data={rows} keyExtractor={(m) => m.packet.messageId} contentInsetAdjustmentBehavior="automatic"
      onEndReached={() => void loadMore()}
      ListFooterComponent={hasMore ? <AppButton title={loading ? 'Loading…' : 'Load more'} disabled={loading} onPress={() => void loadMore()} /> : null}
      ListEmptyComponent={<Text style={{ color: theme.textSecondary, padding: 20 }}>{query.trim() ? 'No local matches' : 'Search messages received on this phone.'}</Text>}
      renderItem={({ item }) => <ListRow title={item.packet.nickname} subtitle={item.packet.text || item.packet.file?.name}
        meta={new Date(item.receivedAt).toLocaleString()}
        onPress={() => router.push({ pathname: '/plaza/[plazaId]', params: { plazaId, targetId: item.packet.messageId } })} />} />
  </View>;
}
