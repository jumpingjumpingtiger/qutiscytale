import { useNativeDetail } from '@/components/native-detail';
import { NativeHostedPage } from '@/components/native-hosted-page';
import { AppAlert as Alert } from '@/components/app-alert';
import {useCallback, useEffect, useRef, useState, type ReactNode } from 'react';
import {
  FlatList, Linking, Platform, StyleSheet, Text, View} from 'react-native';
import { InteractionPressable as Pressable } from '@/components/interaction-pressable';
import { router, Stack, useFocusEffect, useLocalSearchParams, type Href } from 'expo-router';
import { Directory, File, Paths } from 'expo-file-system';
import * as FileSystemLegacy from 'expo-file-system/legacy';
import type { SQLiteDatabase } from 'expo-sqlite';
import { GestureHandlerRootView, Swipeable } from 'react-native-gesture-handler';

import { ListRow } from '@/components/list-row';
import {
  BroadcastIcon,
  ChevronDownIcon,
  DownloadIcon,
  HelpCircleIcon,
  OpenExternalIcon,
  QrCodeIcon,
  SaveToDeviceIcon,
  ScanIcon,
  ShareIcon,
} from '@/components/qr-icons';
import { AppButton, EmptyState } from '@/components/ui';
import { Spacing } from '@/constants/theme';
import { repo } from '@/db/repository';
import { useBottomSafePadding } from '@/hooks/use-bottom-safe-padding';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { pickAndAnnounceFile, pullRemoteFile, removeFileAnnouncement } from '@/services/files';
import { lanTransport } from '@/services/lan-transport';
import { PEER_DISCOVERY_ONLINE_MS, PEER_INBOUND_TRAFFIC_MS } from '@/services/channel-online';
import type { FileAnnouncement } from '@/types/models';
import { readFilesScreenSnapshot, warmFilesScreenSnapshot } from '@/utils/files-screen-snapshot';

