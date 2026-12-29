import { AppAlert as Alert } from '@/components/app-alert';
import {router, Stack, useLocalSearchParams } from 'expo-router';
import { useEffect, useRef, useState } from 'react';
import ChatThreadModule from 'chat-thread';
import { NativeHostedPage } from '@/components/native-hosted-page';
import { useNativeDetail, type DetailParams } from '@/components/native-detail';
import { Platform, ActivityIndicator, StyleSheet, Text, View} from 'react-native';
import type { SQLiteDatabase } from 'expo-sqlite';

import { AppButton } from '@/components/ui';
import { Fonts, Spacing } from '@/constants/theme';
import { repo } from '@/db/repository';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { lanTransport } from '@/services/lan-transport';
import { sendSystemToPeer } from '@/services/lan-system';
import {
  ensureMigrationQuicPeer,
  pullAndImportMigrationV2,
  type MigrationImportOutcome,
  type MigrationImportProgress,
} from '@/services/migration';
import {
  clearImportSession,
  beginMigrationImportCrypto,
  openSealedMeta,
  sealMigrationImported,
  setImportSession,
  type MigrationMetaSummary,
  type MigrationOfferQrV2,
} from '@/services/migration-session';
import { SYS } from '@/services/system-protocol';

function requireMigrationDatabase(db: SQLiteDatabase | null): SQLiteDatabase {
  if (!db) throw new Error('Legacy migration storage is unavailable on this device.');
  return db;
}

type MigrationQrSession = Omit<MigrationOfferQrV2, 'token'> & { token?: string };

function ImportProgressBar({
  progress,
  color,
  trackColor,
}: {
  progress: number;
  color: string;
  trackColor: string;
}) {
  const pct = Math.max(0, Math.min(1, progress));
  return (
    <View style={[styles.progressTrack, { backgroundColor: trackColor }]}>
      <View style={[styles.progressFill, { width: `${pct * 100}%`, backgroundColor: color }]} />
    </View>
  );
}

function formatImportDoneMessage(result: MigrationImportOutcome): string {
  const base = `Imported ${result.identityCount} identities and ${result.messageCount} messages.`;
  if (result.activeNickname) {
    const usingImported = result.activeIdentityId &&
      result.importedIdentityIds.includes(result.activeIdentityId);
    return `${base}\n\n${usingImported ? 'Now using' : 'Still signed in as'} ${result.activeNickname}. Switch accounts anytime in Me → Settings → Account.`;
  }
  return base;
}

