import { requireNativeView } from 'expo';
import { forwardRef, useImperativeHandle, useRef, useState } from 'react';
import { Platform, View, type ViewProps } from 'react-native';
export type NativePlazaFeedHandle = { scrollToIndex: (options: { index: number; animated?: boolean; viewPosition?: number }) => void; scrollToOffset: (options: { offset: number; animated?: boolean }) => void };
type Props = ViewProps & { model: string; onAction: (event: { nativeEvent: { action: string; id: string; target?: string } }) => void; onScrollPosition: (event: { nativeEvent: { offset: number } }) => void; onReady: () => void };
const Native = Platform.OS === 'android' ? requireNativeView<Props & { scrollCommand: string }>('ChatThread', 'NativePlazaFeedView') : null;
export default forwardRef<NativePlazaFeedHandle, Props>(function NativePlazaFeed(props, ref) {
  const sequence = useRef(0); const [command, setCommand] = useState('{}');
  useImperativeHandle(ref, () => ({ scrollToIndex: (options) => setCommand(JSON.stringify({ ...options, kind: 'index', sequence: ++sequence.current })), scrollToOffset: (options) => setCommand(JSON.stringify({ ...options, kind: 'offset', sequence: ++sequence.current })) }), []);
  return Native ? <Native {...props} scrollCommand={command} /> : <View style={props.style} />;
});
