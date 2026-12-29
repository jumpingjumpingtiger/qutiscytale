import { AppAlert as Alert } from '@/components/app-alert';
import {memo, useEffect, useMemo, useRef } from 'react';
import {
  ActivityIndicator, Share, StyleSheet, Text, TouchableWithoutFeedback, View} from 'react-native';
import { InteractionPressable as Pressable } from '@/components/interaction-pressable';
import * as Clipboard from 'expo-clipboard';
import { router } from 'expo-router';
import { KeyboardController } from 'react-native-keyboard-controller';
import Animated, {
  Easing,
  useAnimatedStyle,
  useSharedValue,
  withTiming,
} from 'react-native-reanimated';

import { type ChatMenuAction } from '@/components/chat-message-menu';
import { ChatFileBubble } from '@/components/chat-file-bubble';
import { ChatQuotePreview } from '@/components/chat-quote-preview';
import { IdentityAvatar } from '@/components/identity-avatar';
import {
  DeleteIcon,
  CopyIcon,
  ForwardIcon,
  OpenExternalIcon,
  ReplyIcon,
  SaveToDeviceIcon,
  ShareIcon,
} from '@/components/qr-icons';
import { DEFAULT_AVATAR_ID } from '@/constants/avatars';
import { ChatType, Fonts, Spacing, withThemeAlpha } from '@/constants/theme';
import { useTheme } from '@/hooks/use-theme';
import { chatFileKind } from '@/services/chat-file-preview';
import { getChatFileProgress, parseChatFileDescriptor } from '@/services/chat-files';
import { openLocalFile, saveLocalFile, shareLocalFile } from '@/services/chat-media-actions';
import { buildReplyRef, parseReplyText } from '@/services/chat-reply';
import { SYS, parseSystemPayload } from '@/services/system-protocol';
import type { ChatReplyRef, GroupDiscoverPayload, Message } from '@/types/models';
import { requestChatComposerFocus } from '@/utils/chat-ime';
import { dismissChatMessageMenu, presentChatMessageMenu } from '@/utils/chat-message-menu-bridge';
import { claimChatMessageEnter } from '@/utils/chat-message-enter';
import { useMessageRowRenderDiag } from '@/utils/chat-render-diag';

function parseInviteLink(plaintext: string | null | undefined): GroupDiscoverPayload | null {
  if (!plaintext?.startsWith(SYS.groupInviteLink)) return null;
  const body = parseSystemPayload<GroupDiscoverPayload>(plaintext, SYS.groupInviteLink);
  if (!body || body.kind !== 'group_discover' || !body.groupId) return null;
  return body;
}

type ProfileShare =
  | { kind: 'identity'; identityId: string; publicKey: string; encPublicKey?: string; nickname: string }
  | { kind: 'plaza'; plazaId: string; name: string };

function parseProfileShare(plaintext: string | null | undefined): ProfileShare | null {
  if (!plaintext?.startsWith(SYS.profileShareLink)) return null;
  const body = parseSystemPayload<ProfileShare>(plaintext, SYS.profileShareLink);
  if (body?.kind === 'identity' && body.identityId && body.publicKey && body.nickname) return body;
  if (body?.kind === 'plaza' && body.plazaId && body.name) return body;
  return null;
}

type MessageBubbleProps = {
  message: Message;
  /** When set, treats senderIdentityId match as own bubble (group roster sync). */
  selfIdentityId?: string;
  senderLabel?: string;
  selfLabel?: string;
  showSender?: boolean;
  avatarId?: number | null;
  receivedCount?: number;
  onReply?: (ref: ChatReplyRef) => void;
  onQuotePress?: (messageId: string) => void;
  onAvatarPress?: () => void;
  onDelete?: (messageId: string) => void;
  highlighted?: boolean;
};

/** Compare message fields that affect bubble body layout (not delivery status). */
function messageBodyEqual(a: Message, b: Message): boolean {
  return (
    a.messageId === b.messageId &&
    a.plaintext === b.plaintext &&
    a.ciphertext === b.ciphertext &&
    a.messageType === b.messageType &&
    a.createdAt === b.createdAt &&
    a.isOutgoing === b.isOutgoing &&
    a.senderIdentityId === b.senderIdentityId &&
    a.conversationId === b.conversationId &&
    a.groupId === b.groupId &&
    a.orderId === b.orderId
  );
}

