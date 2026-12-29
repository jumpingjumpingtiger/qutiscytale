import { useNativeDetail } from '@/components/native-detail';
import { useCallback, useRef, useState } from 'react';
import ChatThreadModule, { type NativeGroupCreateAction } from 'chat-thread';
import { NativeHostedPage } from '@/components/native-hosted-page';
import { router } from 'expo-router';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { usePlazas } from '@/providers/plaza-provider';
import { requireLanBoundAccess } from '@/services/wifi-permission';
import { randomHex } from '@/utils/crypto';
import { openGroupChatNative } from '@/utils/chat-open';

export function CreateGroupScreenCore({ onCreatedPlaza }: { onCreatedPlaza?: (plazaId: string) => void } = {}) {
  const detail = useNativeDetail();
  const theme = useTheme();
  const { activeIdentity, refresh } = useApp();
  const plazas = usePlazas();
  const [busy, setBusy] = useState(false);
  const [hint, setHint] = useState('');
  const operationActive = useRef(false);

  const create = useCallback(async ({ name, groupType }: NativeGroupCreateAction) => {
    if (operationActive.current) return;
    if (!activeIdentity) {
      setHint('Create or select an identity before creating a group.');
      return;
    }
    operationActive.current = true;
    setBusy(true);
    setHint('');
    try {
      if (groupType === 'plaza') {
        const plazaId = await randomHex(16);
        await plazas.join({ plazaId, name: name.trim().slice(0, 80) });
        if (onCreatedPlaza) { onCreatedPlaza(plazaId); return; }
        const destination = { pathname: '/plaza/[plazaId]' as const, params: { plazaId } };
        if (detail) detail.handoff(destination);
        else router.replace(destination);
        return;
      }
      if (groupType === 'lan_bound' && !await requireLanBoundAccess()) {
        setHint('Location permission is required to read the Wi-Fi access point for a LAN-bound group.');
        return;
      }
      const createNativeGroup = ChatThreadModule.createGroupNative;
      const announceNativeGroup = ChatThreadModule.announceCreatedGroupNative;
      if (!createNativeGroup || !announceNativeGroup) throw new Error('Native group creation is unavailable.');
      const group = JSON.parse(await createNativeGroup(name, groupType)) as { groupId: string; groupName?: string };
      if (!group.groupId) throw new Error('Native group creation returned no group ID.');
      await announceNativeGroup(group.groupId).catch(() => undefined);
      void refresh().catch(() => undefined);
      const showChat = () => openGroupChatNative(group.groupId, {
        title: group.groupName,
        from: 'groups',
        returnTo: '/(tabs)/groups',
        replace: !detail,
      });
      if (detail) detail.handoff(showChat);
      else showChat();
    } catch (cause) {
      setHint(cause instanceof Error ? cause.message : 'Could not create group.');
    } finally {
      operationActive.current = false;
      setBusy(false);
    }
  }, [activeIdentity, plazas, refresh, detail, onCreatedPlaza]);

  return <NativeHostedPage
    kind="group-create"
    style={{ flex: 1 }}
    model={JSON.stringify({ palette: theme, busy, hint })}
    onAction={({ nativeEvent }) => { void create(nativeEvent); }}
  />;
}
