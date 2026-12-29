import { StyleSheet, Text, View } from 'react-native';
import { InteractionPressable as Pressable } from '@/components/interaction-pressable';

import { Fonts, withThemeAlpha } from '@/constants/theme';
import { useTheme } from '@/hooks/use-theme';
import type { ChatReplyRef } from '@/types/models';

export function ChatQuotePreview({
  replyTo,
  onBubble = false,
  mine = false,
  fullWidth = false,
  inComposer = false,
  onPress,
}: {
  replyTo: ChatReplyRef;
  onBubble?: boolean;
  mine?: boolean;
  fullWidth?: boolean;
  /** WeChat-style muted quote inside the composer input shell. */
  inComposer?: boolean;
  onPress?: () => void;
}) {
  const theme = useTheme();
  const bg = inComposer
    ? theme.backgroundSelected
    : onBubble
      ? mine
        ? withThemeAlpha(theme.bubbleMineText, 0.18)
        : theme.backgroundSelected
      : theme.backgroundElement;
  const nameColor = inComposer
    ? theme.textSecondary
    : onBubble && mine
      ? withThemeAlpha(theme.bubbleMineText, 0.92)
      : theme.tint;
  const previewColor = inComposer
    ? theme.textSecondary
    : onBubble && mine
      ? withThemeAlpha(theme.bubbleMineText, 0.75)
      : theme.textSecondary;

  const body = inComposer ? (
    <Text style={[styles.composerPreview, { color: previewColor }]} numberOfLines={2}>
      {(replyTo.preview || 'Message').trim() || 'Message'}
    </Text>
  ) : (
    <View style={styles.col}>
      <Text style={[styles.name, { color: nameColor, fontFamily: Fonts.rounded }]} numberOfLines={1}>
        {replyTo.senderLabel.trim() || 'Message'}
      </Text>
      <Text style={[styles.preview, { color: previewColor }]} numberOfLines={2}>
        {(replyTo.preview || 'Message').trim() || 'Message'}
      </Text>
    </View>
  );

  if (inComposer) {
    return body;
  }

  const wrapStyle = [
    styles.wrap,
    { backgroundColor: bg },
    fullWidth ? styles.wrapFull : null,
    onBubble ? styles.wrapOnBubble : null,
  ];

  if (onPress) {
    return (
      <Pressable
        accessibilityRole="button"
        accessibilityLabel="Jump to quoted message"
        onPress={onPress}
        style={({ pressed }) => [...wrapStyle, { opacity: pressed ? 0.75 : 1 }]}>
        {body}
      </Pressable>
    );
  }

  return <View style={wrapStyle}>{body}</View>;
}

const styles = StyleSheet.create({
  wrap: {
    borderRadius: 8,
    overflow: 'hidden',
    alignSelf: 'flex-start',
    maxWidth: 260,
  },
  wrapFull: {
    alignSelf: 'stretch',
    maxWidth: '100%',
    minWidth: 0,
  },
  wrapOnBubble: {
    alignSelf: 'stretch',
    width: '100%',
    maxWidth: '100%',
    minWidth: 120,
  },
  composerPreview: {
    fontSize: 14,
    lineHeight: 18,
    opacity: 0.72,
  },
  col: {
    paddingHorizontal: 8,
    paddingVertical: 6,
    gap: 2,
  },
  name: {
    fontSize: 12,
    fontWeight: '700',
  },
  preview: {
    fontSize: 12,
  },
});
