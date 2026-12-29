import { forwardRef, useImperativeHandle } from 'react';
import { View, type ViewProps } from 'react-native';
export type NativePlazaFeedHandle = { scrollToIndex: (options: { index: number; animated?: boolean; viewPosition?: number }) => void; scrollToOffset: (options: { offset: number; animated?: boolean }) => void };
export default forwardRef<NativePlazaFeedHandle, ViewProps>(function NativePlazaFeed(props, ref) { useImperativeHandle(ref, () => ({ scrollToIndex() {}, scrollToOffset() {} })); return <View {...props} />; });