function bubbleContentPropsEqual(
  prev: MessageBubbleProps,
  next: MessageBubbleProps
): boolean {
  const file =
    prev.message.messageType === 'file' || next.message.messageType === 'file';
  return (
    messageBodyEqual(prev.message, next.message) &&
    (!file || prev.message.deliveryStatus === next.message.deliveryStatus) &&
    prev.selfIdentityId === next.selfIdentityId &&
    prev.highlighted === next.highlighted &&
    prev.senderLabel === next.senderLabel &&
    prev.selfLabel === next.selfLabel &&
    prev.showSender === next.showSender &&
    prev.avatarId === next.avatarId
    // Callbacks omitted: parents often pass fresh arrows; comparing them forced
    // every visible row to re-paint on each append (per-row refresh).
  );
}

function bubbleRowPropsEqual(prev: MessageBubbleProps, next: MessageBubbleProps): boolean {
  return (
    bubbleContentPropsEqual(prev, next) &&
    prev.receivedCount === next.receivedCount &&
    prev.message.deliveryStatus === next.message.deliveryStatus
  );
}

/** Telegram ChatListItemAnimator.DEFAULT_DURATION is 250ms; ease-out reads snappier. */
const ENTER_MS = 220;
const ENTER_SLIDE_PX = 28;

/**
 * Content-only slide. No opacity fade — semi-transparent rows + list recycle
 * read as ghosting while scrolling / keyboard welding.
 */
function useNewMessageSlide(play: boolean, mine: boolean, enterKey: string) {
  const progress = useSharedValue(play ? 0 : 1);
  const startedRef = useRef(false);
  useEffect(() => {
    startedRef.current = false;
    progress.value = play ? 0 : 1;
  }, [enterKey, play, progress]);
  useEffect(() => {
    if (!play || startedRef.current) return;
    startedRef.current = true;
    progress.value = withTiming(1, {
      duration: ENTER_MS,
      easing: Easing.out(Easing.cubic),
    });
  }, [play, progress, enterKey]);
  return useAnimatedStyle(() => {
    const t = progress.value;
    const from = mine ? ENTER_SLIDE_PX : -ENTER_SLIDE_PX;
    return {
      transform: [{ translateX: from * (1 - t) }],
    };
  }, [mine, progress]);
}

type StatusFooterProps = {
  deliveryStatus: Message['deliveryStatus'];
  isGroup: boolean;
  receivedCount?: number;
};

const MessageStatusFooter = memo(function MessageStatusFooter({
  deliveryStatus,
  isGroup,
  receivedCount = 0,
}: StatusFooterProps) {
  const theme = useTheme();
  const queued = deliveryStatus === 'pending' || deliveryStatus === 'paused';
  const statusLabel = queued
    ? 'queued'
    : deliveryStatus;
  if (!statusLabel) return <View style={styles.statusSlot} />;

  if (isGroup) {
    return (
      <View style={[styles.statusRow, styles.statusRowMine, styles.statusSlot]}>
        {queued ? <ActivityIndicator size="small" color={theme.textSecondary} /> : null}
        <Text
          style={[styles.status, { color: theme.textSecondary }]}
          numberOfLines={1}>
          {statusLabel} ·{' '}
        </Text>
        <Text
          style={[styles.status, styles.statusCount, { color: theme.textSecondary }]}
          numberOfLines={1}
          accessibilityLabel={`${receivedCount} received`}>
          {receivedCount}
        </Text>
        <Text
          style={[styles.status, { color: theme.textSecondary }]}
          numberOfLines={1}>
          {' '}
          received
        </Text>
      </View>
    );
  }

  return (
    <View style={[styles.statusRow, styles.statusRowMine, styles.statusSlot]}>
      {queued ? <ActivityIndicator size="small" color={theme.textSecondary} /> : null}
      <Text
        style={[styles.status, { color: theme.textSecondary }]}
        numberOfLines={1}>
        {statusLabel}
      </Text>
    </View>
  );
}, (prev, next) =>
  prev.deliveryStatus === next.deliveryStatus &&
  prev.isGroup === next.isGroup &&
  prev.receivedCount === next.receivedCount
);

