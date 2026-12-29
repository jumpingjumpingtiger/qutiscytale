import { useEffect, useMemo } from 'react';
import { router, useLocalSearchParams } from 'expo-router';
import type { NativeChatHostTarget } from '@/utils/native-chat-host';
import { presentNativeChat } from '@/utils/native-chat-host';

/** Android deep links hand off directly to the native Chat window owner. */
export default function NativeChatRoute() {
  const { conversationId, from, title, online, total, targetMessageId, returnTo } = useLocalSearchParams<{
    conversationId: string; from?: string; title?: string; online?: string;
    total?: string; targetMessageId?: string; returnTo?: string;
  }>();
  const target = useMemo<NativeChatHostTarget | null>(() =>
    typeof conversationId === 'string' && conversationId.length > 0
      ? { conversationId, from, title, online, total, targetMessageId, returnTo } : null,
    [conversationId, from, title, online, total, targetMessageId, returnTo]);

  useEffect(() => {
    if (!target) return;
    // Establish a real underlying home so native Chat closes synchronously
    // into Chats without waiting for Expo Router's back acknowledgement.
    router.replace('/(tabs)/chats');
    presentNativeChat({ ...target, entryPath: '/chats', resetStack: true });
  }, [target]);

  return null;
}
