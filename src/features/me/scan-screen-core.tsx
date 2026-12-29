import { useNativeDetail } from '@/components/native-detail';
import ChatThreadModule from 'chat-thread';
import { NativeHostedPage } from '@/components/native-hosted-page';
import { router, useFocusEffect, useLocalSearchParams, type Href } from 'expo-router';
import { useCallback, useEffect, useRef, useState } from 'react';
import {
  Platform,
  StyleSheet,
  Text,
  View,
} from 'react-native';
import type { SQLiteDatabase } from 'expo-sqlite';

import { AppButton } from '@/components/ui';
import { Spacing } from '@/constants/theme';
import { useBottomSafePadding } from '@/hooks/use-bottom-safe-padding';
import { useTheme } from '@/hooks/use-theme';
import IosQrCamera from './scan-camera';
import { parsePayload } from './scan-payload';
import { useApp } from '@/providers/app-provider';
import { requestGroupJoin } from '@/services/groups';
import { rememberRemoteTicket, fileTicketHasQuicPins } from '@/services/files';
import { sendFriendRequest } from '@/services/messaging';
import { importRoomPassphraseFromQr } from '@/services/room-passphrase';
import { requireLanBoundAccess } from '@/services/wifi-permission';
import { lanTransport } from '@/services/lan-transport';
import type { QrPayload, RoomPassphraseQrPayload } from '@/types/models';
import { traceMeScan } from '@/utils/scan-trace';

function formatFileSize(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
}

function requireLocalDb(db: SQLiteDatabase | null): SQLiteDatabase {
  if (!db) throw new Error('Local database access is unavailable in this scan flow.');
  return db;
}

function describePayload(payload: QrPayload): {
  title: string;
  detail: string;
  action: string;
} {
  switch (payload.kind) {
    case 'identity':
      return {
        title: 'Add friend',
        detail: `Send a friend request to ${payload.nickname}? They must Accept before private chat.`,
        action: 'Send request',
      };
    case 'plaza':
      return { title: 'Join public plaza', detail: `Join “${payload.name}”? Anonymous public UDP chat. No approval, retries or history catch-up.`, action: 'Choose nickname' };
    case 'group_discover':
      return {
        title: 'Request to join',
        detail: `Ask to join “${payload.groupName}” (${payload.groupType === 'lan_bound' ? 'LAN-bound' : 'open LAN'})? A member must Approve.`,
        action: 'Request join',
      };
    case 'group_invite':
      return {
        title: 'Request to join',
        detail: `Ask to join “${payload.groupName}” (${payload.groupType === 'lan_bound' ? 'LAN-bound' : 'open LAN'})? A member must Approve (QR is discovery only).`,
        action: 'Request join',
      };
    case 'file_ticket':
      return {
        title: 'Download file',
        detail: fileTicketHasQuicPins(payload)
          ? `Download ${payload.fileName} (${formatFileSize(payload.fileSize)}) now over LAN?`
          : `Save the ticket for ${payload.fileName} (${formatFileSize(payload.fileSize)})? You can download it from Files while the sender is online.`,
        action: fileTicketHasQuicPins(payload) ? 'Download now' : 'Continue to Files',
      };
    case 'migration':
      if ('v' in payload && payload.v === 2) {
        return {
          title: 'Import migration',
          detail:
            'Connect to the other device, exchange encryption keys, then review and confirm the transfer.',
          action: 'Continue',
        };
      }
      return {
        title: 'Import identity',
        detail: `Continue to identity import using ${(payload as { fileName?: string }).fileName ?? 'snapshot'}?`,
        action: 'Continue',
      };
    case 'room_passphrase':
      return {
        title: 'Join room passphrase',
        detail:
          'Join this temporary LAN room cohort? You will not see the passphrase text — only share via QR afterward.',
        action: 'Join room',
      };
  }
}