function PullProgressBar({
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

function FileActionIcon({
  label,
  icon,
  onPress,
  disabled,
  tint,
}: {
  label: string;
  icon: ReactNode;
  onPress: () => void;
  disabled?: boolean;
  tint: string;
}) {
  return (
    <Pressable
      accessibilityRole="button"
      accessibilityLabel={label}
      disabled={disabled}
      onPress={onPress}
      android_ripple={{ color: 'transparent' }}
      style={[
        styles.actionIconBtn,
        {
          opacity: disabled ? 0.45 : 1,
        },
      ]}>
      {icon}
      <Text style={[styles.actionIconLabel, { color: tint }]} numberOfLines={1}>
        {label}
      </Text>
    </Pressable>
  );
}

function formatSizeKb(bytes: number): string {
  return `${(Math.max(0, bytes) / 1024).toFixed(1)} KB`;
}

/** Same subtitle shape for announce + pulled rows. */
function fileSubtitle(item: FileAnnouncement, isMine: boolean): string {
  const size = formatSizeKb(item.fileSize);
  if (isMine) {
    return `Shared by you · ${item.status} · ${size}`;
  }
  if (item.status === 'completed' && item.localUri) {
    return `Downloaded · ${size}`;
  }
  if (item.status === 'downloading') {
    return `Downloading · ${size}`;
  }
  if (item.status === 'failed') {
    return `Failed · ${size}`;
  }
  if (item.status === 'expired') {
    return `Expired · ${size}`;
  }
  return `Available · ${item.status} · ${size}`;
}

function shareableUri(localUri: string): string {
  try {
    const f = new File(localUri);
    // Android viewers prefer content:// for Linking.openURL.
    if (Platform.OS === 'android' && f.contentUri) {
      return f.contentUri;
    }
  } catch {
    // fall through
  }
  return localUri;
}

function sanitizeShareName(fileName: string): string {
  const trimmed = fileName.trim() || 'shared-file';
  const safe = trimmed.replace(/[^\w.\- ()[\]]+/g, '_').slice(0, 120);
  return safe || 'shared-file';
}

function mimeFromFileName(fileName: string): string {
  const lower = fileName.toLowerCase();
  if (lower.endsWith('.png')) return 'image/png';
  if (lower.endsWith('.jpg') || lower.endsWith('.jpeg')) return 'image/jpeg';
  if (lower.endsWith('.gif')) return 'image/gif';
  if (lower.endsWith('.webp')) return 'image/webp';
  if (lower.endsWith('.pdf')) return 'application/pdf';
  if (lower.endsWith('.txt')) return 'text/plain';
  if (lower.endsWith('.json')) return 'application/json';
  if (lower.endsWith('.zip')) return 'application/zip';
  if (lower.endsWith('.mp4')) return 'video/mp4';
  if (lower.endsWith('.mp3')) return 'audio/mpeg';
  return 'application/octet-stream';
}

function mimeForShare(uri: string, fileName: string): string {
  try {
    const t = new File(uri).type;
    if (t) return t;
  } catch {
    // fall through
  }
  return mimeFromFileName(fileName);
}

/** Staging copy for non-native share fallbacks only. */
function prepareShareableFile(uri: string, fileName: string): { uri: string; mimeType: string; fileName: string } {
  const safeName = sanitizeShareName(fileName);
  const src = new File(uri);
  const dir = new Directory(Paths.cache, 'share');
  if (!dir.exists) {
    dir.create({ intermediates: true, idempotent: true });
  }
  const uniqueName = `s-${Date.now()}-${safeName}`;
  const dest = new File(dir, uniqueName);
  if (dest.exists) dest.delete();
  src.copy(dest);
  // Some expo File.size getters report 0 right after copy — prefer exists + native re-stage.
  if (!dest.exists) {
    throw new Error('Share copy failed — file is empty or missing');
  }
  const mimeType = dest.type || mimeFromFileName(safeName);
  return { uri: dest.uri, mimeType, fileName: safeName };
}

/** expo-sharing only accepts file:// (it wraps FileProvider itself). */
function fileUrlForSharing(localUri: string): string {
  if (localUri.startsWith('file://') || localUri.startsWith('content://')) {
    // Never pass content:// into Sharing.shareAsync — it rejects non-file schemes.
    if (localUri.startsWith('content://')) {
      try {
        return new File(localUri).uri;
      } catch {
        return localUri;
      }
    }
    return localUri;
  }
  if (localUri.startsWith('/')) return `file://${localUri}`;
  return localUri;
}

async function openLocalFile(uri: string, fileName: string) {
  if (Platform.OS === 'android' && lanTransport.canOpenFileNatively()) {
    try {
      await lanTransport.openFile({ uri, mimeType: mimeForShare(uri, fileName), fileName });
      return;
    } catch {
      await shareLocalFile(uri, fileName);
      return;
    }
  }
  const target = shareableUri(uri);
  try {
    const can = await Linking.canOpenURL(target);
    if (can) {
      await Linking.openURL(target);
      return;
    }
  } catch {
    // fall through to share sheet
  }
  await shareLocalFile(uri, fileName);
}

async function shareLocalFile(uri: string, fileName: string) {
  const shareTitle = 'Share file';
  const mimeType = mimeForShare(uri, fileName);
  const safeName = sanitizeShareName(fileName);
  // Native shareFile stages under cache itself — avoid a brittle JS copy first.
  if (Platform.OS === 'android' && lanTransport.canShareFileNatively()) {
    // Once the current Android binary owns staging and URI grants, surface its
    // failure instead of silently copying the same file through JS fallback IO.
    await lanTransport.shareFile({
      uri,
      mimeType,
      title: shareTitle,
      fileName: safeName,
    });
    return;
  }
  const prepared = prepareShareableFile(uri, fileName);
  const fileUrl = fileUrlForSharing(prepared.uri);
  const Sharing = await import('expo-sharing');
  if (await Sharing.isAvailableAsync()) {
    await Sharing.shareAsync(fileUrl, { mimeType: prepared.mimeType, dialogTitle: shareTitle });
    return;
  }
  const { Share } = await import('react-native');
  await Share.share({ url: fileUrl, title: shareTitle });
}

/**
 * Save into public storage (gallery for images, Downloads for other files).
 * Share stays app-private; only Save writes to MediaStore.
 */
async function saveToPublicDocs(uri: string, fileName: string): Promise<string> {
  const safeName = fileName.replace(/[^\w.\- ()[\]]+/g, '_').slice(0, 120) || 'file.bin';
  const mime = mimeForShare(uri, safeName);

  if (Platform.OS === 'android' && lanTransport.canSavePublicFileNatively()) {
    const saved = await lanTransport.savePublicFile({
      uri,
      mimeType: mime,
      fileName: safeName,
    });
    return saved.uri;
  }

  const src = new File(uri);
  if (Platform.OS === 'android' && FileSystemLegacy.StorageAccessFramework) {
    const perm = await FileSystemLegacy.StorageAccessFramework.requestDirectoryPermissionsAsync();
    if (!perm.granted) {
      throw new Error('Folder permission denied');
    }
    const destUri = await FileSystemLegacy.StorageAccessFramework.createFileAsync(
      perm.directoryUri,
      safeName,
      mime
    );
    const bytes = await src.base64();
    await FileSystemLegacy.writeAsStringAsync(destUri, bytes, {
      encoding: FileSystemLegacy.EncodingType.Base64,
    });
    return destUri;
  }

  const dir = new Directory(Paths.document, 'LanLocalChat');
  if (!dir.exists) {
    dir.create({ intermediates: true, idempotent: true });
  }
  const dest = new File(dir, safeName);
  if (dest.exists) dest.delete();
  src.copy(dest);
  return dest.uri;
}

export default function FilesScreenCore({ db, hostedAutoPull }: { db: SQLiteDatabase | null; hostedAutoPull?: string }) {
  const theme = useTheme();
  const detail = useNativeDetail();
  const params = useLocalSearchParams<{ autoPull?: string; source?: string }>();
  const source = detail ? 'me' : params.source;
  const autoPull = hostedAutoPull ?? (detail ? undefined : params.autoPull);
  const { activeIdentity, discoveredPeers, startLanPresence, lanAvailable, lanPresenceActive } =
    useApp();
  const bottomInset = useBottomSafePadding(Spacing.three);
  const [files, setFiles] = useState<FileAnnouncement[]>(() => Platform.OS === 'android' ? [] : readFilesScreenSnapshot());
  const [busyId, setBusyId] = useState<string | null>(null);
  const [actionBusyId, setActionBusyId] = useState<string | null>(null);
  const [progressById, setProgressById] = useState<Record<string, number>>({});
  const [expandedFileId, setExpandedFileId] = useState<string | null>(null);
  const [nativeExpandCommand, setNativeExpandCommand] = useState({ fileId: '', sequence: 0 });
  const ownerIdentityId = activeIdentity?.identityId;
  const autoPullStartedRef = useRef<string | null>(null);
  const downloadingIdsRef = useRef(new Set<string>());

  const load = useCallback(async () => {
    if (Platform.OS === 'android') return;
    const rows = await warmFilesScreenSnapshot(db);
    setFiles((previous) =>
      previous.length === rows.length && previous.every((item, index) =>
        item.fileId === rows[index].fileId &&
        item.status === rows[index].status &&
        item.localUri === rows[index].localUri
      ) ? previous : rows
    );
  }, [db]);

  useEffect(() => {
    if (Platform.OS === 'android') return;
    let cancelled = false;
    void warmFilesScreenSnapshot(db).then((rows) => {
      if (!cancelled) setFiles(rows);
    }).catch(() => undefined);
    return () => { cancelled = true; };
  }, [db]);

  useEffect(() => {
    try {
      const unsub = lanTransport.onFileProgress(({ fileId, bytesTransferred, totalBytes }) => {
        if (!(totalBytes > 0)) return;
        if (!downloadingIdsRef.current.has(fileId)) return;
        setProgressById((prev) => ({
          ...prev,
          [fileId]: Math.min(1, bytesTransferred / totalBytes),
        }));
      });
      return () => {
        try {
          unsub();
        } catch {
          // ignore
        }
      };
    } catch {
      return undefined;
    }
  }, []);

  const downloadFile = useCallback(
    async (file: FileAnnouncement) => {
      const peer = Platform.OS === 'android' ? undefined : discoveredPeers.find((p) => p.identityId === file.senderIdentityId);
      const nativePeerOnline = Platform.OS === 'android' && lanTransport.isPeerRecentlyLive(
        file.senderIdentityId, Date.now(), PEER_DISCOVERY_ONLINE_MS, PEER_INBOUND_TRAFFIC_MS,
      ) === true;
      const quicPort = file.pullQuicPort ?? 0;
      const quicCertFp = (file.pullQuicCertFp ?? '').trim().toLowerCase();
      const pinHost = file.pullHost?.trim() ?? '';
      const host = pinHost || peer?.host || '';
      const port =
        quicPort > 0 ? quicPort : peer && peer.port > 0 ? peer.port : file.pullPort ?? 0;
      const pinnedEndpoint = !!pinHost && quicPort > 0 && !!quicCertFp;
      if (Platform.OS === 'android' ? !nativePeerOnline && !pinnedEndpoint : !host || !(port > 0)) {
        Alert.alert(
          'Sender offline',
          'The announcer must be on the same LAN and discoverable, or scan a QR with QUIC endpoint pins.'
        );
        return;
      }
      if (lanAvailable && !lanPresenceActive) {
        await startLanPresence().catch(() => undefined);
      }
      setBusyId(file.fileId);
      downloadingIdsRef.current.add(file.fileId);
      setProgressById((prev) => ({ ...prev, [file.fileId]: 0 }));
      try {
        await pullRemoteFile({
          db,
          file,
          activeIdentityId: ownerIdentityId,
          host,
          port,
          quicCertFp: quicCertFp || undefined,
        });
        if (Platform.OS === 'android') {
          setNativeExpandCommand((previous) => ({ fileId: file.fileId, sequence: previous.sequence + 1 }));
        } else {
          await load();
          setExpandedFileId(file.fileId);
        }
      } catch (error) {
        Alert.alert('Download failed', error instanceof Error ? error.message : 'Unknown error');
        if (Platform.OS !== 'android') await load();
      } finally {
        downloadingIdsRef.current.delete(file.fileId);
        setBusyId(null);
        setProgressById((prev) => {
          const next = { ...prev };
          delete next[file.fileId];
          return next;
        });
      }
    },
    [db, discoveredPeers, lanAvailable, lanPresenceActive, load, ownerIdentityId, startLanPresence]
  );

  useFocusEffect(
    useCallback(() => {
      if (Platform.OS === 'android') return;
      if (!autoPull || autoPullStartedRef.current === autoPull) return;
      autoPullStartedRef.current = autoPull;
      void (async () => {
        const list = await repo.listFiles(db);
        setFiles(list);
        const file = list.find((f) => f.fileId === autoPull);
        if (!file || file.status === 'completed') return;
        await downloadFile(file);
      })();
    }, [autoPull, db, downloadFile])
  );

  async function onDownload(file: FileAnnouncement) {
    await downloadFile(file);
  }

  function confirmDelete(file: FileAnnouncement) {
    Alert.alert('Delete file record', `Remove “${file.fileName}” from this list?`, [
      { text: 'Cancel', style: 'cancel' },
      {
        text: 'Delete',
        style: 'destructive',
        onPress: () => {
          void (async () => {
            try {
              if (Platform.OS !== 'android' && file.localUri) {
                try {
                  const local = new File(file.localUri);
                  if (local.exists) local.delete();
                } catch {
                  // best-effort local cleanup
                }
              }
              await removeFileAnnouncement(db, file.fileId);
              setProgressById((prev) => {
                const next = { ...prev };
                delete next[file.fileId];
                return next;
              });
              await load();
            } catch (e) {
              Alert.alert('Delete failed', e instanceof Error ? e.message : 'Unknown error');
            }
          })();
        },
      },
    ]);
  }

  function showFilesHelp() {
    Alert.alert(
      'How Files works',
      [
        'Broadcast a file — pick something on this phone so others on the same Wi‑Fi can download it. Then show them the file QR.',
        'Scan to download — scan a file QR from another phone to start the download (sender must stay online).',
        'Tap a downloaded file to show Open, Share, Save, and QR actions.',
        'Swipe left on a row to remove it from this list.',
      ].join('\n\n')
    );
  }

  function toggleExpanded(fileId: string) {
    setExpandedFileId((prev) => (prev === fileId ? null : fileId));
  }

  function fileActionBar(item: FileAnnouncement) {
    if (!item.localUri) return null;
    const busy = actionBusyId === item.fileId;
    const iconColor = theme.text;
    const iconSize = 22;
    // Light gray strip under the file row (distinct from the white/content block above).
    const actionBarBg = theme.backgroundSelected;
    return (
      <View style={[styles.rowActions, { borderTopColor: theme.border, backgroundColor: actionBarBg }]}>
        <FileActionIcon
          label="Open"
          tint={iconColor}
          disabled={busy}
          icon={<OpenExternalIcon size={iconSize} color={iconColor} />}
          onPress={() => {
            void openLocalFile(item.localUri!, item.fileName).catch((e) =>
              Alert.alert('Open failed', e instanceof Error ? e.message : 'Unknown error')
            );
          }}
        />
        <FileActionIcon
          label="Share"
          tint={iconColor}
          disabled={busy}
          icon={<ShareIcon size={iconSize} color={iconColor} />}
          onPress={() => {
            void (async () => {
              setActionBusyId(item.fileId);
              try {
                await shareLocalFile(item.localUri!, item.fileName);
              } catch (e) {
                Alert.alert('Share failed', e instanceof Error ? e.message : 'Unknown error');
              } finally {
                setActionBusyId(null);
              }
            })();
          }}
        />
        <FileActionIcon
          label="Save"
          tint={iconColor}
          disabled={busy}
          icon={<SaveToDeviceIcon size={iconSize} color={iconColor} />}
          onPress={() => {
            void (async () => {
              setActionBusyId(item.fileId);
              try {
                const dest = await saveToPublicDocs(item.localUri!, item.fileName);
                Alert.alert(
                  'Saved',
                  Platform.OS === 'android'
                    ? 'Saved to public storage — images appear in Gallery; other files in Downloads / Files.'
                    : `Saved:\n${dest}`
                );
              } catch (e) {
                Alert.alert('Save failed', e instanceof Error ? e.message : 'Unknown error');
              } finally {
                setActionBusyId(null);
              }
            })();
          }}
        />
        <FileActionIcon
          label="QR"
          tint={iconColor}
          disabled={busy}
          icon={<QrCodeIcon size={iconSize} color={iconColor} />}
          onPress={() =>
            router.push({
              pathname: '/file-ticket-qr',
              params: { fileId: item.fileId },
            } as unknown as Href)
          }
        />
      </View>
    );
  }

  async function nativeAction(action: string, id: string, announcementJson?: string) {
    if (action === 'scan' && detail) { detail.open('scan'); return; }
    if (action === 'scan') { router.push({ pathname: source === 'me' ? '/(tabs)/me/scan' : '/scan', params: source === 'me' ? { source: 'me' } : undefined } as Href); return; }
    if (action === 'pick') { if (activeIdentity) { try { await pickAndAnnounceFile({ db, senderIdentityId: activeIdentity.identityId }); await load(); } catch (e) { Alert.alert('Share failed', e instanceof Error ? e.message : 'Unknown error'); } } return; }
    const item = announcementJson ? JSON.parse(announcementJson) as FileAnnouncement : files.find((file) => file.fileId === id);
    if (!item) return;
    if (action === 'download') { if (!downloadingIdsRef.current.has(id)) await downloadFile(item); return; }
    if (action === 'qr') {
      if (detail) detail.open('fileQr', { fileId: id });
      else router.push({ pathname: '/file-ticket-qr', params: { fileId: id } } as unknown as Href);
      return;
    }
    // Android's NativeFileListView executes open/share/save directly through
    // LanFileIntents; only platform navigation and repository actions reach RN.
  }

  return (
    <>
      {!detail && <Stack.Screen
        options={{
          title: 'Files',
          headerShadowVisible: false,
          headerRight: Platform.OS === 'android' ? undefined : () => (
            <Pressable
              accessibilityRole="button"
              accessibilityLabel="How Files works"
              onPress={showFilesHelp}
              hitSlop={10}
              style={({ pressed }) => [{ opacity: pressed ? 0.6 : 1, paddingRight: Spacing.two }]}>
              <HelpCircleIcon size={22} color={theme.text} />
            </Pressable>
          ),
        }}
      />}
      {Platform.OS === 'android' ? <NativeHostedPage kind="files" style={{ flex: 1 }} model={JSON.stringify({
        palette: theme,
        autoPull: typeof autoPull === 'string' ? autoPull : '',
        actionBusyId,
        busyId,
        progressById,
        expandFileId: nativeExpandCommand.fileId,
        expandSequence: nativeExpandCommand.sequence,
      })} onAction={({ nativeEvent }) => {
        if (nativeEvent.action === 'help') showFilesHelp();
        else void nativeAction(nativeEvent.action, nativeEvent.id, nativeEvent.announcementJson);
      }} /> : <GestureHandlerRootView style={styles.root}>
      <FlatList
        data={files}
        keyExtractor={(item) => item.fileId}
        style={{ backgroundColor: theme.background }}
        contentInsetAdjustmentBehavior="automatic"
        contentContainerStyle={[
          files.length === 0 ? styles.empty : undefined,
          { paddingBottom: bottomInset },
        ]}
        ListHeaderComponent={
          <View style={styles.headerActions}>
            <AppButton
              title="Share a file"
              icon={<BroadcastIcon size={18} color={theme.textOnAccent} />}
              onPress={async () => {
                if (!activeIdentity) return;
                await pickAndAnnounceFile({
                  db,
                  senderIdentityId: activeIdentity.identityId,
                });
                await load();
              }}
            />
            <AppButton
              title="Scan QR"
              variant="secondary"
              icon={<ScanIcon size={18} color={theme.text} />}
              onPress={() => router.push({
                pathname: source === 'me' ? '/(tabs)/me/scan' : '/scan',
                params: source === 'me' ? { source: 'me' } : undefined,
              } as Href)}
            />
          </View>
        }
        ListEmptyComponent={
          <EmptyState
            title="No files yet"
            subtitle="Share a file and show its QR, or scan someone else’s QR. Downloads need the same Wi‑Fi and the sender online."
          />
        }
        renderItem={({ item }) => {
          const online = discoveredPeers.some((p) => p.identityId === item.senderIdentityId);
          const isMine = item.senderIdentityId === activeIdentity?.identityId;
          const hasPullPin = Boolean(
            item.pullHost?.trim() && item.pullQuicPort && item.pullQuicCertFp?.trim()
          );
          const canPull =
            !isMine && item.status !== 'completed' && (online || hasPullPin);
          const hasLocal = !!item.localUri && (item.status === 'completed' || isMine);
          const isDownloading = busyId === item.fileId || item.status === 'downloading';
          const progress = isDownloading ? progressById[item.fileId] : undefined;
          const expanded = expandedFileId === item.fileId;
          return (
            <Swipeable
              containerStyle={{ backgroundColor: theme.danger }}
              overshootRight={false}
              friction={2}
              rightThreshold={40}
              activeOffsetX={[-12, 12]}
              renderRightActions={() => (
                <View style={[styles.swipeActions, { backgroundColor: theme.danger }]}>
                  <Pressable
                    accessibilityRole="button"
                    accessibilityLabel="Delete file record"
                    onPress={() => confirmDelete(item)}
                    style={({ pressed }) => [
                      styles.swipeDelete,
                      { backgroundColor: theme.danger, opacity: pressed ? 0.85 : 1 },
                    ]}>
                    <Text style={[styles.swipeDeleteLabel, { color: theme.textOnDanger }]}>Delete</Text>
                  </Pressable>
                </View>
              )}>
              <View
                style={[
                  styles.card,
                  {
                    borderBottomColor: theme.border,
                    // Full-width always — no inset when expanded (inset showed Swipeable red).
                    backgroundColor: theme.background,
                  },
                ]}>
                <ListRow
                  title={item.fileName}
                  subtitle={fileSubtitle(item, isMine)}
                  online={!isMine && item.status !== 'completed' ? online : undefined}
                  meta={`expires ${new Date(item.expiredAt).toLocaleString()}`}
                  onPress={hasLocal ? () => toggleExpanded(item.fileId) : undefined}
                  pressHighlight={false}
                  right={
                    canPull ? (
                      <Pressable
                        accessibilityRole="button"
                        accessibilityLabel="Pull file"
                        disabled={busyId === item.fileId}
                        onPress={() => onDownload(item)}
                        style={({ pressed }) => [
                          styles.pullBtn,
                          {
                            backgroundColor: theme.tint,
                            opacity: pressed || busyId === item.fileId ? 0.75 : 1,
                          },
                        ]}>
                        {busyId === item.fileId ? (
                          <Text style={[styles.pullBtnLabel, { color: theme.textOnAccent }]}>…</Text>
                        ) : (
                          <DownloadIcon size={20} color={theme.textOnAccent} />
                        )}
                      </Pressable>
                    ) : !hasLocal ? (
                      <Pressable
                        accessibilityRole="button"
                        accessibilityLabel="Show file QR"
                        onPress={() =>
                          router.push({
                            pathname: '/file-ticket-qr',
                            params: { fileId: item.fileId },
                          } as unknown as Href)
                        }
                        style={({ pressed }) => [
                          styles.iconOnlyBtn,
                          {
                            backgroundColor: theme.backgroundElement,
                            opacity: pressed ? 0.75 : 1,
                          },
                        ]}>
                        <QrCodeIcon size={20} color={theme.text} />
                      </Pressable>
                    ) : (
                      <View
                        style={[
                          styles.expandHint,
                          { transform: [{ rotate: expanded ? '180deg' : '0deg' }] },
                        ]}>
                        <ChevronDownIcon size={20} color={theme.textSecondary} />
                      </View>
                    )
                  }
                />
                {expanded && hasLocal ? fileActionBar(item) : null}
                {typeof progress === 'number' ? (
                  <View style={styles.progressWrap}>
                    <PullProgressBar
                      progress={progress}
                      color={theme.tint}
                      trackColor={theme.border}
                    />
                    <Text style={{ color: theme.textSecondary, fontSize: 12, marginTop: 4 }}>
                      {Math.round(progress * 100)}%
                    </Text>
                  </View>
                ) : null}
              </View>
            </Swipeable>
          );
        }}
      />
      </GestureHandlerRootView>}
    </>
  );
}

const styles = StyleSheet.create({
  root: { flex: 1 },
  empty: { flexGrow: 1, justifyContent: 'center' },
  headerActions: {
    gap: 10,
    margin: 16,
    marginBottom: 8,
  },
  card: {
    borderBottomWidth: StyleSheet.hairlineWidth,
  },
  swipeActions: {
    width: 96,
  },
  swipeDelete: {
    flex: 1,
    alignItems: 'center',
    justifyContent: 'center',
    paddingHorizontal: Spacing.two,
  },
  swipeDeleteLabel: {
    fontWeight: '700',
    fontSize: 13,
    textAlign: 'center',
  },
  rowActions: {
    flexDirection: 'row',
    justifyContent: 'space-around',
    paddingHorizontal: Spacing.two,
    paddingVertical: Spacing.two,
    borderTopWidth: StyleSheet.hairlineWidth,
  },
  actionIconBtn: {
    flex: 1,
    alignItems: 'center',
    justifyContent: 'center',
    gap: 4,
    paddingVertical: 6,
    borderRadius: 10,
    minWidth: 56,
  },
  actionIconLabel: {
    fontSize: 11,
    fontWeight: '600',
  },
  pullBtn: {
    width: 40,
    height: 40,
    borderRadius: 20,
    alignItems: 'center',
    justifyContent: 'center',
  },
  pullBtnLabel: {
    fontWeight: '700',
    fontSize: 16,
  },
  iconOnlyBtn: {
    width: 40,
    height: 40,
    borderRadius: 10,
    alignItems: 'center',
    justifyContent: 'center',
  },
  expandHint: {
    width: 32,
    height: 32,
    alignItems: 'center',
    justifyContent: 'center',
  },
  progressWrap: { paddingHorizontal: 16, paddingBottom: 8 },
  progressTrack: {
    height: 4,
    borderRadius: 2,
    overflow: 'hidden',
  },
  progressFill: {
    height: 4,
    borderRadius: 2,
  },
});
