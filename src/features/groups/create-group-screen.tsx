import { router } from 'expo-router';
import { useState } from 'react';
import { Platform, ScrollView, StyleSheet, Text, TextInput, View } from 'react-native';
import type { SQLiteDatabase } from 'expo-sqlite';

import { AppButton } from '@/components/ui';
import { GroupIcon, PlazaIcon } from '@/components/qr-icons';
import { Fonts, Spacing } from '@/constants/theme';
import { useBottomSafePadding } from '@/hooks/use-bottom-safe-padding';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { usePlazas } from '@/providers/plaza-provider';
import { randomHex } from '@/utils/crypto';
import { announceGroupToOnlinePeers, createGroup } from '@/services/groups';
import { getLanBoundHint } from '@/services/lan-fingerprint';
import { lanTransport } from '@/services/lan-transport';
import { requireLanBoundAccess } from '@/services/wifi-permission';
import { openGroupChat, openGroupChatNative } from '@/utils/chat-open';
import type { GroupType } from '@/types/models';

export function CreateGroupScreenCore({ db }: { db: SQLiteDatabase | null }) {
  const theme = useTheme();
  const { activeIdentity, instance, discoveredPeers, contacts, lanPresenceActive, refresh } = useApp();
  const plazas = usePlazas();
  const bottomInset = useBottomSafePadding(Spacing.four);
  const [name, setName] = useState('');
  const [groupType, setGroupType] = useState<GroupType | 'plaza'>('lan_unbound');
  const [busy, setBusy] = useState(false);
  const [hint, setHint] = useState<string | null>(null);

  async function onCreate() {
    if (!activeIdentity || !instance) return;
    setBusy(true);
    setHint(null);
    try {
      if (groupType === 'plaza') {
        if (!name.trim()) throw new Error('Choose a plaza name.');
        const plazaId = await randomHex(16);
        await plazas.join({ plazaId, name: name.trim().slice(0, 80) });
        router.replace({ pathname: '/plaza/[plazaId]', params: { plazaId } });
        return;
      }
      let boundLanHint: string | null = null;
      if (groupType === 'lan_bound') {
        const allowed = await requireLanBoundAccess();
        if (!allowed) {
          setHint('Location permission is required for LAN-bound groups.');
          return;
        }
        if (Platform.OS !== 'android') boundLanHint = await getLanBoundHint();
        if (Platform.OS !== 'android' && !boundLanHint) {
          setHint(
            'Could not read Wi‑Fi BSSID. Turn on Location and Wi‑Fi, grant Location to the app, then retry.'
          );
          return;
        }
      }
      const group = await createGroup({
        db,
        selfIdentityId: activeIdentity.identityId,
        selfPublicKey: activeIdentity.publicKey,
        selfEncPublicKey: activeIdentity.encPublicKey,
        selfNickname: activeIdentity.nickname,
        groupName: name,
        groupType,
        boundLanHint,
      });
      // Don't wait for peer rediscovery / 20s sync cooldown — push to peers already online.
      try {
        if (Platform.OS === 'android') {
          await announceGroupToOnlinePeers({
            group,
            selfIdentityId: activeIdentity.identityId,
            selfInstallationId: instance.installationId,
            discoveredPeers,
            localHost: '',
            localPort: 0,
          });
        } else {
          const endpoint = await lanTransport.getLocalEndpoint();
          const resolvedHost = endpoint?.host ?? instance.currentIp;
          const resolvedPort = endpoint?.port ?? 0;
          if (resolvedHost && resolvedPort > 0 && discoveredPeers.length > 0) {
            await announceGroupToOnlinePeers({
              group,
              selfIdentityId: activeIdentity.identityId,
              selfInstallationId: instance.installationId,
              discoveredPeers,
              localHost: resolvedHost,
              localPort: resolvedPort,
            });
          }
        }
      } catch {
        // best-effort — peer will see the group on next discovery cycle
      }
      if (Platform.OS === 'android') {
        void refresh().catch(() => undefined);
        openGroupChatNative(group.groupId, { title: group.groupName, from: 'groups', returnTo: '/(tabs)/groups', replace: true });
      } else {
        await refresh();
        if (!db) throw new Error('Local group database is unavailable.');
        openGroupChat(db, group.groupId, {
          group,
          selfId: activeIdentity.identityId,
          lanPresenceActive,
          discoveredPeers,
          contacts,
          returnTo: '/(tabs)/groups',
        }, 'groups', true);
      }
    } catch (e) {
      setHint(e instanceof Error ? e.message : 'Could not create group');
    } finally {
      setBusy(false);
    }
  }

  return (
    <ScrollView
      style={{ backgroundColor: theme.background }}
      contentInsetAdjustmentBehavior="automatic"
      contentContainerStyle={[styles.content, { paddingBottom: bottomInset }]}>
      <Text style={[styles.label, { color: theme.text, fontFamily: Fonts.rounded }]}>
        Group name
      </Text>
      <TextInput
        value={name}
        onChangeText={setName}
        placeholder="Friday LAN"
        placeholderTextColor={theme.textSecondary}
        style={[
          styles.input,
          { color: theme.text, borderColor: theme.border, backgroundColor: theme.backgroundElement },
        ]}
      />

      <Text style={[styles.label, { color: theme.text }]}>Group type</Text>
      <View style={styles.row}>
        <AppButton
          title="LAN unbound"
          variant={groupType === 'lan_unbound' ? 'primary' : 'secondary'}
          onPress={() => setGroupType('lan_unbound')}
          style={{ flex: 1 }}
        />
        <AppButton
          title="LAN bound"
          variant={groupType === 'lan_bound' ? 'primary' : 'secondary'}
          onPress={() => setGroupType('lan_bound')}
          style={{ flex: 1 }}
        />
      </View>
      <AppButton title="Public plaza" icon={<PlazaIcon color={groupType === 'plaza' ? theme.textOnAccent : theme.tint} size={22} />} variant={groupType === 'plaza' ? 'primary' : 'secondary'} onPress={() => setGroupType('plaza')} />
      {groupType !== 'plaza' ? <Text style={{ color: theme.textSecondary, lineHeight: 20 }}>
        LAN-bound groups stay tied to the creation Wi‑Fi BSSID. Android needs Location permission so
        the app can read that BSSID and keep the group on the same physical network. Unbound groups
        can meet again on any shared LAN — still not cross-internet.
      </Text> : null}
      {groupType === 'plaza' ? <Text style={{ color: theme.textSecondary, lineHeight: 20 }}>
        Anonymous public chat in the current Room. Join without approval. Text and attachments use UDP only:
        no ACK, retries or history catch-up. Nicknames can be duplicated or impersonated. Files up to 16 MB.
      </Text> : null}
      {hint ? <Text style={{ color: theme.danger }}>{hint}</Text> : null}
      <AppButton title={busy ? 'Creating…' : 'Create group'} icon={<GroupIcon size={18} color={theme.textOnAccent} />} onPress={onCreate} disabled={busy} />
    </ScrollView>
  );
}

const styles = StyleSheet.create({
  content: {
    padding: Spacing.four,
    gap: Spacing.three,
  },
  label: {
    fontSize: 15,
    fontWeight: '700',
  },
  input: {
    borderWidth: StyleSheet.hairlineWidth,
    borderRadius: 12,
    paddingHorizontal: 14,
    paddingVertical: 12,
    fontSize: 16,
  },
  row: {
    flexDirection: 'row',
    gap: Spacing.two,
  },
});
