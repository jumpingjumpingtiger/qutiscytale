import { NativeAttachments } from 'chat-thread';
import { AppAlert as Alert } from '@/components/app-alert';
import {router, type Href } from 'expo-router';
import { useEffect, useRef, useState } from 'react';
import { Modal, Platform, StyleSheet, Text, View, useWindowDimensions} from 'react-native';
import { Image } from 'expo-image';
import { InteractionPressable as Pressable } from '@/components/interaction-pressable';
import { ChatImageViewer, type ChatImageOrigin } from '@/components/chat-image-viewer';
import { ForwardIcon, ShareIcon } from '@/components/qr-icons';
import { ProfileGlyph } from '@/components/profile-layout';
import { Spacing } from '@/constants/theme';
import { useTheme } from '@/hooks/use-theme';
import { chatFileKind, ensurePdfPoster, ensureVideoPoster } from '@/services/chat-file-preview';
import { openLocalFile, shareLocalFile } from '@/services/chat-media-actions';
import { stageProfileForwardBatch } from '@/services/profile-forward-batch';

export type ProfileAttachment = {
  messageId: string;
  fileId: string;
  name: string;
  mime: string;
  uri: string | null;
  createdAt: number;
  size?: number;
  width?: number;
  height?: number;
};

export function ProfileAttachments({ items, empty, layout = 'list', nativeSource }: {
  items: ProfileAttachment[];
  empty: string;
  layout?: 'grid' | 'list';
  nativeSource?: { ownerId: string; plazaId: string; category: 'photos' | 'media' | 'files'; categories?: boolean };
}) {
  const theme = useTheme();
  const viewport = useWindowDimensions();
  const [viewer, setViewer] = useState<{ item: ProfileAttachment; origin: ChatImageOrigin | null } | null>(null);
  const [posters, setPosters] = useState<Record<string, string | null>>({});
  const [pdfPosters, setPdfPosters] = useState<Record<string, string | null>>({});
  const [displayed, setDisplayed] = useState<Record<string, true>>({});
  const [failedImages, setFailedImages] = useState<Record<string, true>>({});
  const [selectedIds, setSelectedIds] = useState<string[]>([]);
  const [selectionMode, setSelectionMode] = useState(false);
  const [actionItem, setActionItem] = useState<ProfileAttachment | null>(null);
  const tileRefs = useRef<Record<string, View | null>>({});
  const forwardAfterViewerClose = useRef<ProfileAttachment[] | null>(null);

  useEffect(() => {
    let cancelled = false;
    if (Platform.OS === 'android') return;
    const videos = items.filter((item) => item.mime.startsWith('video/') && item.uri && !(item.fileId in posters));
    if (!videos.length) return;
    void Promise.all(videos.map(async (item) => [item.fileId, await ensureVideoPoster({ fileId: item.fileId, videoUri: item.uri! }).catch(() => null)] as const))
      .then((entries) => {
        if (cancelled) return;
        setPosters((previous) => ({ ...previous, ...Object.fromEntries(entries) }));
      });
    return () => { cancelled = true; };
  }, [items, posters]);

  useEffect(() => {
    let cancelled = false;
    const pdfs = items.filter((item) => chatFileKind(item.mime, item.name) === 'pdf' && item.uri && !(item.fileId in pdfPosters));
    if (!pdfs.length) return;
    void Promise.all(pdfs.map(async (item) => [item.fileId, await ensurePdfPoster({ fileId: item.fileId, fileUri: item.uri! })] as const))
      .then((entries) => {
        if (!cancelled) setPdfPosters((previous) => ({ ...previous, ...Object.fromEntries(entries) }));
      });
    return () => { cancelled = true; };
  }, [items, pdfPosters]);

  const nativeOwned = Platform.OS === 'android' && !!nativeSource;
  if (!items.length && !nativeOwned) return <Text style={{ alignSelf: 'stretch', color: theme.textSecondary, textAlign: 'center', paddingVertical: 20 }}>{empty}</Text>;

  const openFile = (item: ProfileAttachment) => {
    if (!item.uri) {
      Alert.alert('File unavailable', 'This attachment is not stored on this device.');
    } else {
      void openLocalFile(item.uri, item.name).catch((error) => Alert.alert('Could not open file', String(error)));
    }
  };

  const sendForward = (assets: ProfileAttachment[]) => {
    const available = assets.filter((item) => item.uri).map((item) => ({
      uri: item.uri!, name: item.name, mime: item.mime, size: item.size, width: item.width, height: item.height,
    }));
    if (!available.length) {
      Alert.alert('Cannot forward', 'These files are not stored on this device yet.');
      return;
    }
    const token = stageProfileForwardBatch(available);
    setSelectedIds([]);
    setSelectionMode(false);
    setActionItem(null);
    setViewer(null);
    router.push({ pathname: '/share-targets', params: {
      attachmentBatch: token,
      title: `Forward ${available.length} ${available.length === 1 ? 'file' : 'files'}`,
    } } as unknown as Href);
  };

  const openImage = (item: ProfileAttachment) => {
    if (!item.uri) {
      Alert.alert('Image unavailable', 'This attachment is not stored on this device yet.');
      return;
    }
    const tile = tileRefs.current[item.messageId];
    tile?.measureInWindow((x, y, width, height) => {
      setViewer({ item, origin: width > 0 && height > 0 ? { x, y, width, height } : null });
    });
    if (!tile) setViewer({ item, origin: null });
  };

  const toggleSelection = (item: ProfileAttachment) => {
    if (!item.uri) {
      Alert.alert('File unavailable', 'This attachment is not stored on this device yet.');
      return;
    }
    setSelectionMode(true);
    setSelectedIds((previous) => previous.includes(item.messageId)
      ? previous.filter((id) => id !== item.messageId)
      : [...previous, item.messageId]);
  };

  const closeViewer = () => {
    setViewer(null);
    const pending = forwardAfterViewerClose.current;
    forwardAfterViewerClose.current = null;
    if (pending) requestAnimationFrame(() => sendForward(pending));
  };

  const selectedItems = items.filter((item) => selectedIds.includes(item.messageId));
  const selectionToolbar = selectionMode ? <View style={[styles.selectionToolbar, { backgroundColor: theme.backgroundElement }]}>
    <Pressable accessibilityRole="button" onPress={() => { setSelectionMode(false); setSelectedIds([]); }}>
      <Text style={{ color: theme.textSecondary, fontWeight: '600' }}>Cancel</Text>
    </Pressable>
    <Text style={{ color: theme.text, fontWeight: '700' }}>{selectedItems.length} selected</Text>
    <Pressable accessibilityRole="button" disabled={!selectedItems.length} onPress={() => sendForward(selectedItems)}
      style={({ pressed }) => [styles.forwardButton, { backgroundColor: theme.tint, opacity: !selectedItems.length ? 0.45 : pressed ? 0.75 : 1 }]}>
      <ForwardIcon size={17} color={theme.textOnAccent} />
      <Text style={{ color: theme.textOnAccent, fontWeight: '700' }}>Forward</Text>
    </Pressable>
  </View> : null;

  return <>
    {selectionToolbar}
    {Platform.OS === 'android' ? <NativeAttachments style={{ alignSelf: 'stretch', height: nativeOwned ? viewport.height * .6 : Math.min(viewport.height * .6, Math.max(90, (layout === 'grid' ? Math.ceil(items.length / 3) * ((viewport.width - 48) / 3 / .62 + 4) : items.length * 82) + 46)) }}
      model={JSON.stringify({ palette: theme, layout: nativeSource?.category === 'photos' ? 'grid' : layout, empty, showCategories: nativeSource?.categories ?? false, ...(nativeSource ?? {}), items: items.map((item) => ({ ...item, posterUri: pdfPosters[item.fileId] ?? null })) })}
      onAction={({ nativeEvent }) => {
        if (nativeEvent.action === 'unavailable') { Alert.alert('File unavailable', 'This attachment is not stored on this device.'); return; }
        if (nativeEvent.action === 'forward') {
          if (nativeOwned) {
            const assets = (nativeEvent.items ?? []).filter((row) => row.uri).map((row) => ({ uri: row.uri!, name: row.name, mime: row.mime, size: row.size, width: row.width, height: row.height }));
            if (assets.length) { const token = stageProfileForwardBatch(assets); router.push({ pathname: '/share-targets', params: { attachmentBatch: token, title: `Forward ${assets.length} ${assets.length === 1 ? 'file' : 'files'}` } } as unknown as Href); }
          } else { const selected = new Set(nativeEvent.ids ?? []); sendForward(items.filter((item) => selected.has(item.messageId))); }
          return;
        }
        const item = items.find((row) => row.messageId === nativeEvent.id) ?? (nativeOwned && nativeEvent.id ? {
          messageId: nativeEvent.id, fileId: nativeEvent.id, name: nativeEvent.name ?? 'Attachment', mime: nativeEvent.mime ?? 'application/octet-stream',
          uri: nativeEvent.uri ?? null, createdAt: Date.now(), size: nativeEvent.size, width: nativeEvent.width, height: nativeEvent.height,
        } satisfies ProfileAttachment : null);
        if (!item) return;
        if (nativeEvent.action === 'image') {
          if (!item.uri) Alert.alert('Image unavailable', 'This attachment is not stored on this device yet.');
          else setViewer({ item, origin: { x: nativeEvent.x ?? 0, y: nativeEvent.y ?? 0, width: nativeEvent.width ?? 0, height: nativeEvent.height ?? 0 } });
        } else if (nativeEvent.action === 'open') openFile(item);
        else if (nativeEvent.action === 'forward-one') sendForward([item]);
        else if (nativeEvent.action === 'share' && item.uri) void shareLocalFile(item.uri, item.name).catch((error) => Alert.alert('Share failed', String(error)));
        else if (nativeEvent.action === 'actions') setActionItem(item);
      }} /> : layout === 'grid' ? <View style={styles.grid}>
      {items.map((item, index) => {
        const video = item.mime.startsWith('video/');
        // Do not briefly render the full video file as an image and then swap
        // it for its generated poster. Keep the stable tile until the poster is ready.
        const uri = video ? posters[item.fileId] ?? null : item.uri;
        const rowStart = Math.floor(index / GRID_COLUMNS) * GRID_COLUMNS;
        const rowItems = items.slice(rowStart, rowStart + GRID_COLUMNS);
        const rowReady = rowItems.every((rowItem) => {
          const rowVideo = rowItem.mime.startsWith('video/');
          const rowUri = rowVideo ? posters[rowItem.fileId] ?? null : rowItem.uri;
          if (rowVideo && rowItem.uri && !(rowItem.fileId in posters)) return false;
          return !rowUri || !!displayed[rowItem.fileId] || !!failedImages[rowItem.fileId];
        });
        const aspectRatio = item.width && item.height && item.width > 0 && item.height > 0
          ? Math.min(1.65, Math.max(0.62, item.width / item.height))
          : 1;
        const selected = selectedIds.includes(item.messageId);
        return <Pressable key={item.messageId} ref={(node) => { tileRefs.current[item.messageId] = node; }}
          accessibilityRole="button" accessibilityLabel={selectionMode ? `${selected ? 'Deselect' : 'Select'} ${item.name}` : `Open ${item.name}`}
          onPress={() => {
            if (selectionMode) { toggleSelection(item); return; }
            if (item.mime.startsWith('image/')) openImage(item);
            else setActionItem(item);
          }}
          onLongPress={() => toggleSelection(item)} delayLongPress={280}
          style={[styles.tile, { aspectRatio, backgroundColor: theme.backgroundElement, borderWidth: selected ? 2 : 0, borderColor: theme.tint }]}>
          {uri && !failedImages[item.fileId] ? <Image source={{ uri }} contentFit="contain" transition={0} cachePolicy="memory-disk"
            onDisplay={() => setDisplayed((previous) => previous[item.fileId] ? previous : { ...previous, [item.fileId]: true })}
            onError={() => setFailedImages((previous) => previous[item.fileId] ? previous : { ...previous, [item.fileId]: true })}
            style={[StyleSheet.absoluteFill, { opacity: rowReady ? 1 : 0 }]} /> : <ProfileGlyph name={video ? 'media' : 'photo'} color={theme.textSecondary} size={28} />}
          {video && !selectionMode ? <View style={styles.videoBadge}><ProfileGlyph name="media" color="#fff" size={15} /></View> : null}
          {selectionMode ? <View style={[styles.selectBadge, { backgroundColor: selected ? theme.tint : '#00000066', borderColor: '#FFFFFF' }]}>
            {selected ? <Text style={styles.checkMark}>✓</Text> : null}
          </View> : null}
        </Pressable>;
      })}
    </View> : <View style={styles.list}>
      {items.map((item) => {
        const selected = selectedIds.includes(item.messageId);
        const preview = chatFileKind(item.mime, item.name) === 'pdf' ? pdfPosters[item.fileId] : null;
        return <Pressable key={item.messageId} accessibilityRole="button"
          accessibilityLabel={selectionMode ? `${selected ? 'Deselect' : 'Select'} ${item.name}` : `Actions for ${item.name}`}
          onPress={() => {
            if (selectionMode) { toggleSelection(item); return; }
            setActionItem(item);
          }} onLongPress={() => toggleSelection(item)} delayLongPress={280}
          style={({ pressed }) => [styles.fileRow, { backgroundColor: pressed ? theme.backgroundSelected : theme.backgroundElement,
            borderWidth: selected ? 2 : 0, borderColor: theme.tint }]}>
          <View style={[styles.fileThumb, { backgroundColor: theme.tintMuted }]}>
            {preview ? <Image source={{ uri: preview }} contentFit="contain" transition={0} cachePolicy="memory-disk" style={StyleSheet.absoluteFill} />
              : <ProfileGlyph name="file" color={theme.tint} size={22} />}
            {selected ? <View style={[styles.fileSelectBadge, { backgroundColor: theme.tint }]}><Text style={styles.checkMark}>✓</Text></View> : null}
          </View>
          <View style={{ flex: 1, minWidth: 0 }}>
            <Text numberOfLines={1} style={{ color: theme.text, fontSize: 14, fontWeight: '600' }}>{item.name}</Text>
            <Text style={{ color: theme.textSecondary, fontSize: 12, marginTop: 2 }}>{chatFileKind(item.mime, item.name).toUpperCase()} · {new Date(item.createdAt).toLocaleDateString()}</Text>
          </View>
          {selectionMode ? <View style={[styles.selectBadge, { backgroundColor: selected ? theme.tint : 'transparent', borderColor: selected ? theme.tint : theme.textSecondary }]}>
            {selected ? <Text style={styles.checkMark}>✓</Text> : null}
          </View> : null}
        </Pressable>;
      })}
    </View>}
    {viewer?.item.uri ? <ChatImageViewer uri={viewer.item.uri} fileName={viewer.item.name} origin={viewer.origin} onClose={closeViewer}
      onForward={() => { forwardAfterViewerClose.current = [viewer.item]; }} /> : null}
    <Modal visible={!!actionItem} transparent animationType="fade" onRequestClose={() => setActionItem(null)}>
      <View style={styles.actionScrim}>
        <Pressable style={StyleSheet.absoluteFill} onPress={() => setActionItem(null)} accessibilityLabel="Dismiss attachment actions" />
        <View style={[styles.actionSheet, { backgroundColor: theme.backgroundElement }]}>
          <Text numberOfLines={1} style={{ color: theme.textSecondary, fontSize: 13, fontWeight: '600' }}>{actionItem?.name}</Text>
          <Pressable accessibilityRole="button" onPress={() => { if (actionItem) openFile(actionItem); setActionItem(null); }} style={styles.actionRow}>
            <ProfileGlyph name="file" color={theme.tint} size={22} /><Text style={[styles.actionLabel, { color: theme.text }]}>Open</Text>
          </Pressable>
          <Pressable accessibilityRole="button" onPress={() => actionItem && sendForward([actionItem])} style={styles.actionRow}>
            <ForwardIcon size={22} color={theme.tint} /><Text style={[styles.actionLabel, { color: theme.text }]}>Forward</Text>
          </Pressable>
          <Pressable accessibilityRole="button" onPress={() => {
            if (actionItem?.uri) void shareLocalFile(actionItem.uri, actionItem.name).catch((error) => Alert.alert('Share failed', String(error)));
            setActionItem(null);
          }} style={styles.actionRow}>
            <ShareIcon size={22} color={theme.tint} /><Text style={[styles.actionLabel, { color: theme.text }]}>Share…</Text>
          </Pressable>
        </View>
      </View>
    </Modal>
  </>;
}

