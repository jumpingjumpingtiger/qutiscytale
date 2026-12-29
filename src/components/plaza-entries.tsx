import { router, type Href } from 'expo-router';
import { Text, View } from 'react-native';
import { Image } from 'expo-image';
import { ListRow } from '@/components/list-row';
import { PersonGroupRecordRow } from '@/components/person-group-record-row';
import { PlazaIcon } from '@/components/qr-icons';
import { GroupNameAvatar } from '@/components/group-name-avatar';
import { useTheme } from '@/hooks/use-theme';
import { usePlazas } from '@/providers/plaza-provider';
import type { PlazaMessage, PlazaSubscription } from '@/services/plazas';
import { formatPlazaName } from '@/utils/plaza-name';

export type PlazaEntryListItem = {
  plazaId: string;
  name: string;
  own?: PlazaSubscription;
  last?: PlazaMessage;
};

export function PlazaEntryRow({ item, includeLeft = false, compactBrief = false, online = false }: { item: PlazaEntryListItem; includeLeft?: boolean; compactBrief?: boolean; online?: boolean }) {
  const theme = useTheme();
  const { plazaId, name, own, last } = item;
  if (compactBrief) {
    return <PersonGroupRecordRow kind="plaza" title={formatPlazaName(name)} typeLabel="Public plaza"
      presence={online ? 'Online' : 'Offline'} onPress={() => router.push({ pathname: '/(tabs)/groups/plaza-info', params: { plazaId, name, source: 'groups' } } as unknown as Href)} />;
  }
  const imageUri = last?.packet.file?.mime.startsWith('image/') ? last.uri : null;
  return <ListRow title={formatPlazaName(name)} unreadCount={own?.unread} online={online && !!own?.joined} separator="gap"
    subtitleContent={includeLeft && last ? <View style={{ flexDirection: 'row', alignItems: 'center', gap: 7, minHeight: 34 }}>
      {last.packet.file ? imageUri
        ? <Image source={{ uri: imageUri }} contentFit="cover" style={{ width: 38, height: 32, borderRadius: 6, backgroundColor: theme.backgroundSelected }} />
        : <View style={{ width: 34, height: 30, borderRadius: 6, alignItems: 'center', justifyContent: 'center', backgroundColor: theme.backgroundSelected }}>
            <Text style={{ fontSize: 17 }}>{last.packet.file.mime.startsWith('video/') ? '▶' : '▧'}</Text>
          </View>
        : null}
      <Text numberOfLines={1} style={{ flex: 1, color: theme.textSecondary, fontSize: 14 }}>
        {last.packet.nickname}: {last.packet.text || (last.packet.file?.mime.startsWith('image/') ? 'Photo' : last.packet.file?.name || '')}
      </Text>
    </View> : undefined}
    subtitle={!includeLeft && last ? `${last.packet.nickname}: ${last.packet.text || (last.packet.file?.mime.startsWith('image/') ? 'Photo' : last.packet.file?.name || '')}`
      : own?.joined ? 'Anonymous · UDP · No retries' : own && includeLeft ? 'Left plaza · Local history only' : 'Join directly · No approval'}
    meta={includeLeft && last ? `${own?.joined ? 'UDP' : 'Left'} · ${new Date(last.receivedAt).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })}` : undefined}
    leading={<GroupNameAvatar name={formatPlazaName(name)} size={40} />}
    badgeContent={<PlazaIcon size={18} color={theme.tint} />}
    onPress={() => router.push(own && (own.joined || includeLeft) ? { pathname: '/plaza/[plazaId]', params: { plazaId } }
      : { pathname: '/plaza-info', params: { plazaId, name } })} />;
}

/** Same public entry in Chats / Groups / Discover; never create a private-group row. */
export function PlazaEntries({ discover = false, includeLeft = false, query = '', compactBrief = false }: { discover?: boolean; includeLeft?: boolean; query?: string; compactBrief?: boolean }) {
  const { plazas, discovered, messages, online } = usePlazas();
  const theme = useTheme();
  const joined = new Map(plazas.map((p) => [p.plazaId, p]));
  const rows = discover ? [...discovered.filter((p) => !joined.get(p.plazaId)?.joined), ...plazas.filter((p) => p.joined)]
    : plazas.filter((p) => p.joined || includeLeft);
  const filtered = rows.filter((p) => `${p.name} ${p.plazaId}`.toLowerCase().includes(query.trim().toLowerCase()));
  if (!discover && !filtered.length) return null;
  return <View>
    {discover && !filtered.length ? <Text style={{ paddingHorizontal: 12, color: theme.textSecondary }}>No plazas nearby. Create one from Groups → +.</Text> : null}
    {filtered.map((p) => {
      const own = joined.get(p.plazaId);
      const last = messages[p.plazaId]?.at(-1);
      return <PlazaEntryRow key={p.plazaId} item={{ plazaId: p.plazaId, name: p.name, own, last }} includeLeft={includeLeft} compactBrief={compactBrief} online={online} />;
    })}
  </View>;
}
