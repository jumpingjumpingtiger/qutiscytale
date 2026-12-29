import { NativeRootTab } from '@/components/native-root-tab';
import { useCallback, useState } from 'react';
import { router } from 'expo-router';
import { NativeDetailHost } from '@/components/native-detail';
import { PlazaThreadAndroidContent } from '@/app/plaza/[plazaId].android';
import { useApp } from '@/providers/app-provider';
import { presentNativeChat } from '@/utils/native-chat-host';

export function ChatsTabScreen() {
  const {
    activeIdentity, isForegroundCapable, lanAvailable, refresh, refreshBadges,
  } = useApp();

  const [plazaId, setPlazaId] = useState<string | null>(null);

  const onRowAction = useCallback(({ nativeEvent }: { nativeEvent: {
    id: string; action: string; kind: string; groupId?: string;
    nativeSessionId?: number; targetMessageId?: string; title?: string;
  } }) => {
    const { id, action, kind, title } = nativeEvent;
    if (kind === 'plaza' || id.startsWith('plaza:')) {
      if (action === 'open') setPlazaId(id.replace(/^plaza:/, ''));
      return;
    }
    if (action === 'open') {
      presentNativeChat({ conversationId: id, title, from: 'chats',
        sessionId: nativeEvent.nativeSessionId, targetMessageId: nativeEvent.targetMessageId });
      return;
    }
    if (action === 'friendRequested') {
      void refresh();
      return;
    }
    if (action === 'deleted') void refreshBadges();
  }, [refresh, refreshBadges]);

  return <><NativeRootTab tab="chats" session={{
    selfIdentityId: activeIdentity?.identityId ?? '',
    selfNickname: activeIdentity?.nickname ?? 'You',
    selfAvatarId: activeIdentity?.avatarId ?? 1,
    isForegroundCapable, lanAvailable,
  }} onAction={(nativeEvent) => onRowAction({ nativeEvent })} />
    {plazaId && <NativeDetailHost binding={{
      close: () => setPlazaId(null),
      handoff: (to) => { setPlazaId(null); if (typeof to === 'function') to(); else router.push(to); },
      open: () => undefined, migrationScan: false,
    }}>
      <PlazaThreadAndroidContent key={plazaId} plazaId={plazaId} onClose={() => setPlazaId(null)} />
    </NativeDetailHost>}
  </>;
}

/** Route anchor for Android deep links. The Activity tab shell owns the visible root. */
export default function TabRoute() { return null; }