const styles = StyleSheet.create({
  grid: { alignSelf: 'stretch', flexDirection: 'row', flexWrap: 'wrap', justifyContent: 'space-between', rowGap: Spacing.two },
  tile: { width: '31%', borderRadius: 10, overflow: 'hidden', alignItems: 'center', justifyContent: 'center' },
  videoBadge: { position: 'absolute', right: 6, bottom: 6, width: 26, height: 26, borderRadius: 13, backgroundColor: '#111827BB', alignItems: 'center', justifyContent: 'center' },
  list: { alignSelf: 'stretch', gap: Spacing.one },
  fileRow: { minHeight: 60, borderRadius: 12, flexDirection: 'row', alignItems: 'center', gap: Spacing.two, paddingHorizontal: 10, paddingVertical: 8 },
  fileIcon: { width: 38, height: 38, borderRadius: 11, alignItems: 'center', justifyContent: 'center' },
  fileThumb: { width: 48, height: 62, borderRadius: 7, overflow: 'hidden', alignItems: 'center', justifyContent: 'center' },
  selectionToolbar: { alignSelf: 'stretch', minHeight: 46, flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', paddingHorizontal: Spacing.two, borderRadius: 12, gap: Spacing.two },
  forwardButton: { minHeight: 36, flexDirection: 'row', alignItems: 'center', justifyContent: 'center', gap: 6, borderRadius: 18, paddingHorizontal: 12 },
  selectBadge: { position: 'absolute', top: 6, right: 6, width: 22, height: 22, borderRadius: 11, borderWidth: 1.5, alignItems: 'center', justifyContent: 'center' },
  fileSelectBadge: { position: 'absolute', top: 3, right: 3, width: 19, height: 19, borderRadius: 10, alignItems: 'center', justifyContent: 'center' },
  checkMark: { color: '#fff', fontSize: 13, lineHeight: 16, fontWeight: '800' },
  actionScrim: { flex: 1, justifyContent: 'flex-end', padding: Spacing.three, backgroundColor: '#00000066' },
  actionSheet: { borderRadius: 20, padding: Spacing.three, gap: Spacing.one, marginBottom: Spacing.four },
  actionRow: { minHeight: 48, flexDirection: 'row', alignItems: 'center', gap: Spacing.two, paddingHorizontal: Spacing.one },
  actionLabel: { fontSize: 15, fontWeight: '600' },
});

const GRID_COLUMNS = 3;
