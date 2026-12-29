import { useMemo } from 'react';
import { useLocalSearchParams } from 'expo-router';
import { LabThreadScreen } from '@/lab/new-chats';
import type { NativeChatHostTarget } from '@/utils/native-chat-host';

/** Non-Android compatibility route for the JS-backed chat implementation. */
export default function ChatRoute() {
  const { conversationId, from, title, online, total, targetMessageId, returnTo } = useLocalSearchParams<{
    conversationId: string; from?: string; title?: string; online?: string;
    total?: string; targetMessageId?: string; returnTo?: string;
  }>();
  const target = useMemo<NativeChatHostTarget | null>(() =>
    typeof conversationId === 'string' && conversationId.length > 0
      ? { conversationId, from, title, online, total, targetMessageId, returnTo } : null,
    [conversationId, from, title, online, total, targetMessageId, returnTo]);
  if (!target) return null;
  return <LabThreadScreen key={target.conversationId} conversationId={target.conversationId} />;
}
