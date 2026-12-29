import { useLocalSearchParams } from 'expo-router';
import { useNativeDetail } from '@/components/native-detail';
import { useMemo, useRef } from 'react';
import { NativeHostedPage } from '@/components/native-hosted-page';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { openGroupChatNative, openP2pChatNative } from '@/utils/chat-open';

export default function ChatSearchAndroidScreen() {
  const params = useLocalSearchParams<{ conversationId?: string; title?: string }>();
  return <ChatSearchContent params={params} />;
}

export function ChatSearchContent({ params }: { params: { conversationId?: string; title?: string } }) {
  const detail = useNativeDetail();
  const conversationId = typeof params.conversationId === 'string' ? params.conversationId : '';
  const title = typeof params.title === 'string' ? params.title : 'Chat';
  const theme = useTheme();
  const { activeIdentity } = useApp();
  const opening = useRef(false);
  const model = useMemo(() => JSON.stringify({
    ownerId: activeIdentity?.identityId ?? '',
    conversationId,
    title,
    palette: theme,
  }), [activeIdentity?.identityId, conversationId, theme, title]);

  return <>
    <NativeHostedPage
      kind="chat-search"
      style={{ flex: 1 }}
      model={model}
      onAction={({ nativeEvent }) => {
        if (opening.current || nativeEvent.action !== 'select' || !nativeEvent.id) return;
        opening.current = true;
        const open = () => {
        if (conversationId.startsWith('group:')) {
          openGroupChatNative(conversationId.slice('group:'.length), {
            title,
            from: 'chat-search',
            targetMessageId: nativeEvent.id,
          });
        } else if (conversationId.startsWith('p2p:')) {
          openP2pChatNative(conversationId, {
            title,
            from: 'chat-search',
            targetMessageId: nativeEvent.id,
          });
        } else {
          opening.current = false;
        }
        };
        if (detail) detail.handoff(open);
        else open();
      }}
    />
  </>;
}
