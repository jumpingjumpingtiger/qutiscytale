import { AppAlert as Alert } from '@/components/app-alert';
/**
 * Chat attachment bubble:
 * - Image: half-screen width, proportional height, no chrome
 * - Video / file: typed card until / after transfer
 */

import {useEffect, useState } from 'react';
import {
  ActivityIndicator, Image as RnImage, StyleSheet, Text, useWindowDimensions, View} from 'react-native';
import { InteractionPressable as Pressable } from '@/components/interaction-pressable';
import { Image } from 'expo-image';

import { ChatImageViewer } from '@/components/chat-image-viewer';
import { Fonts, withThemeAlpha } from '@/constants/theme';
import { useTheme } from '@/hooks/use-theme';
import {
  chatFileKind,
  describeChatFileOverview,
  ensureVideoPoster,
} from '@/services/chat-file-preview';
import {
  getChatFileProgress,
  subscribeChatFileUi,
} from '@/services/chat-files';
import { openLocalFile, shareLocalFile } from '@/services/chat-media-actions';
import type { ChatFileDescriptor } from '@/types/models';
import { getCachedImageAspect, rememberImageAspect } from '@/utils/chat-image-aspect';

type Progress = NonNullable<ReturnType<typeof getChatFileProgress>>;

/** Shared with the row-height cache so first paint uses the final aspect. */
function cachedAspect(fileId: string, uri: string): number | null {
  return getCachedImageAspect(fileId, uri);
}

function rememberAspect(fileId: string, uri: string, aspect: number) {
  rememberImageAspect(fileId, uri, aspect);
}