export const MessageBubble = memo(MessageBubbleInner, bubbleRowPropsEqual);

function MessageBubbleInner(props: MessageBubbleProps) {
  const onRowLayout = useMessageRowRenderDiag(props.message.messageId);
  const theme = useTheme();
  const mine =
    props.message.isOutgoing ||
    Boolean(props.selfIdentityId && props.message.senderIdentityId === props.selfIdentityId);
  const isGroup = props.message.groupId != null;
  const isSystem = props.message.messageType === 'system';

  // Prefer uiRowKey so pending→sent remounts still finish the same slide.
  // Re-claim when recycleItems reuses this instance for a different row.
  // Hooks must run unconditionally — recycle can swap system ↔ chat rows.
  const enterKey = props.message.uiRowKey ?? props.message.messageId;
  const playEnterGateRef = useRef<{ key: string; play: boolean } | null>(null);
  if (!isSystem) {
    if (!playEnterGateRef.current || playEnterGateRef.current.key !== enterKey) {
      playEnterGateRef.current = {
        key: enterKey,
        play: claimChatMessageEnter({
          messageId: enterKey,
          enabled: true,
        }),
      };
    }
  }
  const playEnter = !isSystem && (playEnterGateRef.current?.play ?? false);
  const slideStyle = useNewMessageSlide(playEnter, mine, enterKey);

  if (isSystem) {
    return <MessageBubbleColContent {...props} />;
  }

  return (
    <View
      onLayout={onRowLayout}
      style={[
        styles.wrap,
        mine ? styles.mine : styles.theirs,
        { backgroundColor: theme.background },
        props.highlighted
          ? {
              backgroundColor: theme.tintMuted,
              borderRadius: 14,
              marginHorizontal: -4,
              paddingHorizontal: 4,
              paddingVertical: 4,
            }
          : null,
      ]}>
      <Animated.View style={[styles.messageRow, mine ? styles.messageRowMine : undefined, slideStyle]}>
        <IdentityAvatar
          avatarId={props.avatarId ?? DEFAULT_AVATAR_ID}
          size={32}
          style={styles.avatar}
          onPress={props.onAvatarPress}
        />
        <View style={[styles.bubbleCol, mine ? styles.bubbleColMine : styles.bubbleColTheirs]}>
          <MessageBubbleColContent {...props} />
          {mine ? (
            <MessageStatusFooter
              deliveryStatus={props.message.deliveryStatus}
              isGroup={isGroup}
              receivedCount={props.receivedCount}
            />
          ) : null}
        </View>
      </Animated.View>
    </View>
  );
}

