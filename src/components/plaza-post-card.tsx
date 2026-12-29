import { useMemo, useRef, useState } from 'react';
import { Pressable, Text, useWindowDimensions, View } from 'react-native';
import { Image } from 'expo-image';
import { CopyIcon, ForwardIcon, PlazaAnonymousIcon, ReplyIcon, ShareIcon } from '@/components/qr-icons';
import type { ChatImageOrigin } from '@/components/chat-image-viewer';
import { useTheme } from '@/hooks/use-theme';
import type { PlazaMessage } from '@/services/plazas';

type Props = {
  post: PlazaMessage;
  replies: PlazaMessage[];
  likeCount: number;
  liked: boolean;
  likeEnabled: boolean;
  repliesExpanded: boolean;
  onToggleReplies(): void;
  onReply(): void;
  onCopy(text: string, imageUri?: string, imageName?: string): void;
  onForward(): void;
  onShare(): void;
  onImagePress(uri: string, name: string, origin: ChatImageOrigin): void;
  onLike(): void;
  onFilePress(uri: string, name: string): void;
  onReplyTarget?(messageId: string): void;
};

const MAX_POST_CONTENT_HEIGHT = 440;

export function PlazaPostCard({ post, replies, likeCount, liked, likeEnabled, repliesExpanded, onToggleReplies, onReply, onCopy, onForward, onShare, onImagePress, onLike, onFilePress, onReplyTarget }: Props) {
  const theme = useTheme();
  const { width: screenWidth, height: screenHeight } = useWindowDimensions();
  const [contentExpanded, setContentExpanded] = useState(false);
  const mediaRef = useRef<View>(null);
  const packet = post.packet;
  const file = packet.type === 'message' ? packet.file : undefined;
  const text = packet.type === 'message' ? packet.text : '';
  const contentWidth = Math.max(180, Math.min(screenWidth - 76, 420));
  const mediaHeight = useMemo(() => {
    if (!file?.mime.startsWith('image/')) return 82;
    const aspect = file.width && file.height ? file.width / file.height : 1;
    return Math.max(80, Math.min(Math.round(contentWidth / aspect), Math.round(screenHeight * 0.42), 360));
  }, [contentWidth, file?.height, file?.mime, file?.width, screenHeight]);
  const estimatedTextHeight = Math.max(0, Math.ceil(text.length / Math.max(24, Math.floor(contentWidth / 8))) * 23);
  const estimatedContentHeight = estimatedTextHeight + (text ? 10 : 0) + (file ? mediaHeight + 12 : 0);
  const canCollapse = estimatedContentHeight > MAX_POST_CONTENT_HEIGHT;
  const showOrphanQuote = packet.type === 'message' && !!packet.quote;

  return (
    <View style={{ marginHorizontal: 12, marginBottom: 12, padding: 14, borderRadius: 18, backgroundColor: theme.backgroundElement }}>
      <View style={{ flexDirection: 'row', alignItems: 'center', justifyContent: 'flex-start', gap: 6 }}>
        <PlazaAnonymousIcon size={19} color={theme.tint} />
        <Text numberOfLines={1} style={{ maxWidth: contentWidth * 0.72, color: theme.tint, fontSize: 13, fontWeight: '700' }}>{packet.nickname}</Text>
        <Text style={{ color: theme.textSecondary, fontSize: 12 }}>· {new Date(post.receivedAt).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })}</Text>
        {post.mine && (post.status === 'failed' || post.status === 'sending') ? <Text style={{ color: theme.textSecondary, fontSize: 11 }}>· {post.status === 'failed' ? 'Not sent' : 'Sending'}</Text> : null}
      </View>

      <View style={{ maxHeight: canCollapse && !contentExpanded ? MAX_POST_CONTENT_HEIGHT : undefined, overflow: canCollapse && !contentExpanded ? 'hidden' : 'visible', marginTop: 10 }}>
        {showOrphanQuote ? (
          <Pressable onPress={() => onReplyTarget?.(packet.quote!.messageId)} style={{ borderLeftWidth: 3, borderLeftColor: theme.tint, backgroundColor: theme.backgroundSelected, paddingHorizontal: 10, paddingVertical: 8, borderRadius: 8, marginBottom: 9 }}>
            <Text style={{ color: theme.tint, fontSize: 12, fontWeight: '700' }}>Reply to {packet.quote!.nickname}</Text>
            <Text numberOfLines={2} style={{ color: theme.textSecondary, fontSize: 13 }}>{packet.quote!.preview || 'Original post is not available on this device.'}</Text>
          </Pressable>
        ) : null}
        {text ? <Text selectable style={{ color: theme.text, fontSize: 16, lineHeight: 23, textAlign: 'left' }}>{text}</Text> : null}
        {file ? (
          <View ref={mediaRef} collapsable={false} style={{ alignSelf: 'center', width: contentWidth, marginTop: text ? 10 : 0, borderRadius: 13, overflow: 'hidden', backgroundColor: theme.backgroundSelected }}>
            {file.mime.startsWith('image/') && post.uri ? (
              <Pressable accessibilityRole="button" accessibilityLabel={`Open ${file.name}`} onPress={() => mediaRef.current?.measureInWindow((x, y, width, height) => {
                if (width > 0 && height > 0) onImagePress(post.uri!, file.name, { x, y, width, height });
              })}>
                <Image source={{ uri: post.uri }} contentFit="contain" style={{ width: contentWidth, height: mediaHeight, backgroundColor: theme.backgroundSelected }} />
              </Pressable>
            ) : (
              <View style={{ minHeight: 76, flexDirection: 'row', alignItems: 'center', gap: 12, padding: 13 }}>
                <View style={{ width: 42, height: 48, borderRadius: 9, alignItems: 'center', justifyContent: 'center', backgroundColor: theme.backgroundElement }}>
                  <Text style={{ color: theme.tint, fontWeight: '800', fontSize: 11 }}>{file.mime.startsWith('video/') ? '▶' : file.name.split('.').at(-1)?.slice(0, 4).toUpperCase() || 'FILE'}</Text>
                </View>
                <View style={{ minWidth: 0, flex: 1, gap: 3 }}>
                  <Text numberOfLines={2} style={{ color: theme.text, fontSize: 14, fontWeight: '600' }}>{file.name}</Text>
                  <Text style={{ color: theme.textSecondary, fontSize: 12 }}>{file.mime.split('/')[0].toUpperCase()} · {file.size < 1024 * 1024 ? `${Math.max(1, Math.round(file.size / 1024))} KB` : `${(file.size / (1024 * 1024)).toFixed(1)} MB`}</Text>
                </View>
              </View>
            )}
          </View>
        ) : null}
      </View>
      {canCollapse ? (
        <Pressable accessibilityRole="button" onPress={() => setContentExpanded((value) => !value)} style={{ alignSelf: 'center', paddingVertical: 7, paddingHorizontal: 12 }}>
          <Text style={{ color: theme.tint, fontSize: 13, fontWeight: '600' }}>{contentExpanded ? 'Collapse post ↑' : 'Show full post ↓'}</Text>
        </Pressable>
      ) : null}

      <View style={{ flexDirection: 'row', justifyContent: 'space-between', alignItems: 'center', gap: 6, marginTop: 10 }}>
        <Pressable accessibilityRole="button" accessibilityLabel="Reply" onPress={onReply} hitSlop={8} style={{ minWidth: 52, alignItems: 'center', gap: 3 }}>
          <ReplyIcon size={17} color={theme.textSecondary} /><Text style={{ color: theme.textSecondary, fontSize: 10 }}>Reply</Text>
        </Pressable>
        <Pressable accessibilityRole="button" accessibilityLabel={file?.mime.startsWith('image/') ? 'Copy image' : 'Copy post'} onPress={() => onCopy(text || (file?.mime.startsWith('image/') ? '' : file?.name) || packet.quote?.preview || '', file?.mime.startsWith('image/') ? post.uri ?? undefined : undefined, file?.name)} hitSlop={8} style={{ minWidth: 52, alignItems: 'center', gap: 3 }}>
          <CopyIcon size={17} color={theme.textSecondary} /><Text style={{ color: theme.textSecondary, fontSize: 10 }}>Copy</Text>
        </Pressable>
        <Pressable accessibilityRole="button" accessibilityLabel="Forward post" onPress={onForward} hitSlop={8} style={{ minWidth: 52, alignItems: 'center', gap: 3 }}>
          <ForwardIcon size={17} color={theme.textSecondary} /><Text style={{ color: theme.textSecondary, fontSize: 10 }}>Forward</Text>
        </Pressable>
        <Pressable accessibilityRole="button" accessibilityLabel="Share post" onPress={onShare} hitSlop={8} style={{ minWidth: 52, alignItems: 'center', gap: 3 }}>
          <ShareIcon size={17} color={theme.textSecondary} /><Text style={{ color: theme.textSecondary, fontSize: 10 }}>Share</Text>
        </Pressable>
        <Pressable accessibilityRole="button" accessibilityLabel="Like post" onPress={onLike} disabled={liked || !likeEnabled} hitSlop={8} style={{ minWidth: 52, alignItems: 'center', gap: 3, opacity: !likeEnabled && !liked ? 0.55 : 1 }}>
          <Text style={{ color: liked ? theme.tint : theme.textSecondary, fontSize: 16 }}>{liked ? '♥' : '♡'}</Text>
          <Text style={{ color: liked ? theme.tint : theme.textSecondary, fontSize: 10 }}>{likeCount}</Text>
        </Pressable>
      </View>

      {post.replyCount > 0 ? <Pressable accessibilityRole="button" accessibilityState={{ expanded: repliesExpanded }} onPress={onToggleReplies} style={{ alignSelf: 'center', paddingTop: 8, paddingHorizontal: 10 }}>
        <Text style={{ color: theme.tint, fontSize: 12, fontWeight: '600' }}>{repliesExpanded ? 'Hide replies ↑' : `${post.replyCount} replies · View ↓`}</Text>
      </Pressable> : null}

      {repliesExpanded ? (
        <View style={{ marginTop: 12, paddingTop: 10, borderTopWidth: 1, borderTopColor: theme.border }}>
          <View style={{ marginLeft: 18, paddingLeft: 12, borderLeftWidth: 2, borderLeftColor: theme.tintMuted }}>
          {replies.map((reply) => {
            const replyText = reply.packet.type === 'message' ? reply.packet.text : '';
            const replyFile = reply.packet.type === 'message' ? reply.packet.file : undefined;
            return (
              <View key={reply.packet.messageId} style={{ flexDirection: 'row', alignItems: 'flex-start', gap: 7, paddingVertical: 8 }}>
                <PlazaAnonymousIcon size={17} color={theme.tint} />
                <View style={{ minWidth: 0, flex: 1, gap: 2 }}>
                  <View style={{ flexDirection: 'row', alignItems: 'center', gap: 5 }}>
                    <Text style={{ color: theme.tint, fontWeight: '700', fontSize: 12 }}>{reply.packet.nickname}</Text>
                    <Text style={{ color: theme.textSecondary, fontSize: 10 }}>REPLY</Text>
                    <Text style={{ color: theme.textSecondary, fontSize: 11 }}>{new Date(reply.receivedAt).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })}</Text>
                  </View>
                  {replyText ? <Text selectable style={{ color: theme.text, fontSize: 14, lineHeight: 20 }}>{replyText}</Text> : null}
                  {replyFile ? <Pressable onPress={() => reply.uri && onFilePress(reply.uri, replyFile.name)}><Text numberOfLines={1} style={{ color: theme.textSecondary, fontSize: 13 }}>↳ {replyFile.name}</Text></Pressable> : null}
                </View>
              </View>
            );
          })}
          </View>
          {post.replyCount > replies.length ? <Text style={{ color: theme.textSecondary, textAlign: 'center', fontSize: 12, paddingVertical: 5 }}>Some older replies are not loaded here.</Text> : null}
        </View>
      ) : null}
    </View>
  );
}
