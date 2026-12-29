import { Redirect, useLocalSearchParams } from 'expo-router';

/**
 * Legacy `/group/[groupId]` chat entry — redirects to the unified chat route
 * (`/chat/group:{groupId}`) used by native ChatThread.
 */
export default function GroupChatRedirect() {
  const { groupId, from, title, online, total } = useLocalSearchParams<{
    groupId: string;
    from?: string;
    title?: string;
    online?: string;
    total?: string;
  }>();
  if (!groupId || Array.isArray(groupId)) return null;
  const q = new URLSearchParams();
  if (typeof from === 'string' && from) q.set('from', from);
  if (typeof title === 'string' && title) q.set('title', title);
  if (typeof online === 'string' && online) q.set('online', online);
  if (typeof total === 'string' && total) q.set('total', total);
  const qs = q.toString();
  return (
    <Redirect href={`/chat/group:${groupId}${qs ? `?${qs}` : ''}` as `/chat/${string}`} />
  );
}
