import { useNativeDetail } from '@/components/native-detail';
import { requireNativeView } from 'expo';
import { router, Stack, useIsFocused } from 'expo-router';
import { forwardRef, useImperativeHandle, useRef, useState } from 'react';
import { Platform, type ViewProps } from 'react-native';
import type { NativePlazaPageHandle } from 'chat-thread';

type PageKind = 'plaza' | 'plaza-info' | 'plaza-search' | 'group-create' | 'files' | 'migration' | 'chat-search' | 'profile' | 'members' | 'member-profile' | 'settings' | 'invite' | 'scan' | 'choice' | 'share' | 'profile-search' | 'onboarding' | 'root-chats' | 'root-discover' | 'root-contacts' | 'root-groups' | 'root-me';
type NativeEvent = { name: 'action' | 'profile-action' | 'state' | 'attachment' | 'ready' | 'closed'; data: Record<string, unknown> };
type Props = ViewProps & {
  kind: PageKind;
  model: string;
  activeOverride?: boolean;
  title?: string;
  headerAction?: string;
  onAction?: (event: { nativeEvent: any }) => void;
  onProfileAction?: (event: { nativeEvent: any }) => void;
  onState?: (event: { nativeEvent: any }) => void;
  onAttachment?: (event: { nativeEvent: any }) => void;
  onReady?: () => void;
};
const Native = Platform.OS === 'android' ? requireNativeView<Props & {
  active: boolean;
  command: string;
  onPageEvent: (event: { nativeEvent: NativeEvent }) => void;
}>('ChatThread', 'NativeHostedPageView') : null;

/** The route supplies data and handles business actions. Android owns presentation. */
export const NativeHostedPage = forwardRef<NativePlazaPageHandle, Props>(function NativeHostedPage({ onAction, onProfileAction, onState, onAttachment, onReady, title, headerAction, model, activeOverride, ...props }, ref) {
  const focused = useIsFocused();
  const detail = useNativeDetail();
  // Activity-hosted details inside the native tab shell are siblings of the
  // Expo Slot. Their lifetime is owned by NativeDetailHost, not Slot focus.
  const active = activeOverride ?? (detail ? true : focused);
  const sequence = useRef(0);
  const [command, setCommand] = useState('{}');
  useImperativeHandle(ref, () => ({
    scrollToIndex: (options) => setCommand(JSON.stringify({ ...options, kind: 'index', sequence: ++sequence.current })),
    scrollToOffset: (options) => setCommand(JSON.stringify({ ...options, kind: 'offset', sequence: ++sequence.current })),
  }), []);
  if (!Native) return null;
  return <>
  {!detail && !props.kind.startsWith('root-') && props.kind !== 'onboarding' && <Stack.Screen options={{
    presentation: 'transparentModal',
    animation: 'none',
    gestureEnabled: false,
    headerShown: false,
    contentStyle: { backgroundColor: 'transparent' },
  }} />}
  <Native
    {...props}
    model={title || headerAction ? JSON.stringify({ ...JSON.parse(model), pageTitle: title, headerAction }) : model}
    active={active}
    command={detail?.closing ? 'close' : command}
    onPageEvent={({ nativeEvent }) => {
      if (nativeEvent.name === 'closed') {
        if (detail) detail.closed();
        else if (active && router.canGoBack()) router.back();
      }
      else if (nativeEvent.name === 'ready') onReady?.();
      else if (nativeEvent.name === 'profile-action') onProfileAction?.({ nativeEvent: nativeEvent.data });
      else if (nativeEvent.name === 'state') onState?.({ nativeEvent: nativeEvent.data });
      else if (nativeEvent.name === 'attachment') onAttachment?.({ nativeEvent: nativeEvent.data });
      else onAction?.({ nativeEvent: nativeEvent.data });
    }}
  />
  </>;
});
