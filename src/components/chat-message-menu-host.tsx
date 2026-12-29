import { useEffect, useRef, useState } from 'react';
import Animated from 'react-native-reanimated';
import { useOverlayMotion } from '@/hooks/use-overlay-motion';
import { GestureHandlerRootView } from 'react-native-gesture-handler';
import { OverKeyboardView } from 'react-native-keyboard-controller';

import { ChatMessageMenu } from '@/components/chat-message-menu';
import {
  dismissChatMessageMenu,
  registerChatMessageMenuHost,
  type ChatMessageMenuRequest,
} from '@/utils/chat-message-menu-bridge';

/** App-root host — must stay mounted under KeyboardProvider.
 * Message menus always use OverKeyboardView (never RN Modal) so the
 * underlying chat list does not resize/jump when the card appears.
 */
export function ChatMessageMenuHost() {
  const [request, setRequest] = useState<ChatMessageMenuRequest | null>(null);
  const [retained, setRetained] = useState<ChatMessageMenuRequest | null>(null);
  const pending = useRef<(() => void) | null>(null);
  const motion = useOverlayMotion(Boolean(request), () => {
    setRetained(null);
    const action = pending.current; pending.current = null; action?.();
  });
  if (request && retained !== request) setRetained(request);

  useEffect(() => {
    registerChatMessageMenuHost(setRequest);
    return () => registerChatMessageMenuHost(null);
  }, []);

  const shown = request ?? retained;
  const close = () => { shown?.onClose(); dismissChatMessageMenu(); };

  return (
    <OverKeyboardView visible={motion.mounted}>
      {shown ? (
        <GestureHandlerRootView style={{ flex: 1 }}>
          <Animated.View style={[{ flex: 1 }, motion.fadeStyle]} pointerEvents={request ? 'auto' : 'none'}>
          <ChatMessageMenu
            visible
            anchor={shown.anchor}
            actions={shown.actions}
            cardStyle={motion.cardStyle}
            onAction={(action) => { pending.current = action; close(); }}
            mode="overlay"
            onClose={close}
          />
          </Animated.View>
        </GestureHandlerRootView>
      ) : null}
    </OverKeyboardView>
  );
}