const MessageBubbleColContent = memo(function MessageBubbleColContent({
  message,
  selfIdentityId,
  senderLabel,
  selfLabel,
  showSender = false,
  avatarId,
  receivedCount,
  onReply,
  onQuotePress,
  onAvatarPress,
  onDelete,
  highlighted = false,
}: MessageBubbleProps) {
  const theme = useTheme();
  const bubbleRef = useRef<View>(null);
  const onRowLayout = useMessageRowRenderDiag(message.messageId);
  const imeWasOpenForMenuRef = useRef(false);
  const mine =
    message.isOutgoing ||
    Boolean(selfIdentityId && message.senderIdentityId === selfIdentityId);
  const isGroup = message.groupId != null;
  const queued = mine && message.deliveryStatus === 'pending';
  const { text: displayText, replyTo: quotedFromText } = parseReplyText(message.plaintext);
  const invite = parseInviteLink(displayText);
  const profileShare = parseProfileShare(displayText);
  const fileDesc = message.messageType === 'file' ? parseChatFileDescriptor(message.plaintext) : null;
  const fileProgress = fileDesc ? getChatFileProgress(fileDesc.fileId) : null;
  const quoted = fileDesc?.replyTo ?? quotedFromText;
  const isBareImage =
    Boolean(fileDesc) && chatFileKind(fileDesc!.mime, fileDesc!.fileName) === 'image';
  const canCopy =
    message.messageType === 'text' &&
    displayText.length > 0 &&
    !invite && !profileShare;
  const canReply = Boolean(onReply) && message.messageType !== 'system';

  const canForward =
    message.messageType === 'text' && displayText.length > 0 && !invite && !profileShare;
  const canDelete = Boolean(onDelete) && message.messageType !== 'system';

  const actions = useMemo((): ChatMenuAction[] => {
    const list: ChatMenuAction[] = [];
    if (canReply && onReply) {
      list.push({
        key: 'reply',
        label: 'Reply',
        Icon: ReplyIcon,
        onPress: () => {
          const ref = buildReplyRef(message, senderLabel, selfLabel);
          if (ref) onReply(ref);
          if (!imeWasOpenForMenuRef.current) {
            requestAnimationFrame(() => requestChatComposerFocus());
          }
        },
      });
    }
    if (canCopy) {
      list.push({
        key: 'copy',
        label: 'Copy',
        Icon: CopyIcon,
        onPress: () => {
          void onCopy();
        },
      });
    }
    if (canDelete && onDelete) {
      list.push({
        key: 'delete',
        label: 'Delete',
        Icon: DeleteIcon,
        destructive: true,
        onPress: () => {
          Alert.alert('Delete message?', 'Removes this message on this device only.', [
            { text: 'Cancel', style: 'cancel' },
            {
              text: 'Delete',
              style: 'destructive',
              onPress: () => onDelete(message.messageId),
            },
          ]);
        },
      });
    }
    if (canForward) {
      list.push({
        key: 'forward',
        label: 'Forward',
        Icon: ForwardIcon,
        onPress: () => {
          void Share.share({ message: displayText });
        },
      });
    }
    const uri = fileProgress?.localUri;
    if (fileDesc && uri) {
      const kind = chatFileKind(fileDesc.mime, fileDesc.fileName);
      if (kind === 'image') {
        list.push({
          key: 'save',
          label: 'Save',
          Icon: SaveToDeviceIcon,
          onPress: () => {
            void saveLocalFile(uri, fileDesc.fileName)
              .then(() => Alert.alert('Saved', 'Saved to gallery / Files.'))
              .catch((e) =>
                Alert.alert('Save failed', e instanceof Error ? e.message : 'Unknown error')
              );
          },
        });
      } else {
        list.push({
          key: 'open',
          label: 'Open',
          Icon: OpenExternalIcon,
          onPress: () => {
            void openLocalFile(uri, fileDesc.fileName).catch((e) =>
              Alert.alert('Open failed', e instanceof Error ? e.message : 'Unknown error')
            );
          },
        });
      }
      list.push({
        key: 'share',
        label: 'Share',
        Icon: ShareIcon,
        onPress: () => {
          void shareLocalFile(uri, fileDesc.fileName).catch((e) =>
            Alert.alert('Share failed', e instanceof Error ? e.message : 'Unknown error')
          );
        },
      });
      if (kind !== 'image') {
        list.push({
          key: 'save',
          label: 'Save',
          Icon: SaveToDeviceIcon,
          onPress: () => {
            void saveLocalFile(uri, fileDesc.fileName)
              .then(() => Alert.alert('Saved', 'Saved to Files / Downloads.'))
              .catch((e) =>
                Alert.alert('Save failed', e instanceof Error ? e.message : 'Unknown error')
              );
          },
        });
      }
    }
    return list;
  }, [
    canCopy,
    canDelete,
    canForward,
    canReply,
    displayText,
    fileDesc,
    fileProgress?.localUri,
    message,
    onDelete,
    onReply,
    selfLabel,
    senderLabel,
  ]);

  async function onCopy() {
    if (!displayText) return;
    await Clipboard.setStringAsync(displayText);
  }

  function openActions() {
    if (actions.length === 0) return;

    // Remember IME only for Reply focus restore — never dismiss/hold/freeze the
    // keyboard or list while showing the menu. Telegram/WhatsApp keep the chat
    // viewport frozen and overlay the action card on the measured bubble.
    const kbHeight = KeyboardController.state().height;
    imeWasOpenForMenuRef.current =
      KeyboardController.isVisible() || kbHeight > 0;

    function measureAndPresent(retry = 0) {
      // pageX/pageY are screen coords — OverKeyboardView is a separate
      // WindowManager panel; measureInWindow (activity window) is offset by
      // the status bar on MIUI and leaves a huge gap above the bubble.
      bubbleRef.current?.measure((_x, _y, width, height, pageX, pageY) => {
        if (width <= 0 || height <= 0) {
          if (retry < 4) {
            requestAnimationFrame(() => measureAndPresent(retry + 1));
          }
          return;
        }
        presentChatMessageMenu({
          anchor: { x: pageX, y: pageY, width, height },
          actions,
          preserveIme: true,
          onClose: closeActions,
        });
      });
    }

    // One frame after long-press so the finger-up does not land on the new
    // backdrop; backdrop itself also ignores presses for the first 300ms.
    requestAnimationFrame(() => measureAndPresent());
  }

  function closeActions() {
    dismissChatMessageMenu();
    // Do not touch keyboard layout on close — leave IME exactly as it was.
    // Reply already calls requestChatComposerFocus when needed.
    imeWasOpenForMenuRef.current = false;
  }

  const mineBubbleBg = theme.bubbleMine;
  const mineBubbleText = theme.bubbleMineText;
  const theirsBubbleBg = theme.bubbleTheirs;

  const bubbleColors = mine
    ? { backgroundColor: mineBubbleBg, borderWidth: 0 as const, borderColor: 'transparent' as const }
    : { backgroundColor: theirsBubbleBg, borderWidth: 0 as const, borderColor: 'transparent' as const };

  if (message.messageType === 'system') {
    if (message.messageId === 'sys-unread-separator') {
      return (
        <View style={styles.unreadSepWrap} accessibilityRole="header" onLayout={onRowLayout}>
          <View style={[styles.unreadSepLine, { backgroundColor: theme.border }]} />
          <Text style={[styles.unreadSepText, { color: theme.textSecondary }]}>
            {message.plaintext ?? 'Unread messages'}
          </Text>
          <View style={[styles.unreadSepLine, { backgroundColor: theme.border }]} />
        </View>
      );
    }
    return (
      <View style={styles.systemWrap} onLayout={onRowLayout}>
        <Text style={[styles.systemText, { color: theme.textSecondary }]} numberOfLines={2}>
          {message.plaintext ?? ''}
        </Text>
      </View>
    );
  }

  const senderColor = mine ? withThemeAlpha(theme.bubbleMineText, 0.82) : theme.tint;
  const bodyColor = mine ? mineBubbleText : theme.bubbleTheirsText;
  const metaTimeColor = mine ? withThemeAlpha(theme.bubbleMineText, 0.75) : theme.textSecondary;
  const showSenderLine = showSender && !mine;

  return (
    <>
          {showSenderLine && fileDesc ? (
            <Text numberOfLines={1} style={[styles.senderOutside, { color: senderColor }]}>
              {senderLabel ||
                message.senderIdentityId.slice(0, 8)}
            </Text>
          ) : null}
          {fileDesc ? (
            <View
              ref={bubbleRef}
              collapsable={false}
              style={[
                styles.bubble,
                styles.bubbleFile,
                mine ? styles.bubbleAlignMine : styles.bubbleAlignTheirs,
              ]}>
              {quoted ? (
                <View style={styles.quoteWrap}>
                  <ChatQuotePreview
                    replyTo={quoted}
                    onPress={
                      onQuotePress
                        ? () => onQuotePress(quoted.messageId)
                        : undefined
                    }
                  />
                </View>
              ) : null}
              <ChatFileBubble
                desc={fileDesc}
                progress={fileProgress}
                mine={mine}
                queued={queued}
                onLongPress={openActions}
              />
              {!isBareImage ? (
                <View style={[styles.metaRow, mine ? styles.metaRowMine : undefined]}>
                  <Text style={[styles.time, { color: theme.textSecondary }]}>
                    {new Date(message.createdAt).toLocaleTimeString([], {
                      hour: '2-digit',
                      minute: '2-digit',
                    })}
                  </Text>
                </View>
              ) : null}
            </View>
          ) : (
            <View ref={bubbleRef} collapsable={false}>
            {/*
              TouchableWithoutFeedback: MIUI Pressable still flashes white on the
              bubble (and text) even with android_ripple transparent.
            */}
            <TouchableWithoutFeedback onLongPress={openActions} delayLongPress={280}>
              <View
                style={[
                  styles.bubble,
                  mine ? styles.bubbleAlignMine : styles.bubbleAlignTheirs,
                  bubbleColors,
                ]}>
              {showSenderLine ? (
                <Text numberOfLines={1} style={[styles.sender, { color: senderColor }]}>
                  {senderLabel || message.senderIdentityId.slice(0, 8)}
                </Text>
              ) : null}
              {quoted ? (
                <View style={styles.quoteWrap}>
                  <ChatQuotePreview
                    replyTo={quoted}
                    onBubble
                    mine={mine}
                    fullWidth
                    onPress={
                      onQuotePress
                        ? () => onQuotePress(quoted.messageId)
                        : undefined
                    }
                  />
                </View>
              ) : null}
              {profileShare ? (
                <Pressable accessibilityRole="button"
                  accessibilityLabel={profileShare.kind === 'identity' ? `Open shared profile ${profileShare.nickname}` : `Open shared plaza ${profileShare.name}`}
                  disabled={mine}
                  onPress={() => {
                    if (mine) return;
                    if (profileShare.kind === 'identity') {
                      router.push({ pathname: '/identity-share-open', params: { payload: encodeURIComponent(JSON.stringify(profileShare)) } } as never);
                    } else {
                      router.push({ pathname: '/plaza-info', params: { plazaId: profileShare.plazaId, name: profileShare.name } });
                    }
                  }}
                  style={({ pressed }) => [styles.inviteCard, {
                    borderColor: mine ? withThemeAlpha(theme.bubbleMineText, 0.35) : theme.border,
                    opacity: pressed && !mine ? 0.75 : 1,
                  }]}>
                  <Text style={[styles.inviteTitle, { color: mine ? mineBubbleText : theme.tint, fontFamily: Fonts.rounded }]}>
                    {profileShare.kind === 'identity' ? `Contact · ${profileShare.nickname}` : `Plaza · ${profileShare.name}`}
                  </Text>
                  <Text style={[styles.inviteHint, { color: mine ? withThemeAlpha(theme.bubbleMineText, 0.75) : theme.textSecondary }]}>
                    {mine ? 'Shared card' : profileShare.kind === 'identity' ? 'Tap to view profile' : 'Tap to open plaza'}
                  </Text>
                </Pressable>
              ) : invite ? (
                <Pressable
                  accessibilityRole="button"
                  accessibilityLabel={`Open invite to ${invite.groupName}`}
                  disabled={mine}
                  onPress={() => {
                    if (mine) return;
                    router.push({
                      pathname: '/invite-open',
                      params: {
                        payload: encodeURIComponent(JSON.stringify(invite)),
                      },
                    } as never);
                  }}
                  style={({ pressed }) => [
                    styles.inviteCard,
                    {
                      borderColor: mine ? withThemeAlpha(theme.bubbleMineText, 0.35) : theme.border,
                      opacity: pressed && !mine ? 0.75 : 1,
                    },
                  ]}>
                  <Text
                    style={[
                      styles.inviteTitle,
                      {
                        color: mine ? mineBubbleText : theme.tint,
                        fontFamily: Fonts.rounded,
                      },
                    ]}>
                    Group invite · {invite.groupName}
                  </Text>
                  <Text
                    style={[
                      styles.inviteHint,
                      {
                        color: mine ? withThemeAlpha(theme.bubbleMineText, 0.75) : theme.textSecondary,
                      },
                    ]}>
                    {mine ? 'Sent — they can tap to request join' : 'Tap to request join'}
                  </Text>
                </Pressable>
              ) : displayText.trim() || !quoted ? (
                <Text
                  allowFontScaling
                  style={[
                    styles.body,
                    {
                      color: bodyColor,
                      fontFamily: Fonts.rounded,
                    },
                  ]}>
                  {displayText.trim() || '[encrypted]'}
                </Text>
              ) : null}
              <View style={[styles.metaRow, mine ? styles.metaRowMine : undefined]}>
                <Text style={[styles.time, { color: metaTimeColor }]}>
                  {new Date(message.createdAt).toLocaleTimeString([], {
                    hour: '2-digit',
                    minute: '2-digit',
                  })}
                </Text>
              </View>
              </View>
            </TouchableWithoutFeedback>
            </View>
          )}
          {isBareImage ? (
            <View style={[styles.metaRow, mine ? styles.metaRowMine : undefined, styles.metaBelow]}>
              <Text style={[styles.time, { color: theme.textSecondary }]}>
                {new Date(message.createdAt).toLocaleTimeString([], {
                  hour: '2-digit',
                  minute: '2-digit',
                })}
              </Text>
            </View>
          ) : null}
    </>
  );
}, bubbleContentPropsEqual);

