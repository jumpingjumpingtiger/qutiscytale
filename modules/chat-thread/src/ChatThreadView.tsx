import { requireNativeModule, requireNativeView } from 'expo';
import { forwardRef, useImperativeHandle, useLayoutEffect, useRef } from 'react';
import { Platform, StyleSheet, View, type ViewProps } from 'react-native';
import Animated, { useAnimatedProps } from 'react-native-reanimated';
import { useReanimatedKeyboardAnimation } from 'react-native-keyboard-controller';

import type { ChatThreadViewProps } from './ChatThread.types';

export type ChatThreadViewHandle = {
  prepareMediaSend(): Promise<void>;
  clearHistory?(): Promise<void>;
  resolveAvatarSource(messageId: string): Promise<{ x: number; y: number; width: number; height: number } | null>;
};

const NativeView =
  Platform.OS === 'android'
    ? requireNativeView<ChatThreadViewProps>('ChatThread', 'ChatThreadView')
    : null;
const AnimatedNativeView = NativeView ? Animated.createAnimatedComponent(NativeView) : null;

const EmbeddedChatThreadView = forwardRef<ChatThreadViewHandle, ChatThreadViewProps>(function EmbeddedChatThreadView(props, ref) {
  const nativeRef = useRef<React.ComponentRef<NonNullable<typeof AnimatedNativeView>> | null>(null);
  useImperativeHandle(ref, () => ({
    resolveAvatarSource: (messageId) =>
      (nativeRef.current as unknown as ChatThreadViewHandle | null)?.resolveAvatarSource?.(messageId) ?? Promise.resolve(null),
    prepareMediaSend: () =>
      (nativeRef.current as unknown as ChatThreadViewHandle | null)?.prepareMediaSend() ?? Promise.resolve(),
    clearHistory: () => Promise.reject(new Error('Native chat history action is unavailable')),
  }), []);
  const { height } = useReanimatedKeyboardAnimation();
  const keyboardProps = useAnimatedProps(() => ({
    // Keep sub-dp progress; Android rounds once after converting to physical px.
    keyboardHeight: Math.max(0, -height.value),
  }));
  if (!AnimatedNativeView) {
    return <View style={[styles.missing, { backgroundColor: props.backgroundColor ?? styles.missing.backgroundColor }, props.style as ViewProps['style']]} />;
  }
  return <AnimatedNativeView {...props} animatedProps={keyboardProps} ref={nativeRef} />;
});

type RuntimeEvent = { sessionId: number; name: string; payload: Record<string, unknown> };
const runtime = Platform.OS === 'android' ? requireNativeModule<{
  addListener(name: 'onNativeChatEvent', callback: (event: RuntimeEvent) => void): { remove(): void };
  attachNativeChatBusiness(id: number): Promise<void>;
  updateNativeChat(id: number, raw: string, messages: ChatThreadViewProps['messages']): Promise<void>;
  clearNativeChatHistory(id: number): Promise<void>;
  closeNativeChat(id: number): Promise<void>;
  detachNativeChatBusiness(id: number): Promise<void>;
  prepareNativeChatMedia(id: number): Promise<void>;
  resolveNativeChatAvatar(id: number, message: string): Promise<{ x: number; y: number; width: number; height: number } | null>;
}>('ChatThread') : null;

const StandaloneChatThreadView = forwardRef<ChatThreadViewHandle, ChatThreadViewProps>(function StandaloneChatThreadView(props, ref) {
  const callbacks = useRef(props);
  callbacks.current = props;
  const id = props.nativeSessionId ?? 0;
  useImperativeHandle(ref, () => ({
    prepareMediaSend: () => runtime!.prepareNativeChatMedia(id),
    clearHistory: () => runtime!.clearNativeChatHistory(id),
    resolveAvatarSource: (message) => runtime!.resolveNativeChatAvatar(id, message),
  }), [id]);
  useLayoutEffect(() => {
    if (!id) return;
    const subscription = runtime!.addListener('onNativeChatEvent', (event) => {
      if (event.sessionId !== id) return;
      const callback = (callbacks.current as unknown as Record<string, unknown>)[event.name];
      if (typeof callback === 'function') callback({ nativeEvent: event.payload });
    });
    void runtime!.attachNativeChatBusiness(id);
    return () => { subscription.remove(); void runtime!.detachNativeChatBusiness(id); };
  }, [id]);
  const raw = JSON.stringify(Object.fromEntries(Object.entries(props).filter(([key, value]) =>
    typeof value !== 'function' && !['messages', 'style', 'children', 'ref'].includes(key))));
  useLayoutEffect(() => {
    if (!id) return;
    void runtime!.updateNativeChat(id, raw, props.messages).catch((error: unknown) => {
      callbacks.current.onNativeSessionError?.({ nativeEvent: {
        conversationId: '', message: error instanceof Error ? error.message : String(error),
      } });
    });
  }, [id, raw, props.messages]);
  return null;
});
const ChatThreadView = forwardRef<ChatThreadViewHandle, ChatThreadViewProps>(function ChatThreadView(props, ref) {
  return props.nativeWindow && Platform.OS === 'android'
    ? <StandaloneChatThreadView {...props} ref={ref} />
    : <EmbeddedChatThreadView {...props} ref={ref} />;
});

export default ChatThreadView;

const styles = StyleSheet.create({
  missing: {
    flex: 1,
    backgroundColor: '#F1F5F9',
  },
});