export default function MigrateImportScreenCore({ db, params: hostedParams }: {
  db: SQLiteDatabase | null; params?: DetailParams;
}) {
  const theme = useTheme();
  const { activeIdentity, instance, refresh, startLanPresence, createNewIdentity, completeMigrationTakeover } =
    useApp();
  const routeParams = useLocalSearchParams<{ ticket?: string; scanToken?: string }>();
  const params = hostedParams ?? routeParams;
  const detail = useNativeDetail();
  const startLanPresenceRef = useRef(startLanPresence);
  const refreshRef = useRef(refresh);
  const activeIdentityRef = useRef(activeIdentity);
  const instanceRef = useRef(instance);
  const createNewIdentityRef = useRef(createNewIdentity);
  const ranTicketRef = useRef<string | null>(null);
  const confirmRunningRef = useRef(false);
  const bootstrapIdentityIdRef = useRef<string | null>(null);
  const [status, setStatus] = useState('Preparing…');
  const [meta, setMeta] = useState<MigrationMetaSummary | null>(null);
  const [done, setDone] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [awaitConfirm, setAwaitConfirm] = useState(false);
  const [importResult, setImportResult] = useState<MigrationImportOutcome | null>(null);
  const [pendingTakeoverResult, setPendingTakeoverResult] = useState<MigrationImportOutcome | null>(null);
  const [progress, setProgress] = useState<MigrationImportProgress | null>(null);
  const [migrationSessionId, setMigrationSessionId] = useState('');
  const sessionRef = useRef<{
    qr: MigrationQrSession;
    aesKey: Uint8Array | null;
  } | null>(null);

  useEffect(() => {
    startLanPresenceRef.current = startLanPresence;
  }, [startLanPresence]);

  useEffect(() => {
    refreshRef.current = refresh;
  }, [refresh]);

  useEffect(() => {
    activeIdentityRef.current = activeIdentity;
  }, [activeIdentity]);

  useEffect(() => {
    instanceRef.current = instance;
  }, [instance]);

  useEffect(() => {
    createNewIdentityRef.current = createNewIdentity;
  }, [createNewIdentity]);

  useEffect(() => {
    const ticketRaw = params.ticket;
    const scanToken = params.scanToken;
    const ticketKey = scanToken ? `scan:${scanToken}` : ticketRaw;
    if (!ticketKey) return;
    // Strict re-renders / identity refresh must not restart the handshake
    // (clears helloAck waiters → Key exchange timed out).
    if (ranTicketRef.current === ticketKey) return;
    ranTicketRef.current = ticketKey;

    let cancelled = false;

    async function run() {
      let helloAckTimer: ReturnType<typeof setTimeout> | null = null;
      try {
        const ticketPayload = scanToken
          ? await (ChatThreadModule.previewScannedMigrationQr && ChatThreadModule.beginMigrationImportHandshakeFromScan
              ? ChatThreadModule.previewScannedMigrationQr(scanToken)
              : ChatThreadModule.consumeScannedMigrationQr(scanToken))
          : ticketRaw!;
        const parsed = JSON.parse(ticketPayload) as MigrationQrSession;
        if (parsed.kind !== 'migration') throw new Error('Invalid migration ticket');

        // Legacy v1 copied the identity without retiring the source and omitted
        // local attachment bytes. Do not silently create a second active copy.
        if (!('v' in parsed) || parsed.v !== 2) {
          throw new Error('This migration QR is obsolete. Update the old device and scan a new QR.');
        }

        const qr = parsed;
        let identity = activeIdentityRef.current;
        let inst = instanceRef.current;
        const createdBootstrapIdentity = !identity;
        if (!identity) {
          await createNewIdentityRef.current('This device', undefined, true);
          await refreshRef.current();
          identity = activeIdentityRef.current;
          inst = instanceRef.current;
        } else if (!inst) {
          // Refresh missing installation metadata without creating a second
          // identity for a device that already has one.
          await refreshRef.current();
          identity = activeIdentityRef.current;
          inst = instanceRef.current;
        }
        if (!identity || !inst) {
          throw new Error('Could not prepare this device for import');
        }
        if (createdBootstrapIdentity) {
          bootstrapIdentityIdRef.current = identity.identityId;
        } else {
          const bootstrapId = await repo.getSetting(db, 'migrationBootstrapIdentityId');
          if (bootstrapId === identity.identityId) bootstrapIdentityIdRef.current = bootstrapId;
        }
        const quicPort =
          typeof qr.quicPort === 'number' && qr.quicPort > 0 ? qr.quicPort : qr.port;
        const quicCertFp = (qr.quicCertFp ?? '').trim().toLowerCase();
        if (quicPort <= 0 || !quicCertFp) {
          throw new Error('QR missing QUIC pin — refresh the QR on the old phone');
        }
        if (Date.now() > qr.tokenExp) {
          throw new Error('QR token expired — ask the other phone to refresh the QR');
        }
        setStatus('Connecting QUIC…');
        const lanBoot = lanTransport.isNativeAvailable()
          ? startLanPresenceRef.current().catch(() => undefined)
          : Promise.resolve();
        if (cancelled) return;

        await Promise.all([
          lanBoot,
          ensureMigrationQuicPeer({
            peerIdentityId: qr.senderIdentityId,
            host: qr.host,
            quicPort,
            quicCertFp,
          }),
        ]);
        if (cancelled) return;

        setStatus('Exchanging keys over LAN…');
        const waitForHelloAck = (aesKey: Uint8Array | null) => new Promise<{ payload: string; nativeSummary: boolean }>((resolve, reject) => {
          helloAckTimer = setTimeout(() => reject(new Error('Key exchange timed out')), 20_000);
          setImportSession({
            sessionId: qr.sessionId,
            aesKey,
            peerIdentityId: qr.senderIdentityId,
            waiters: {
              onHelloAck: (payload, nativeSummary = false) => {
                if (helloAckTimer) clearTimeout(helloAckTimer);
                helloAckTimer = null;
                resolve({ payload, nativeSummary });
              },
              onAbort: (reason) => {
                if (helloAckTimer) clearTimeout(helloAckTimer);
                helloAckTimer = null;
                reject(new Error(reason || 'Migration aborted'));
              },
            },
          });
        });

        let sealedMeta: string;
        let nativeSummary = false;
        const nativeScannedHandshake = Platform.OS === 'android' && !!scanToken &&
          !!ChatThreadModule.beginMigrationImportHandshakeFromScan;
        if (Platform.OS === 'android') {
          if (!nativeScannedHandshake && !ChatThreadModule.beginMigrationImportHandshake) {
            throw new Error('Native migration handshake is unavailable.');
          }
          sessionRef.current = { qr, aesKey: null };
          setMigrationSessionId(qr.sessionId);
          const helloAck = waitForHelloAck(null);
          const [, helloAckResult] = await Promise.all([
            nativeScannedHandshake
              ? ChatThreadModule.beginMigrationImportHandshakeFromScan!(scanToken!)
              : ChatThreadModule.beginMigrationImportHandshake!(JSON.stringify({
                  sessionId: qr.sessionId,
                  peerIdentityId: qr.senderIdentityId,
                  token: qr.token ?? '',
                  tokenExp: qr.tokenExp,
                  exporterPublicKey: qr.transPubKeyA,
                  host: qr.host,
                  port: qr.port,
                  quicPort: qr.quicPort ?? qr.port,
                  quicCertFp: qr.quicCertFp ?? '',
                })),
            helloAck,
          ]);
          sealedMeta = helloAckResult.payload;
          nativeSummary = helloAckResult.nativeSummary;
        } else {
          if (!qr.token) throw new Error('Migration QR secret is unavailable');
          let replyEndpoint = await lanTransport.getLocalEndpoint();
          for (let i = 0; i < 20 && (!replyEndpoint?.host || !(replyEndpoint.port > 0)); i += 1) {
            await new Promise((r) => setTimeout(r, 250));
            replyEndpoint = await lanTransport.getLocalEndpoint();
          }
          if (!replyEndpoint?.host || !(replyEndpoint.port > 0)) {
            throw new Error('LAN endpoint not ready on this device');
          }
          const migrationCrypto = await beginMigrationImportCrypto(qr.sessionId, qr.transPubKeyA, qr.senderIdentityId);
          sessionRef.current = { qr, aesKey: migrationCrypto.aesKey };
          setMigrationSessionId(qr.sessionId);
          const helloAck = waitForHelloAck(migrationCrypto.aesKey);
          await sendSystemToPeer({
            selfIdentityId: identity.identityId,
            selfInstallationId: inst.installationId,
            peerIdentityId: qr.senderIdentityId,
            prefix: SYS.migHello,
            body: {
              sessionId: qr.sessionId,
              token: qr.token,
              transPubKeyB: migrationCrypto.publicKey,
              replyHost: replyEndpoint.host,
              replyPort: replyEndpoint.port,
            },
            db: requireMigrationDatabase(db),
            host: qr.host,
            port: qr.port,
          });
          const helloAckResult = await helloAck;
          sealedMeta = helloAckResult.payload;
          nativeSummary = helloAckResult.nativeSummary;
        }
        if (helloAckTimer) clearTimeout(helloAckTimer);
        helloAckTimer = null;
        const aesKey = sessionRef.current?.aesKey ?? null;
        const summary = nativeSummary
          ? JSON.parse(sealedMeta) as MigrationMetaSummary
          : await openSealedMeta(aesKey, sealedMeta, qr.sessionId);
        if (cancelled) return;
        setMeta(summary);
        setAwaitConfirm(true);
        setStatus(
          'Review the summary, then tap Confirm import. After that, the old phone must tap Approve on its export screen.'
        );
      } catch (e) {
        if (helloAckTimer) clearTimeout(helloAckTimer);
        clearImportSession();
        if (!cancelled) {
          setError(e instanceof Error ? e.message : 'Import failed');
        }
      }
    }

    void run();
    return () => {
      // Do not set cancelled here. Identity/LAN refresh remounts this effect while
      // ranTicketRef blocks a restart — cancelling would leave "Connecting…" with no error.
    };
  }, [db, params.scanToken, params.ticket]);

  async function confirmSourceRetired(result: MigrationImportOutcome) {
    if (!sessionRef.current) {
      throw new Error('Migration session is no longer available');
    }
    const nativeProofSend = Platform.OS === 'android' && !!ChatThreadModule.sendMigrationImportedProofNative;
    if (Platform.OS === 'android' && !nativeProofSend) throw new Error('Native migration proof sender is unavailable.');
    if (!nativeProofSend && (!activeIdentity || !instance)) {
      throw new Error('Migration session is no longer available');
    }
    const { qr, aesKey } = sessionRef.current;
    let timeout: ReturnType<typeof setTimeout> | null = null;
    const retired = new Promise<void>((resolve, reject) => {
      timeout = setTimeout(
        () => reject(new Error('Import saved, but old device retirement was not confirmed. Keep both phones open and retry.')),
        30_000
      );
      setImportSession({
        sessionId: qr.sessionId,
        aesKey,
        peerIdentityId: qr.senderIdentityId,
        waiters: {
          onRetired: () => { if (timeout) clearTimeout(timeout); resolve(); },
          onAbort: (reason) => { if (timeout) clearTimeout(timeout); reject(new Error(reason)); },
        },
      });
    });
    try {
      if (nativeProofSend) {
        await ChatThreadModule.sendMigrationImportedProofNative!();
      } else {
        await sendSystemToPeer({
          selfIdentityId: activeIdentity!.identityId,
          selfInstallationId: instance!.installationId,
          peerIdentityId: qr.senderIdentityId,
          prefix: SYS.migImported,
          body: {
            sessionId: qr.sessionId,
            sealedProof: await sealMigrationImported(aesKey, qr.sessionId),
          },
          db: requireMigrationDatabase(db),
          host: qr.host,
          port: qr.port,
        });
      }
      await retired;
    } catch (error) {
      if (timeout) clearTimeout(timeout);
      clearImportSession();
      throw error;
    }
    let switched = false;
    if (result.preferredImportedIdentityId) {
      try {
        await completeMigrationTakeover(result.preferredImportedIdentityId, bootstrapIdentityIdRef.current, result.importedIdentityIds);
        switched = true;
      } catch {
        // The import and old-device retirement are complete. The account
        // remains available in Me → Settings for manual activation.
        await refresh();
      }
    } else {
      await refresh();
    }
    setPendingTakeoverResult(null);
    const preferredNicknameIndex = result.preferredImportedIdentityId
      ? result.importedIdentityIds.indexOf(result.preferredImportedIdentityId)
      : -1;
    const preferredNickname = preferredNicknameIndex >= 0
      ? result.importedNicknames[preferredNicknameIndex] ?? null
      : null;
    const completedResult = { ...result,
      activeIdentityId: switched ? result.preferredImportedIdentityId : result.activeIdentityId,
      activeNickname: switched ? preferredNickname ?? result.activeNickname : result.activeNickname };
    setImportResult(completedResult);
    setStatus(formatImportDoneMessage(completedResult));
    setDone(true);
  }

  useEffect(() => {
    return () => {
      clearImportSession();
      ranTicketRef.current = null;
    };
  }, [params.scanToken, params.ticket]);

  async function onConfirm() {
    if (confirmRunningRef.current || !activeIdentity || !instance || !sessionRef.current) return;
    confirmRunningRef.current = true;
    const { qr, aesKey } = sessionRef.current;
    setAwaitConfirm(false);
    setProgress({
      phase: 'pull',
      fraction: 0,
      label: 'Waiting for the old device to approve…',
    });
    setStatus(
      'Waiting for the old device to tap Approve on its export QR screen. Keep both phones on the same Wi‑Fi.'
    );
    try {
      const ready = new Promise<{
        fileId: string;
        fileTicket?: string;
        fileName: string;
        fileSize: number;
        fileHash: string;
        localUri?: string;
      }>((resolve, reject) => {
        let timeoutMs = 120_000;
        let t = setTimeout(() => reject(new Error('Timed out waiting for approval or bundle transfer')), timeoutMs);
        const resetTimeout = (nextMs: number) => {
          clearTimeout(t);
          timeoutMs = nextMs;
          t = setTimeout(() => reject(new Error('Timed out waiting for approval or bundle transfer')), timeoutMs);
        };
        setImportSession({
          sessionId: qr.sessionId,
          aesKey,
          peerIdentityId: qr.senderIdentityId,
          waiters: {
            onConfirmAck: () => {
              resetTimeout(30 * 60_000);
              setStatus('Approved — preparing encrypted snapshot…');
            },
            onPullStarted: () => {
              resetTimeout(30 * 60_000);
              if (Platform.OS !== 'android') setStatus('Downloading encrypted snapshot…');
            },
            onProgress: (bytesTransferred, totalBytes) => {
              resetTimeout(120_000);
              if (Platform.OS === 'android') return;
              const fraction = totalBytes > 0 ? Math.min(1, bytesTransferred / totalBytes) : 0;
              setProgress({
                phase: 'pull',
                fraction: fraction * 0.72,
                label: totalBytes > 0 ? `Downloading… ${Math.round(fraction * 100)}%` : 'Downloading encrypted snapshot…',
                bytesTransferred,
                totalBytes: totalBytes > 0 ? totalBytes : undefined,
              });
              setStatus(totalBytes > 0 ? `Downloading… ${Math.round(fraction * 100)}%` : 'Downloading encrypted snapshot…');
            },
            onReady: (ticket) => {
              clearTimeout(t);
              resolve(ticket);
            },
            onAbort: (reason) => {
              clearTimeout(t);
              reject(new Error(reason || 'Denied'));
            },
          },
        });
      });

      if (Platform.OS === 'android') {
        if (!ChatThreadModule.sendMigrationConfirmRequestNative) throw new Error('Native migration approval request is unavailable.');
        await ChatThreadModule.sendMigrationConfirmRequestNative();
      } else {
        await sendSystemToPeer({
          selfIdentityId: activeIdentity.identityId,
          selfInstallationId: instance.installationId,
          peerIdentityId: qr.senderIdentityId,
          prefix: SYS.migConfirmReq,
          body: { sessionId: qr.sessionId },
          db: requireMigrationDatabase(db),
          host: qr.host,
          port: qr.port,
        });
      }

      const ticket = await ready;
      setStatus('Pulling encrypted snapshot…');
      const result = await pullAndImportMigrationV2({
        db,
        sessionId: qr.sessionId,
        aesKey,
        fileId: ticket.fileId,
        fileTicket: ticket.fileTicket,
        pulledUri: ticket.localUri,
        fileHash: ticket.fileHash,
        host: qr.host,
        port: qr.port,
        quicPort:
          typeof qr.quicPort === 'number' && qr.quicPort > 0 ? qr.quicPort : qr.port,
        quicCertFp: (qr.quicCertFp ?? '').trim().toLowerCase(),
        peerIdentityId: qr.senderIdentityId,
        fileSize: ticket.fileSize,
        onProgress: (p) => {
          if (Platform.OS === 'android') return;
          setProgress(p);
          setStatus(p.label);
        },
      });
      setPendingTakeoverResult(result);
      setStatus('Import saved. Waiting for old device to retire…');
      await confirmSourceRetired(result);
      setProgress({
        phase: 'done',
        fraction: 1,
        label: 'Import complete',
      });
    } catch (e) {
      setError(e instanceof Error ? e.message : 'Import failed');
      setProgress(null);
    } finally {
      clearImportSession();
    }
  }

  function finishImportNavigation() {
    if (detail) { detail.handoff('/(tabs)/me'); return; }
    if (router.canDismiss()) {
      router.dismissAll();
    } else if (router.canGoBack()) {
      router.back();
    }
    router.replace('/(tabs)/me');
  }

  async function openAfterImport() {
    await refresh();
    finishImportNavigation();
  }

  useEffect(() => {
    if (!done || !importResult) return;
    const t = setTimeout(() => {
      void openAfterImport();
    }, 1200);
    return () => clearTimeout(t);
    // eslint-disable-next-line react-hooks/exhaustive-deps -- run once when import completes
  }, [done, importResult]);

  const displayError = error ?? (params.ticket || params.scanToken ? null : 'Missing migration ticket');
  const showSpinner = !done && !displayError && !awaitConfirm && !progress;
  const showBar = !!progress && !done && !displayError;

  return (
    <>
      {!detail && <Stack.Screen
        options={{
          title: 'Import migration',
          gestureEnabled: !progress && !awaitConfirm,
        }}
      />}
    {Platform.OS === 'android' ? <NativeHostedPage kind="migration" style={{ flex: 1 }} model={JSON.stringify({ palette: theme, title: 'Import migration', migrationSessionId, status: displayError ?? status, error: !!displayError, busy: showSpinner,
      backGuardAction: !done && !displayError ? (progress ? 'cancel-transfer' : 'cancel') : '',
      detail: meta && awaitConfirm ? `${meta.identityCount} identities · ${meta.contactCount} contacts · ${meta.groupCount} groups · ${meta.messageCount} messages\n${meta.attachmentCount ?? 0} locally available attachments will be copied and verified.${(meta.unavailableAttachmentCount ?? 0) > 0 ? ` ${meta.unavailableAttachmentCount} unavailable or unfinished attachments cannot be copied.` : ''}${meta.nicknameSample.length ? `\nIncludes: ${meta.nicknameSample.join(', ')}` : ''}` : '',
      actions: [...(meta && awaitConfirm ? [{ id: 'confirm', label: 'Confirm import' }, { id: 'cancel', label: 'Cancel' }] : []), ...(showBar ? [{ id: 'cancel-transfer', label: 'Cancel' }] : []), ...(done ? [{ id: 'done', label: 'Done' }] : []), ...(displayError ? [{ id: pendingTakeoverResult ? 'retry' : 'close', label: pendingTakeoverResult ? 'Retry sign-out' : 'Close' }] : [])],
    })} onAction={({ nativeEvent }) => {
      const action = nativeEvent.id;
      if (action === 'confirm') void onConfirm();
      else if (action === 'done') void openAfterImport();
      else if (action === 'retry' && pendingTakeoverResult) { setError(null); void confirmSourceRetired(pendingTakeoverResult).catch((e) => setError(e instanceof Error ? e.message : 'Old device sign-out unconfirmed')); }
      else if (action === 'close') Alert.alert('Import not completed', [displayError, '', 'Keep both phones open and scan a fresh QR to retry.'].join('\n'), [{ text: 'OK', onPress: () => { if (detail) detail.close(); else router.back(); } }]);
      else if (action === 'cancel' || action === 'cancel-transfer') Alert.alert('Cancel import?', action === 'cancel-transfer' ? 'Migration is still in progress. If you leave now, nothing will be saved on this phone.' : undefined, [{ text: 'Keep waiting', style: 'cancel' }, { text: 'Cancel import', style: 'destructive', onPress: () => { if (action === 'cancel-transfer') clearImportSession(); if (detail) detail.close(); else router.back(); } }]);
    }} /> : <View style={[styles.center, { backgroundColor: theme.background }]}>
      <Text style={[styles.title, { color: theme.text, fontFamily: Fonts.rounded }]}>
        Import migration
      </Text>
      {showSpinner ? <ActivityIndicator color={theme.tint} /> : null}
      {showBar ? (
        <View style={styles.progressBox}>
          <ImportProgressBar
            progress={progress.fraction}
            color={theme.tint}
            trackColor={theme.border}
          />
          <Text style={{ color: theme.textSecondary, fontSize: 12, textAlign: 'center' }}>
            {Math.round(progress.fraction * 100)}%
            {progress.totalBytes && progress.bytesTransferred != null
              ? ` · ${(progress.bytesTransferred / 1024).toFixed(0)} / ${(progress.totalBytes / 1024).toFixed(0)} KB`
              : ''}
          </Text>
        </View>
      ) : null}
      <Text style={{ color: theme.textSecondary, textAlign: 'center', paddingHorizontal: 24 }}>
        {displayError ?? status}
      </Text>
      {meta && awaitConfirm ? (
        <View style={styles.metaBox}>
          <Text style={{ color: theme.text, textAlign: 'center' }}>
            {meta.identityCount} identities · {meta.contactCount} contacts · {meta.groupCount}{' '}
            groups · {meta.messageCount} messages
          </Text>
          <Text style={{ color: theme.textSecondary, textAlign: 'center', marginTop: 6 }}>
            {meta.attachmentCount ?? 0} locally available attachments will be copied and verified.
            {(meta.unavailableAttachmentCount ?? 0) > 0
              ? ` ${meta.unavailableAttachmentCount} unavailable or unfinished attachments cannot be copied.`
              : ''}
          </Text>
          {meta.nicknameSample.length > 0 ? (
            <Text style={{ color: theme.textSecondary, textAlign: 'center', marginTop: 6 }}>
              Includes: {meta.nicknameSample.join(', ')}
            </Text>
          ) : null}
          <AppButton title="Confirm import" onPress={() => void onConfirm()} />
          <AppButton
            title="Cancel"
            variant="ghost"
            onPress={() => {
              Alert.alert('Cancel import?', undefined, [
                { text: 'Keep waiting', style: 'cancel' },
                {
                  text: 'Cancel',
                  style: 'destructive',
                  onPress: () => router.back(),
                },
              ]);
            }}
          />
        </View>
      ) : null}
      {showBar ? (
        <AppButton
          title="Cancel"
          variant="ghost"
          onPress={() => {
            Alert.alert(
              'Cancel import?',
              'Migration is still in progress. If you leave now, nothing will be saved on this phone.',
              [
                { text: 'Keep waiting', style: 'cancel' },
                {
                  text: 'Cancel import',
                  style: 'destructive',
                  onPress: () => {
                    clearImportSession();
                    router.back();
                  },
                },
              ]
            );
          }}
        />
      ) : null}
      {done ? (
        <AppButton title="Done" onPress={() => void openAfterImport()} />
      ) : null}
      {displayError ? (
        pendingTakeoverResult ? (
          <AppButton
            title="Retry sign-out"
            variant="secondary"
            onPress={() => {
              setError(null);
              void confirmSourceRetired(pendingTakeoverResult).catch((e) => {
                setError(e instanceof Error ? e.message : 'Old device sign-out unconfirmed');
              });
            }}
          />
        ) : (
          <AppButton
            title="Close"
            variant="ghost"
            onPress={() => {
              Alert.alert(
                'Import not completed',
                [displayError, '', 'Keep both phones open and scan a fresh QR to retry.'].join('\n'),
                [{ text: 'OK', onPress: () => router.back() }]
              );
            }}
          />
        )
      ) : null}
    </View>}
    </>
  );
}

const styles = StyleSheet.create({
  center: {
    flex: 1,
    alignItems: 'center',
    justifyContent: 'center',
    gap: Spacing.three,
  },
  title: {
    fontSize: 22,
    fontWeight: '700',
  },
  metaBox: {
    paddingHorizontal: 24,
    gap: Spacing.two,
    width: '100%',
    maxWidth: 360,
  },
  progressBox: {
    width: '80%',
    maxWidth: 320,
    gap: 8,
  },
  progressTrack: {
    height: 8,
    borderRadius: 4,
    overflow: 'hidden',
  },
  progressFill: {
    height: 8,
    borderRadius: 4,
  },
});