const styles = StyleSheet.create({
  wrap: {
    width: '100%',
    alignSelf: 'stretch',
    paddingHorizontal: Spacing.three,
    paddingVertical: 4,
  },
  systemWrap: {
    alignItems: 'center',
    paddingHorizontal: Spacing.three,
    paddingVertical: 6,
  },
  systemText: {
    fontSize: 12,
    textAlign: 'center',
  },
  unreadSepWrap: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 10,
    paddingHorizontal: Spacing.three,
    paddingVertical: 12,
  },
  unreadSepLine: {
    flex: 1,
    height: StyleSheet.hairlineWidth,
  },
  unreadSepText: {
    fontSize: 12,
    fontWeight: '500',
    flexShrink: 0,
  },
  mine: {
    alignItems: 'flex-end',
  },
  theirs: {
    alignItems: 'flex-start',
  },
  messageRow: {
    maxWidth: '88%',
    flexDirection: 'row',
    alignItems: 'flex-end',
    gap: 8,
  },
  messageRowMine: {
    flexDirection: 'row-reverse',
  },
  bubbleCol: {
    maxWidth: '100%',
    flexShrink: 1,
  },
  bubbleColMine: {
    alignItems: 'flex-end',
  },
  bubbleColTheirs: {
    alignItems: 'flex-start',
  },
  avatar: {
    flexShrink: 0,
  },
  bubble: {
    borderRadius: 16,
    paddingHorizontal: 12,
    paddingVertical: 8,
    maxWidth: '100%',
  },
  // UI-44: bubble width follows content only — do not stretch to status line.
  bubbleAlignMine: {
    alignSelf: 'flex-end',
  },
  bubbleAlignTheirs: {
    alignSelf: 'flex-start',
  },
  bubbleFile: {
    borderWidth: 0,
    backgroundColor: 'transparent',
    paddingHorizontal: 0,
    paddingVertical: 0,
    borderRadius: 0,
  },
  sender: {
    fontSize: ChatType.sender,
    fontWeight: '600',
    marginBottom: 2,
  },
  senderOutside: {
    fontSize: ChatType.sender,
    fontWeight: '600',
    marginBottom: 4,
    paddingHorizontal: 2,
  },
  quoteWrap: {
    marginBottom: 6,
    alignSelf: 'stretch',
    width: '100%',
  },
  body: {
    fontSize: ChatType.body,
    lineHeight: ChatType.bodyLineHeight,
  },
  inviteCard: {
    borderWidth: StyleSheet.hairlineWidth,
    borderRadius: 10,
    paddingHorizontal: 10,
    paddingVertical: 8,
    gap: 2,
  },
  inviteTitle: {
    fontSize: ChatType.body,
    fontWeight: '600',
  },
  inviteHint: {
    fontSize: ChatType.sender,
  },
  time: {
    marginTop: 0,
    fontSize: ChatType.meta,
  },
  metaRow: {
    marginTop: 4,
    flexDirection: 'row',
    alignItems: 'center',
    gap: 8,
  },
  metaBelow: {
    paddingHorizontal: 2,
  },
  metaRowMine: {
    justifyContent: 'flex-end',
  },
  statusRow: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'flex-end',
    marginTop: 2,
    paddingHorizontal: 4,
    minHeight: 16,
    // Wider than short bubbles is fine — must not stretch the bubble (UI-44).
    alignSelf: 'flex-end',
  },
  statusRowMine: {
    justifyContent: 'flex-end',
  },
  /** Fixed slot — status text changes must not shift row height. */
  statusSlot: {
    height: 18,
    overflow: 'hidden',
  },
  status: {
    fontSize: ChatType.meta,
  },
  // Reserve ~3 digits (0–255) so 0→1→10→100 does not reflow the line.
  statusCount: {
    minWidth: 22,
    textAlign: 'right',
    fontVariant: ['tabular-nums'],
  },
});
