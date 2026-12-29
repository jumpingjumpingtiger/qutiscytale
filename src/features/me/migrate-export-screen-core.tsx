import { AppAlert as Alert } from '@/components/app-alert';
import {useCallback, useEffect, useRef, useState } from 'react';
import { NativeHostedPage } from '@/components/native-hosted-page';
import { Platform, ActivityIndicator, ScrollView, StyleSheet, Text, View} from 'react-native';
import QRCode from 'react-native-qrcode-svg';
import { useFocusEffect } from 'expo-router';
import type { SQLiteDatabase } from 'expo-sqlite';

import { AppButton } from '@/components/ui';
import { Fonts, Spacing } from '@/constants/theme';
import { useBottomSafePadding } from '@/hooks/use-bottom-safe-padding';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { lanTransport } from '@/services/lan-transport';
import { sendSystemToPeer } from '@/services/lan-system';
import {
  approveAndSendMigrationBlob,
  startEncryptedMigrationOffer,
} from '@/services/migration';
import {
  clearMigrationOffer,
  approveNativeMigrationOffer,
  denyNativeMigrationOffer,
  getMigrationPeerEndpoint,
  hasNativeMigrationOfferApproval,
  refreshOfferQr,
  setMigrationOfferListeners,
  type MigrationOfferPresentation,
} from '@/services/migration-session';
import { SYS } from '@/services/system-protocol';

function requireMigrationDatabase(db: SQLiteDatabase | null): SQLiteDatabase {
  if (!db) throw new Error('Legacy migration storage is unavailable on this device.');
  return db;
}