export function ChatFileBubble({
  desc,
  progress: progressProp,
  mine,
  queued,
  onLongPress,
}: {
  desc: ChatFileDescriptor;
  progress: Progress | null;
  mine: boolean;
  queued: boolean;
  onLongPress?: () => void;
}) {
  const theme = useTheme();
  const { width: screenW, height: screenH } = useWindowDimensions();
  // Re-read cache on hydrate/send — MessageBubble memo can skip prop updates.
  const [, setFileUiTick] = useState(0);
  useEffect(() => subscribeChatFileUi(() => setFileUiTick((n) => n + 1)), []);
  const progress = getChatFileProgress(desc.fileId) ?? progressProp;
  const kind = chatFileKind(desc.mime, desc.fileName);
  const overview = describeChatFileOverview(desc);
  const localUri = progress?.localUri ?? null;
  const status = progress?.status;
  const ready =
    Boolean(localUri) && (mine || status === 'completed' || status === undefined);
  const transferring = !mine && status === 'transferring';
  const waiting = !mine && !ready && !transferring && status !== 'failed';
  const failed = !mine && status === 'failed';
  const pct =
    transferring && progress && progress.total > 0
      ? Math.min(100, Math.round((progress.bytes / progress.total) * 100))
      : 0;

  const bubbleW = Math.round(screenW * 0.5);
  // Video previews read better larger than photos. Preserve the source ratio
  // (including portrait clips) while keeping the whole preview inside chat.
  const videoRatio = desc.w && desc.h && desc.w > 0 && desc.h > 0
    ? desc.w / desc.h
    : 16 / 9;
  let videoW = Math.round(screenW * 0.74);
  let videoH = Math.round(videoW / videoRatio);
  if (videoH > Math.round(screenH * 0.48)) {
    videoH = Math.round(screenH * 0.48);
    videoW = Math.round(videoH * videoRatio);
  }
  const maxImageH = Math.round(screenH * 0.42);
  const titleColor = mine ? theme.bubbleMineText : queued ? theme.textSecondary : theme.text;
  const metaColor = mine ? withThemeAlpha(theme.bubbleMineText, 0.75) : theme.textSecondary;
  const trackBg = mine ? withThemeAlpha(theme.bubbleMineText, 0.35) : theme.border;
  const fillBg = mine ? theme.bubbleMineText : theme.tint;
  const cardBg = mine ? theme.bubbleMine : theme.backgroundElement;

  const [aspect, setAspect] = useState<number | null>(() => {
    if (desc.w && desc.h && desc.w > 0 && desc.h > 0) return desc.w / desc.h;
    if (localUri) return cachedAspect(desc.fileId, localUri);
    return getCachedImageAspect(desc.fileId, null);
  });
  const [viewerOpen, setViewerOpen] = useState(false);
  const [videoPoster, setVideoPoster] = useState<string | null>(null);

  useEffect(() => {
    if (kind !== 'image') return;
    if (desc.w && desc.h && desc.w > 0 && desc.h > 0) {
      const next = desc.w / desc.h;
      rememberImageAspect(desc.fileId, null, next);
      setAspect(next);
      return;
    }
    if (!localUri) return;
    const hit = cachedAspect(desc.fileId, localUri);
    if (hit != null) {
      setAspect(hit);
      return;
    }
    let cancelled = false;
    RnImage.getSize(
      localUri,
      (w, h) => {
        if (cancelled || !(w > 0 && h > 0)) return;
        const next = w / h;
        rememberAspect(desc.fileId, localUri, next);
        setAspect(next);
      },
      () => {
        if (!cancelled) {
          rememberAspect(desc.fileId, localUri, 3 / 4);
          setAspect(3 / 4);
        }
      }
    );
    return () => {
      cancelled = true;
    };
  }, [kind, localUri, desc.fileId, desc.w, desc.h]);

  useEffect(() => {
    let cancelled = false;
    if (kind !== 'video' || !ready || !localUri) {
      setVideoPoster(null);
      return;
    }
    void ensureVideoPoster({ fileId: desc.fileId, videoUri: localUri }).then((uri) => {
      if (!cancelled) setVideoPoster(uri);
    });
    return () => {
      cancelled = true;
    };
  }, [kind, ready, localUri, desc.fileId]);

  async function onOpenFile() {
    if (!localUri) return;
    try {
      await openLocalFile(localUri, desc.fileName);
    } catch (e) {
      Alert.alert('Open failed', e instanceof Error ? e.message : 'Unknown error');
    }
  }

  async function onShareFile() {
    if (!localUri) return;
    try {
      await shareLocalFile(localUri, desc.fileName);
    } catch (e) {
      Alert.alert('Share failed', e instanceof Error ? e.message : 'Unknown error');
    }
  }

  if (!ready) {
    return (
      <Pressable
        onLongPress={onLongPress}
        delayLongPress={280}
        style={styles.fileCard}>
        <View style={[styles.typeRow, { backgroundColor: cardBg }]}>
          <Text style={styles.glyph}>{overview.glyph}</Text>
          <View style={styles.typeTextCol}>
            <Text style={[styles.title, { color: titleColor, fontFamily: Fonts.rounded }]} numberOfLines={2}>
              {overview.title}
            </Text>
            <Text style={[styles.meta, { color: metaColor }]}>{overview.subtitle}</Text>
          </View>
        </View>
        {transferring ? (
          <>
            <Text style={[styles.meta, { color: metaColor }]}>Receiving · {pct}%</Text>
            <View style={[styles.track, { backgroundColor: trackBg }]}>
              <View style={[styles.fill, { backgroundColor: fillBg, width: `${pct}%` }]} />
            </View>
          </>
        ) : null}
        {waiting ? (
          <View style={styles.statusRow}>
            <ActivityIndicator size="small" color={metaColor} />
            <Text style={[styles.meta, { color: metaColor }]}>Waiting for transfer…</Text>
          </View>
        ) : null}
        {failed ? (
          <Text style={[styles.meta, { color: metaColor }]}>Transfer failed · will retry</Text>
        ) : null}
      </Pressable>
    );
  }

  if (kind === 'image' && localUri) {
    // Wait for measured aspect so Pixel doesn't flash 3:4 then jump (Glide 541x722 → 454x1008).
    if (aspect == null) {
      return (
        <View
          style={{
            width: bubbleW,
            height: Math.round(bubbleW * (4 / 3)),
            borderRadius: 6,
            backgroundColor: cardBg,
            alignItems: 'center',
            justifyContent: 'center',
          }}>
          <ActivityIndicator size="small" color={metaColor} />
        </View>
      );
    }
    let width = bubbleW;
    let height = Math.round(width / aspect);
    if (height > maxImageH) {
      height = maxImageH;
      width = Math.round(height * aspect);
    }
    if (height < 72) {
      height = 72;
      width = Math.round(height * aspect);
      if (width > bubbleW) {
        width = bubbleW;
        height = Math.round(width / aspect);
      }
    }
    return (
      <>
        <Pressable
          accessibilityRole="imagebutton"
          accessibilityLabel={desc.fileName}
          onPress={() => setViewerOpen(true)}
          onLongPress={onLongPress}
          delayLongPress={280}>
          <View style={{ width, height, borderRadius: 6, overflow: 'hidden' }}>
            <Image
              source={{ uri: localUri }}
              style={{ width, height, backgroundColor: cardBg }}
              contentFit="cover"
              recyclingKey={desc.fileId}
              // Fixed geometry is known before this source appears; a short
              // native image transition removes the hard pixel pop without
              // changing the row's measured height.
              transition={120}
              cachePolicy="memory-disk"
              onLoad={(e) => {
                const w = e.source?.width ?? 0;
                const h = e.source?.height ?? 0;
                if (w > 0 && h > 0) {
                  const next = w / h;
                  rememberAspect(desc.fileId, localUri, next);
                  setAspect((prev) =>
                    prev != null && Math.abs(prev - next) < 0.02 ? prev : next
                  );
                }
              }}
            />
          </View>
        </Pressable>
        {viewerOpen ? (
          <ChatImageViewer
            uri={localUri}
            fileName={desc.fileName}
            onClose={() => setViewerOpen(false)}
          />
        ) : null}
      </>
    );
  }

  if (kind === 'video' && localUri) {
    return (
      <Pressable
        accessibilityRole="button"
        accessibilityLabel={`Open video ${desc.fileName}`}
        onPress={() => void onOpenFile()}
        onLongPress={onLongPress}
        delayLongPress={280}
        style={[styles.videoOnly, { alignSelf: mine ? 'flex-end' : 'flex-start' }]}>
        <View style={[styles.videoWrap, { width: videoW, height: videoH }]}>
          {videoPoster ? (
            <Image source={{ uri: videoPoster }} style={styles.videoPoster} contentFit="contain" />
          ) : (
            <View style={[styles.videoPoster, styles.videoFallback, { backgroundColor: cardBg }]}>
              <Text style={styles.glyph}>{overview.glyph}</Text>
            </View>
          )}
          <View style={styles.playBadge} pointerEvents="none">
            <View style={styles.playCircle}>
              <Text style={styles.playGlyph}>▶</Text>
            </View>
          </View>
        </View>
      </Pressable>
    );
  }

  return (
    <View style={styles.fileCard}>
      <Pressable
        accessibilityRole="button"
        accessibilityLabel={`Open ${desc.fileName}`}
        onPress={() => void onOpenFile()}
        onLongPress={onLongPress}
        delayLongPress={280}>
        <View style={[styles.typeRow, { backgroundColor: cardBg }]}>
          <Text style={styles.glyph}>{overview.glyph}</Text>
          <View style={styles.typeTextCol}>
            <Text style={[styles.title, { color: titleColor, fontFamily: Fonts.rounded }]} numberOfLines={2}>
              {overview.title}
            </Text>
            <Text style={[styles.meta, { color: metaColor }]}>{overview.subtitle}</Text>
          </View>
        </View>
      </Pressable>
      <Pressable
        accessibilityRole="button"
        accessibilityLabel="Share file"
        onPress={() => void onShareFile()}
        onLongPress={onLongPress}
        delayLongPress={280}>
        <Text style={[styles.openHint, { color: mine ? theme.bubbleMineText : theme.tint }]}>Share</Text>
      </Pressable>
    </View>
  );
}