export default function ScanScreenCore({ db }: { db: SQLiteDatabase | null }) {
  const theme = useTheme();
  const detail = useNativeDetail();
  const params = useLocalSearchParams<{ intent?: string; source?: string }>();
  const source = detail ? (detail.source ?? 'me') : params.source;
  const intent = detail ? (detail.migrationScan ? 'migration' : undefined) : params.intent;
  const replaceDestination = useCallback((to: Href) => {
    if (detail) detail.handoff(to);
    else router.replace(to);
  }, [detail]);
  const fromMe = source === 'me';
  const migrationIntent = intent === 'migration';
  const { activeIdentity, instance, refresh, discoveredPeers, startLanPresence, stopLanPresence, lanAvailable, lanPresenceActive } =
    useApp();
  const bottomInset = useBottomSafePadding(Spacing.three);
  const [locked, setLocked] = useState(false);
  const [status, setStatus] = useState<string | null>(null);
  const [statusIsError, setStatusIsError] = useState(false);
  const [pendingPayload, setPendingPayload] = useState<QrPayload | null>(null);
  const [mountError, setMountError] = useState<string | null>(null);
  const [screenFocused, setScreenFocused] = useState(false);
  const handlingRef = useRef(false);
  const confirmingRef = useRef(false);
  const roomScanTokenRef = useRef<string | null>(null);
  const fileTicketScanTokenRef = useRef<string | null>(null);
  const migrationScanTokenRef = useRef<string | null>(null);
  const groupInviteScanTokenRef = useRef<string | null>(null);
  const [confirming, setConfirming] = useState(false);

  useEffect(() => () => {
    const token = roomScanTokenRef.current;
    if (token) lanTransport.discardScannedRoomPassphraseQr(token);
    const fileToken = fileTicketScanTokenRef.current;
    if (fileToken) ChatThreadModule.discardScannedFileTicket(fileToken);
    const migrationToken = migrationScanTokenRef.current;
    if (migrationToken) ChatThreadModule.discardScannedMigrationQr(migrationToken);
    const groupInviteToken = groupInviteScanTokenRef.current;
    if (groupInviteToken) ChatThreadModule.discardScannedGroupInvite(groupInviteToken);
  }, []);

  useEffect(() => {
    traceMeScan('screen-mounted', { source, intent, platform: Platform.OS });
    return () => traceMeScan('screen-unmounted');
  }, [intent, source]);

  useFocusEffect(useCallback(() => {
    setScreenFocused(true);
    traceMeScan('screen-focused');
    return () => {
      setScreenFocused(false);
      traceMeScan('screen-blurred');
    };
  }, []));

  const handleData = useCallback(
    async (raw: string, nativePayloadJson?: string, nativeErrorCode?: string) => {
      if (handlingRef.current || locked) return;
      traceMeScan('barcode-detected', { dataLength: raw.length });
      handlingRef.current = true;
      setLocked(true);
      setStatusIsError(false);
      if (Platform.OS === 'android' && nativeErrorCode) {
        const nativeErrors: Record<string, string> = {
          invalid: 'Unrecognized QR payload',
          self_identity: 'This is your own identity QR.',
          expired: 'This QR code has expired.',
          expired_room: 'This room passphrase QR has expired.',
          expired_migration: 'This QR code has expired — refresh on the other phone.',
        };
        setStatus(nativeErrors[nativeErrorCode] ?? 'Unrecognized QR payload');
        setStatusIsError(true);
        setLocked(false);
        handlingRef.current = false;
        return;
      }
      const nativeValidatedPayload = Platform.OS === 'android' && nativePayloadJson !== undefined;
      const payload = nativeValidatedPayload
        ? (() => {
            try { return nativePayloadJson ? JSON.parse(nativePayloadJson) as QrPayload : null; }
            catch { return null; }
          })()
        : parsePayload(raw);
      if (!payload) {
        setStatus('Unrecognized QR payload');
        setStatusIsError(true);
        setLocked(false);
        handlingRef.current = false;
        return;
      }
      if (payload.kind === 'room_passphrase' && 'scanToken' in payload) {
        roomScanTokenRef.current = payload.scanToken;
      }
      if (payload.kind === 'file_ticket' && 'scanToken' in payload) {
        fileTicketScanTokenRef.current = payload.scanToken;
      }
      if (payload.kind === 'migration' && 'scanToken' in payload) {
        migrationScanTokenRef.current = payload.scanToken;
      }
      if ((payload.kind === 'group_invite' || payload.kind === 'group_discover') && 'scanToken' in payload) {
        groupInviteScanTokenRef.current = payload.scanToken ?? null;
      }
      // Native payloads have already passed NativeQrPayloadParser. If an older
      // or partial Android event omits payloadJson, any parser fallback must be
      // validated here too; current Android raw parsing remains fail-closed.
      const needsJsQrValidation = !nativeValidatedPayload;
      if (needsJsQrValidation && payload.kind === 'identity' && payload.identityId === activeIdentity?.identityId) {
        setStatus('This is your own identity QR.');
        setStatusIsError(true);
        setLocked(false);
        handlingRef.current = false;
        return;
      }
      if (
        needsJsQrValidation &&
        (payload.kind === 'group_invite' ||
          payload.kind === 'group_discover' ||
          payload.kind === 'file_ticket')
      ) {
        if (payload.expiredAt <= Date.now()) {
          setStatus('This QR code has expired.');
          setStatusIsError(true);
          setLocked(false);
          handlingRef.current = false;
          return;
        }
      }
      if (needsJsQrValidation && payload.kind === 'room_passphrase') {
        if (payload.expiresAt <= Date.now()) {
          setStatus('This room passphrase QR has expired.');
          setStatusIsError(true);
          setLocked(false);
          handlingRef.current = false;
          return;
        }
      }
      if (payload.kind === 'migration') {
        const exp =
          'v' in payload && payload.v === 2
            ? (payload.tokenExp ?? 0)
            : 'expiredAt' in payload
              ? (payload as { expiredAt: number }).expiredAt
              : 0;
        if (needsJsQrValidation && exp > 0 && exp <= Date.now()) {
          setStatus('This QR code has expired — refresh on the other phone.');
          setStatusIsError(true);
          setLocked(false);
          handlingRef.current = false;
          return;
        }
        // Migration import: skip the extra confirm sheet — go straight to TCP
        // key exchange while the one-shot token is still valid.
        if (migrationIntent || payload.kind === 'migration') {
          const scannedToken = 'scanToken' in payload ? payload.scanToken : null;
          if (scannedToken) migrationScanTokenRef.current = null;
          if (detail && scannedToken) {
            detail.open('importMigration', { scanToken: scannedToken });
            return;
          }
          const ticketParams = scannedToken
            ? `scanToken=${encodeURIComponent(scannedToken)}`
            : `ticket=${encodeURIComponent(JSON.stringify(payload))}`;
          replaceDestination(
            `${fromMe ? '/(tabs)/me/migrate-import' : '/migrate-import'}?${ticketParams}${fromMe ? '&source=me' : ''}` as Href
          );
          return;
        }
      }

      // UI-60: file ticket with QUIC pins → save ticket, jump to Files, pull there.
      if (payload.kind === 'file_ticket' && fileTicketHasQuicPins(payload)) {
        try {
          if ('scanToken' in payload) {
            await ChatThreadModule.rememberScannedFileTicket(payload.scanToken);
            fileTicketScanTokenRef.current = null;
          } else {
            await rememberRemoteTicket(db, payload);
          }
          if (detail) {
            detail.open('fileList', { autoPull: payload.fileId });
            return;
          }
          replaceDestination(`${fromMe ? '/(tabs)/me/files' : '/files'}?autoPull=${encodeURIComponent(payload.fileId)}${fromMe ? '&source=me' : ''}` as Href);
        } catch (e) {
          setStatus(e instanceof Error ? e.message : 'Could not save file ticket');
          setStatusIsError(true);
          setLocked(false);
          handlingRef.current = false;
        }
        return;
      }

      setStatus(null);
      setPendingPayload(payload);
    },
    [activeIdentity?.identityId, db, detail, fromMe, locked, migrationIntent, replaceDestination]
  );

  const cancelPending = useCallback(() => {
    if (confirmingRef.current) return;
    const token = roomScanTokenRef.current;
    if (token) lanTransport.discardScannedRoomPassphraseQr(token);
    roomScanTokenRef.current = null;
    const fileToken = fileTicketScanTokenRef.current;
    if (fileToken) ChatThreadModule.discardScannedFileTicket(fileToken);
    fileTicketScanTokenRef.current = null;
    const migrationToken = migrationScanTokenRef.current;
    if (migrationToken) ChatThreadModule.discardScannedMigrationQr(migrationToken);
    migrationScanTokenRef.current = null;
    const groupInviteToken = groupInviteScanTokenRef.current;
    if (groupInviteToken) ChatThreadModule.discardScannedGroupInvite(groupInviteToken);
    groupInviteScanTokenRef.current = null;
    setPendingPayload(null);
    setStatusIsError(false);
    setLocked(false);
    handlingRef.current = false;
  }, []);

  const confirmPending = useCallback(async () => {
    const payload = pendingPayload;
    if (!payload || confirmingRef.current) return;
    confirmingRef.current = true; setConfirming(true);
    try {
      if (payload.kind === 'plaza') {
        if (detail) {
          detail.open('plazaInfo', { plazaId: payload.plazaId, name: payload.name });
          return;
        }
        replaceDestination({ pathname: '/plaza-info', params: { plazaId: payload.plazaId, name: payload.name } });
        return;
      } else if (payload.kind === 'identity') {
        if (Platform.OS !== 'android' && (!activeIdentity || !instance)) {
          throw new Error('Create an identity before adding a friend.');
        }
        // Plan B: identity QR is discovery — send request; peer must Accept.
        if (Platform.OS === 'android') {
          const identityRequest = JSON.stringify({
            peerIdentityId: payload.identityId,
            publicKey: payload.publicKey,
            encPublicKey: payload.encPublicKey ?? '',
            nickname: payload.nickname,
          });
          const accepted = ChatThreadModule.confirmScannedQrActionNative
            ? await ChatThreadModule.confirmScannedQrActionNative('identity', null, JSON.stringify({
                identityId: payload.identityId,
                publicKey: payload.publicKey,
                encPublicKey: payload.encPublicKey ?? '',
                nickname: payload.nickname,
              }))
            : await ChatThreadModule.sendFriendRequestFromQrNative(identityRequest);
          if (!accepted) throw new Error('Friend request could not be created.');
        } else {
          if (!activeIdentity || !instance) throw new Error('Create an identity before adding a friend.');
          await sendFriendRequest(requireLocalDb(db), {
            identityId: payload.identityId,
            selfIdentityId: activeIdentity.identityId,
            selfPublicKey: activeIdentity.publicKey,
            selfEncPublicKey: activeIdentity.encPublicKey,
            selfNickname: activeIdentity.nickname,
            selfInstallationId: instance.installationId,
            discoveredPeers,
            discoveredContact: {
              identityId: payload.identityId,
              publicKey: payload.publicKey,
              encPublicKey: payload.encPublicKey ?? '',
              nickname: payload.nickname,
              installationId: 'qr',
            },
          });
        }
        await refresh();
        replaceDestination('/(tabs)/discover');
        return;
      } else if (payload.kind === 'group_discover' || payload.kind === 'group_invite') {
        if (Platform.OS !== 'android' && (!activeIdentity || !instance)) {
          throw new Error('Create an identity before joining a group.');
        }
        const groupType =
          payload.kind === 'group_discover'
            ? payload.groupType
            : (payload.groupType ?? 'lan_unbound');
        if (groupType === 'lan_bound') {
          const allowed = await requireLanBoundAccess();
          if (!allowed) {
            setStatus('Location permission required for LAN-bound groups.');
            setStatusIsError(true);
            return;
          }
        }
        // Current Android QR join starts/reconciles discovery in the native
        // owner transaction below. Keep this UI-triggered fallback for iOS.
        if (Platform.OS !== 'android' && lanAvailable && !lanPresenceActive) {
          await startLanPresence();
        }
        const hostIdentityId =
          payload.kind === 'group_discover'
            ? payload.hostIdentityId
            : payload.inviterIdentityId;
        const qrHost = payload.kind === 'group_discover' ? payload.host : undefined;
        const qrPort = payload.kind === 'group_discover' ? payload.port : undefined;
        // Android resolves the live member endpoint from NativeDiscoverySnapshot;
        // the RN directory is only retained for the iOS fallback service.
        const live = Platform.OS === 'android'
          ? undefined
          : discoveredPeers.find((p) => p.identityId === hostIdentityId);
        const host =
          (qrHost && qrHost !== '0.0.0.0' ? qrHost : undefined) ||
          (live?.host && live.host !== '0.0.0.0' ? live.host : undefined);
        const port =
          (typeof qrPort === 'number' && qrPort > 0 ? qrPort : undefined) ||
          (live && live.port > 0 ? live.port : undefined);
        if ((!host || !port) && Platform.OS !== 'android') {
          setStatus(
            'Host is offline or endpoint unknown — keep Discover on and ensure the QR issuer is online.'
          );
          setStatusIsError(true);
          return;
        }
        if (Platform.OS === 'android') {
          const queued = ChatThreadModule.confirmScannedQrActionNative
            ? await ChatThreadModule.confirmScannedQrActionNative(payload.kind, 'scanToken' in payload ? payload.scanToken : null)
            : await ChatThreadModule.requestGroupJoinFromQrNative(JSON.stringify({
              ...('scanToken' in payload ? { scanToken: payload.scanToken } : {
              peerIdentityId: hostIdentityId,
              groupId: payload.groupId,
              host: host ?? '',
              port: port ?? 0,
              expiredAt: payload.expiredAt,
              }),
            }));
          if (!queued) throw new Error('Could not queue the group join request.');
        } else {
          if (!activeIdentity || !instance) throw new Error('Create an identity before joining a group.');
          if (!instance) throw new Error('App installation identity unavailable.');
          try {
            const { clearRelationStub } = await import('@/services/relation-stubs');
            await clearRelationStub({
              db: requireLocalDb(db),
              selfIdentityId: activeIdentity.identityId,
              peerOrGroupId: payload.groupId,
              relationType: 'group',
            });
          } catch {
            // best-effort
          }
          await requestGroupJoin({
            db: requireLocalDb(db),
            selfIdentityId: activeIdentity.identityId,
            selfInstallationId: instance.installationId,
            selfPublicKey: activeIdentity.publicKey,
            selfEncPublicKey: activeIdentity.encPublicKey,
            selfNickname: activeIdentity.nickname,
            memberIdentityId: hostIdentityId,
            groupId: payload.groupId,
            host,
            port,
            discoveredPeers,
          });
        }
        await refresh();
        replaceDestination('/(tabs)/discover');
        return;
      } else if (payload.kind === 'file_ticket') {
        const saveTicket = async () => {
          if ('scanToken' in payload) {
            if (Platform.OS === 'android' && ChatThreadModule.confirmScannedQrActionNative) {
              await ChatThreadModule.confirmScannedQrActionNative('file_ticket', payload.scanToken);
            } else {
              await ChatThreadModule.rememberScannedFileTicket(payload.scanToken);
            }
            fileTicketScanTokenRef.current = null;
          } else {
            await rememberRemoteTicket(db, payload);
          }
        };
        if (fileTicketHasQuicPins(payload)) {
          await saveTicket();
          if (detail) { detail.open('fileList', { autoPull: payload.fileId }); return; }
          replaceDestination(`/files?autoPull=${encodeURIComponent(payload.fileId)}` as Href);
        } else {
          await saveTicket();
          if (detail) { detail.open('fileList'); return; }
          replaceDestination((fromMe ? '/(tabs)/me/files?source=me' : '/files') as Href);
        }
        return;
      } else if (payload.kind === 'migration') {
        const scannedToken = 'scanToken' in payload ? payload.scanToken : null;
        if (scannedToken) migrationScanTokenRef.current = null;
        if (detail && scannedToken) {
          detail.open('importMigration', { scanToken: scannedToken });
          return;
        }
        const ticketParams = scannedToken
          ? `scanToken=${encodeURIComponent(scannedToken)}`
          : `ticket=${encodeURIComponent(JSON.stringify(payload))}`;
        replaceDestination(
          `${fromMe ? '/(tabs)/me/migrate-import' : '/migrate-import'}?${ticketParams}${fromMe ? '&source=me' : ''}` as Href
        );
        return;
      } else if (payload.kind === 'room_passphrase') {
        const scannedToken = 'scanToken' in payload ? payload.scanToken : null;
        const appliedNatively = scannedToken
          ? Platform.OS === 'android' && ChatThreadModule.confirmScannedQrActionNative
            ? await ChatThreadModule.confirmScannedQrActionNative('room_passphrase', scannedToken)
            : await lanTransport.importScannedRoomPassphraseQr(scannedToken)
          : await importRoomPassphraseFromQr(payload as RoomPassphraseQrPayload);
        roomScanTokenRef.current = null;
        // Android NativeRoomState updates LanShell's room KDF and resets its
        // cohort in place; restarting discovery here duplicated that work and
        // briefly interrupted the live scan/network state. Keep the fallback
        // restart only for platforms without the native owner.
        if (!appliedNatively && lanAvailable && lanPresenceActive) {
          await stopLanPresence();
          await startLanPresence();
        }
        if (detail) detail.close(); else router.back();
        return;
      }
    } catch (e) {
      setStatus(e instanceof Error ? e.message : 'Scan failed');
      setStatusIsError(true);
    } finally {
      const roomToken = roomScanTokenRef.current;
      if (roomToken) lanTransport.discardScannedRoomPassphraseQr(roomToken);
      roomScanTokenRef.current = null;
      const fileToken = fileTicketScanTokenRef.current;
      if (fileToken) ChatThreadModule.discardScannedFileTicket(fileToken);
      fileTicketScanTokenRef.current = null;
      const migrationToken = migrationScanTokenRef.current;
      if (migrationToken) ChatThreadModule.discardScannedMigrationQr(migrationToken);
      migrationScanTokenRef.current = null;
      const groupInviteToken = groupInviteScanTokenRef.current;
      if (groupInviteToken) ChatThreadModule.discardScannedGroupInvite(groupInviteToken);
      groupInviteScanTokenRef.current = null;
      confirmingRef.current = false; setConfirming(false);
      setPendingPayload(null);
      setLocked(false);
      handlingRef.current = false;
    }
  }, [activeIdentity, db, discoveredPeers, fromMe, instance, lanAvailable, lanPresenceActive, pendingPayload, refresh, startLanPresence, stopLanPresence, detail, replaceDestination]);

  if (Platform.OS === 'android') {
    const panel = pendingPayload ? [{
      title: describePayload(pendingPayload).title,
      items: [
        { id: 'confirm', label: confirming ? 'Working…' : describePayload(pendingPayload).action, subtitle: describePayload(pendingPayload).detail, disabled: confirming },
        { id: 'cancel', label: 'Cancel', disabled: confirming },
      ],
    }] : [{ items: [], hint: [status ?? 'Scan identity, group invite, file ticket, or migration QR', mountError].filter(Boolean).join('\n') }];
    return <NativeHostedPage kind="scan" style={{ flex: 1 }}
      model={JSON.stringify({ palette: theme, active: screenFocused && !locked, panelHeight: pendingPayload ? 260 : mountError ? 220 : 110,
        panel: { palette: theme, sections: panel } })}
      onAction={({ nativeEvent: event }) => {
        if (event.action === 'scanned') void handleData(event.data ?? '', event.payloadJson, event.errorCode);
        else if (event.action === 'status') {
          if (event.type === 'status' && event.message && event.message !== 'ready') setMountError(event.message);
          else if (event.type === 'status' && event.message === 'ready') setMountError(null);
        } else if (event.action === 'panel') {
          if (event.id === 'confirm') void confirmPending();
          else if (event.id === 'cancel') cancelPending();
        }
      }}
    />;
  }

  return (
    <View
      style={[styles.root, { backgroundColor: theme.background }]}
      onLayout={(event) => {
        const { width, height } = event.nativeEvent.layout;
        traceMeScan('screen-layout', { width, height });
      }}>
      <IosQrCamera active={screenFocused && !locked} themeBackground={theme.background}
        onData={(data) => void handleData(data)}
        onMountError={(message) => { setMountError(message); setStatus(`Camera preview failed: ${message}`); }} />
      <View
        style={[
          styles.banner,
          {
            backgroundColor: theme.backgroundElement,
            bottom: bottomInset,
          },
        ]}>
        {pendingPayload ? (
          <>
            <Text style={[styles.confirmTitle, { color: theme.text }]}>
              {describePayload(pendingPayload).title}
            </Text>
            <Text style={[styles.confirmDetail, { color: theme.textSecondary }]}>
              {describePayload(pendingPayload).detail}
            </Text>
            <View style={styles.confirmActions}>
              <AppButton
                title="Cancel"
                variant="secondary"
                style={styles.confirmButton}
                disabled={confirming}
                onPress={cancelPending}
              />
              <AppButton
                title={confirming ? 'Working…' : describePayload(pendingPayload).action}
                disabled={confirming}
                style={styles.confirmButton}
                onPress={() => {
                  void confirmPending();
                }}
              />
            </View>
          </>
        ) : (
          <Text style={{ color: status ? (statusIsError ? theme.danger : theme.textSecondary) : theme.text }}>
            {status ?? 'Scan identity, group invite, file ticket, or migration QR'}
          </Text>
        )}
        {!pendingPayload && mountError ? (
          <Text style={{ color: theme.textSecondary, marginTop: Spacing.two, fontSize: 12 }}>
            {mountError}
            {'\n'}Grant Camera in Settings → Apps → LanLocalChat → Permissions if the preview is black.
          </Text>
        ) : null}
      </View>

    </View>
  );
}

const styles = StyleSheet.create({
  root: { flex: 1 },
  banner: {
    position: 'absolute',
    left: Spacing.three,
    right: Spacing.three,
    padding: Spacing.three,
    borderRadius: 14,
  },
  confirmTitle: {
    fontSize: 20,
    fontWeight: '700',
  },
  confirmDetail: {
    marginTop: Spacing.two,
    fontSize: 14,
    lineHeight: 20,
  },
  confirmActions: {
    flexDirection: 'row',
    gap: Spacing.two,
    marginTop: Spacing.three,
  },
  confirmButton: {
    flex: 1,
  },
});
