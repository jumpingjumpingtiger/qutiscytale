import { requireNativeView } from 'expo';
import { forwardRef, useImperativeHandle, useRef, useState } from 'react';
import { Platform, View, type ViewProps } from 'react-native';

export type NativePlazaPageHandle = {
  scrollToIndex: (options: { index: number; animated?: boolean; viewPosition?: number }) => void;
  scrollToOffset: (options: { offset: number; animated?: boolean }) => void;
};
type NativeEvent<T> = { nativeEvent: T };
type Action = {
  source: 'toolbar' | 'feed' | 'composer'; action: string; id?: string; target?: string; text?: string;
  uri?: string; nickname?: string; fileName?: string; fileMime?: string; fileSize?: number;
  fileWidth?: number; fileHeight?: number; quoteMessageId?: string; quoteNickname?: string; quotePreview?: string;
  activitySnapshot?: string; name?: string;
};
type Props = ViewProps & {
  model: string;
  onAction: (event: NativeEvent<Action>) => void;
  onDraftChanged?: (event: NativeEvent<{ text: string }>) => void;
  onScrollPosition?: (event: NativeEvent<{ offset: number }>) => void;
  onReady: () => void;
};
const Native = Platform.OS === 'android' ? requireNativeView<Props & { scrollCommand: string }>('ChatThread', 'NativePlazaPageView') : null;

export default forwardRef<NativePlazaPageHandle, Props>(function NativePlazaPage(props, ref) {
  const sequence = useRef(0);
  const [command, setCommand] = useState('{}');
  useImperativeHandle(ref, () => ({
    scrollToIndex: (options) => setCommand(JSON.stringify({ ...options, kind: 'index', sequence: ++sequence.current })),
    scrollToOffset: (options) => setCommand(JSON.stringify({ ...options, kind: 'offset', sequence: ++sequence.current })),
  }), []);
  return Native ? <Native {...props} scrollCommand={command} /> : <View style={props.style} />;
});