const styles = StyleSheet.create({
  fileCard: {
    gap: 6,
    minWidth: 180,
    maxWidth: 280,
  },
  videoOnly: {
    alignSelf: 'flex-start',
  },
  videoWrap: {
    borderRadius: 6,
    overflow: 'hidden',
    position: 'relative',
  },
  videoPoster: {
    width: '100%',
    height: '100%',
  },
  videoFallback: {
    alignItems: 'center',
    justifyContent: 'center',
  },
  playBadge: {
    position: 'absolute',
    top: 0,
    left: 0,
    right: 0,
    bottom: 0,
    alignItems: 'center',
    justifyContent: 'center',
  },
  playCircle: {
    width: 44,
    height: 44,
    borderRadius: 22,
    backgroundColor: 'rgba(0,0,0,0.55)',
    alignItems: 'center',
    justifyContent: 'center',
  },
  playGlyph: {
    color: '#fff',
    fontSize: 16,
    marginLeft: 2,
  },
  typeRow: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 10,
    borderRadius: 12,
    paddingHorizontal: 12,
    paddingVertical: 10,
    minHeight: 64,
  },
  typeTextCol: {
    flex: 1,
    gap: 2,
  },
  glyph: {
    fontSize: 28,
  },
  title: {
    fontSize: 15,
    fontWeight: '600',
  },
  meta: {
    fontSize: 12,
  },
  openHint: {
    fontSize: 12,
    fontWeight: '600',
  },
  track: {
    height: 4,
    borderRadius: 2,
    overflow: 'hidden',
  },
  fill: {
    height: 4,
    borderRadius: 2,
  },
  statusRow: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 6,
  },
});
