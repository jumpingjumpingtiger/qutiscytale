import { Redirect, useLocalSearchParams } from 'expo-router';

/** Legacy lab route — redirects to production `/chat/[conversationId]`. */
export default function LabChatRedirect() {
  const params = useLocalSearchParams<{
    conversationId: string;
    from?: string;
    title?: string;
    targetMessageId?: string;
  }>();
  const conversationId = params.conversationId;
  if (!conversationId || Array.isArray(conversationId)) return null;
  const q = new URLSearchParams();
  if (typeof params.from === 'string' && params.from) q.set('from', params.from);
  if (typeof params.title === 'string' && params.title) q.set('title', params.title);
  if (typeof params.targetMessageId === 'string' && params.targetMessageId) {
    q.set('targetMessageId', params.targetMessageId);
  }
  const qs = q.toString();
  return (
    <Redirect
      href={`/chat/${conversationId}${qs ? `?${qs}` : ''}` as `/chat/${string}`}
    />
  );
}
