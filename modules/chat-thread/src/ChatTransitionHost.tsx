import { requireNativeView } from 'expo';
import { Platform, StyleSheet, View, type ViewProps } from 'react-native';
import type { PropsWithChildren } from 'react';

export type ChatTransitionHostMode = 'hidden' | 'prepared' | 'opening' | 'open' | 'closing' | 'covered';

export type ChatTransitionHostProps = PropsWithChildren<ViewProps & {
  mode: ChatTransitionHostMode;
  coordinateChats?: boolean;
  startOnListReady?: boolean;
  onTransitionStart?: (event: { nativeEvent: { closing: boolean } }) => void;
  onTransitionEnd?: (event: { nativeEvent: { closing: boolean } }) => void;
  onCloseRequested?: () => void;
}>;

const NativeChatTransitionHost =
  Platform.OS === 'android'
    ? requireNativeView<ChatTransitionHostProps>('ChatThread', 'ChatTransitionHostView')
    : null;

type ChatTransitionParticipantProps = PropsWithChildren<ViewProps & { scope: 'chats' }>;

const NativeChatTransitionParticipant =
  Platform.OS === 'android'
    ? requireNativeView<ChatTransitionParticipantProps>('ChatThread', 'ChatTransitionParticipantView')
    : null;

export function ChatTransitionHost(props: ChatTransitionHostProps) {
  if (!NativeChatTransitionHost) {
    return <View {...props} style={[styles.fill, props.style]} />;
  }
  return <NativeChatTransitionHost {...props} style={[styles.fill, props.style]} />;
}

export function ChatTransitionParticipant(props: ChatTransitionParticipantProps) {
  if (!NativeChatTransitionParticipant) {
    return <View {...props} style={props.style} />;
  }
  return <NativeChatTransitionParticipant {...props} />;
}

const styles = StyleSheet.create({
  fill: {
    ...StyleSheet.absoluteFill,
  },
});