export default function MigrateExportScreenCore({ db }: { db: SQLiteDatabase | null }) {
  const theme = useTheme();
  const { activeIdentity, instance, lanAvailable, startLanPresence, stopLanPresence, refresh } = useApp();
  const bottomInset = useBottomSafePadding(Spacing.four);
  const [qr, setQr] = useState<MigrationOfferPresentation | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [status, setStatus] = useState('Preparing…');
  const [secondsLeft, setSecondsLeft] = useState(0);
  const [linkedPeerId, setLinkedPeerId] = useState<string | null>(null);
  const peerRef = useRef<string | null>(null);
  const confirmingRef = useRef(false);

  const publishQr = useCallback(async (fresh: boolean) => {
    if (!activeIdentity || !instance) return;
    setBusy(true);
    setError(null);
    try {
      if (lanAvailable) {
        await startLanPresence();
      }
      const endpoint = await lanTransport.getLocalEndpoint();
      if (!endpoint?.host || !(endpoint.port > 0)) {
        throw new Error('LAN endpoint not ready');
      }
      const quicPort =
        typeof endpoint.quicPort === 'number' && endpoint.quicPort > 0
          ? endpoint.quicPort
          : endpoint.port;
      const quicCertFp = (endpoint.quicCertFp ?? '').trim().toLowerCase();
      if (quicPort <= 0 || !quicCertFp) {
        throw new Error('QUIC not ready — start Discover, wait a moment, then try again');
      }
      if (fresh || !qr) {
        clearMigrationOffer();
        const next = await startEncryptedMigrationOffer({
          db,
          senderIdentityId: activeIdentity.identityId,
          selfInstallationId: instance.installationId,
        });
        setQr(next);
        setStatus(
          'Show this QR to the new device. After they tap Confirm import, tap Approve when prompted here. Token lasts ~2 minutes for scan + key exchange.'
        );
      } else {
        const next = await refreshOfferQr({
          host: endpoint.host,
          port: endpoint.port,
          quicPort,
          quicCertFp,
        });
        if (next) setQr(next);
      }
    } catch (e) {
      setError(e instanceof Error ? e.message : 'Failed to prepare export');
    } finally {
      setBusy(false);
    }
  }, [activeIdentity, db, instance, lanAvailable, qr, startLanPresence]);

  const publishQrRef = useRef(publishQr);
  useEffect(() => {
    publishQrRef.current = publishQr;
  }, [publishQr]);

  useFocusEffect(useCallback(() => {
    const timer = setTimeout(() => { void publishQrRef.current(true); }, 0);
    return () => {
      clearTimeout(timer);
      clearMigrationOffer();
    };
  }, []));

  // Token TTL countdown; rotate only when expired (not every few seconds — that
  // races camera permission / scan UI and burns the token mid-scan).
  useEffect(() => {
    if (!qr) return;
    const tick = () => {
      const left = Math.max(0, Math.ceil((qr.tokenExp - Date.now()) / 1000));
      setSecondsLeft(left);
      if (left <= 0 && peerRef.current == null) {
        void publishQr(false);
      }
    };
    tick();
    const id = setInterval(tick, 1000);
    return () => clearInterval(id);
  }, [qr, publishQr]);

  useFocusEffect(useCallback(() => {
    if (!activeIdentity || !instance) return;
    setMigrationOfferListeners({
      onPeerHello: (peerId) => {
        peerRef.current = peerId;
        setLinkedPeerId(peerId);
        setStatus(`Linked with ${peerId.slice(0, 8)}… Waiting for them to tap Confirm import, then tap Approve here.`);
      },
      onConfirmRequest: (peerId) => {
        if (confirmingRef.current) return;
        confirmingRef.current = true;
        peerRef.current = peerId;
        Alert.alert(
          'Approve migration?',
          'The new device wants to pull all accounts and chat data from this phone. You must tap Approve to finish the transfer.',
          [
            {
              text: 'Deny',
              style: 'cancel',
              onPress: () => { void (async () => {
                confirmingRef.current = false;
                try {
                  if (Platform.OS === 'android') {
                    if (!hasNativeMigrationOfferApproval() || !(await denyNativeMigrationOffer(peerId))) {
                      throw new Error('Native migration denial is unavailable.');
                    }
                  } else {
                    const peerEp = getMigrationPeerEndpoint();
                    await sendSystemToPeer({
                      selfIdentityId: activeIdentity.identityId,
                      selfInstallationId: instance.installationId,
                      peerIdentityId: peerId,
                      prefix: SYS.migAbort,
                      body: { sessionId: qr?.sessionId, reason: 'denied' },
                      db: requireMigrationDatabase(db),
                      host: peerEp?.host,
                      port: peerEp?.port,
                    });
                  }
                  setStatus('Migration denied. Refresh QR to try again.');
                  peerRef.current = null;
                  setLinkedPeerId(null);
                } catch (e) {
                  setError(e instanceof Error ? e.message : 'Could not deny migration');
                  setStatus('Could not deny migration. Retry or refresh the QR code.');
                }
              })(); },
            },
            {
              text: 'Approve',
              style: 'default',
              onPress: () => {
                void (async () => {
                  try {
                    setStatus('Encrypting and sending snapshot…');
                    if (Platform.OS === 'android') {
                      if (!hasNativeMigrationOfferApproval() || !(await approveNativeMigrationOffer(peerId))) {
                        throw new Error('Native migration approval is unavailable.');
                      }
                    } else {
                      if (!qr) return;
                      const peerEp = getMigrationPeerEndpoint();
                      await sendSystemToPeer({
                        selfIdentityId: activeIdentity.identityId,
                        selfInstallationId: instance.installationId,
                        peerIdentityId: peerId,
                        prefix: SYS.migConfirmAck,
                        body: { sessionId: qr.sessionId },
                        db: requireMigrationDatabase(db),
                        host: peerEp?.host,
                        port: peerEp?.port,
                      });
                      await approveAndSendMigrationBlob({
                        db: requireMigrationDatabase(db),
                        peerIdentityId: peerId,
                        sessionId: qr.sessionId,
                        selfIdentityId: activeIdentity.identityId,
                        selfInstallationId: instance.installationId,
                      });
                    }
                    setStatus('Snapshot ready. Keep this screen open until the new device verifies every attachment and signs this device out.');
                  } catch (e) {
                    setError(e instanceof Error ? e.message : 'Transfer failed');
                    confirmingRef.current = false;
                  }
                })();
              },
            },
          ]
        );
      },
      onSourceRetired: () => {
        setStatus('New device confirmed the import. This device has signed out; old data remains for recovery.');
        // The protocol handler has already stopped native discovery. Also update
        // AppProvider's React state so the old device cannot appear "online" until
        // the next process restart.
        void stopLanPresence()
          .catch((e) => setError(e instanceof Error ? e.message : 'Could not stop LAN presence'))
          .finally(() => { void refresh(); });
      },
      onError: (message) => setError(message),
    });
  }, [activeIdentity, db, instance, qr, refresh, stopLanPresence]));

  // Android native owns the one-time token and builds the QR without crossing
  // the Expo bridge. iOS retains its existing JS QR implementation.
  const payload = qr && !('nativeQr' in qr) ? JSON.stringify(qr) : '';

  return (
    Platform.OS === 'android' ? <NativeHostedPage kind="migration" style={{ flex: 1 }} model={JSON.stringify({ palette: theme, title: 'Export · show QR', status: error ?? status, error: !!error, busy, qr: payload, nativeMigrationOfferSessionId: qr && 'nativeQr' in qr ? qr.sessionId : '', nativeMigrationOfferTokenExp: qr && 'nativeQr' in qr ? qr.tokenExp : 0, footer: qr ? `Token ${secondsLeft}s left · session ${qr.sessionId}${linkedPeerId ? ' · linked (AES session)' : ''}` : '', detail: !lanAvailable ? 'Native LAN is not linked — migration needs a custom Android build.' : '', actions: qr ? [{ id: 'refresh', label: 'Refresh QR', disabled: busy }] : [] })} onAction={({ nativeEvent }) => {
      if (nativeEvent.id === 'refresh' && !busy) { peerRef.current = null; setLinkedPeerId(null); confirmingRef.current = false; void publishQr(true); }
    }} /> : <ScrollView
      style={{ backgroundColor: theme.background }}
      contentInsetAdjustmentBehavior="automatic"
      contentContainerStyle={[styles.content, { paddingBottom: bottomInset }]}>
      <Text style={[styles.title, { color: theme.text, fontFamily: Fonts.rounded }]}>
        Export · show QR
      </Text>
      <Text style={{ color: theme.textSecondary, textAlign: 'center' }}>{status}</Text>

      {busy ? <ActivityIndicator color={theme.tint} /> : null}
      {error ? <Text style={{ color: theme.text }}>{error}</Text> : null}

      {qr ? (
        <>
          <View style={[styles.qrWrap, { backgroundColor: '#FFFFFF' }]}>
            <QRCode value={payload} size={240} />
          </View>
          <Text style={{ color: theme.textSecondary, fontSize: 12, textAlign: 'center' }}>
            Token {secondsLeft}s left · session {qr.sessionId}
            {linkedPeerId ? ' · linked (AES session)' : ''}
          </Text>
          {!lanAvailable ? (
            <Text style={{ color: theme.textSecondary, textAlign: 'center' }}>
              Native LAN is not linked — migration needs a custom Android build.
            </Text>
          ) : null}
          <AppButton
            title="Refresh QR"
            variant="secondary"
            onPress={() => {
              peerRef.current = null;
              setLinkedPeerId(null);
              confirmingRef.current = false;
              void publishQr(true);
            }}
          />
        </>
      ) : null}
    </ScrollView>
  );
}

const styles = StyleSheet.create({
  content: {
    padding: Spacing.four,
    alignItems: 'center',
    gap: Spacing.three,
  },
  title: {
    fontSize: 24,
    fontWeight: '700',
  },
  qrWrap: {
    padding: Spacing.three,
    borderRadius: 20,
  },
});
