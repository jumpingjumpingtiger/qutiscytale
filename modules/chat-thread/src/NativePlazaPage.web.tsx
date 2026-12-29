import { forwardRef, useImperativeHandle } from 'react';
import { View, type ViewProps } from 'react-native';
import type { NativePlazaPageHandle } from './NativePlazaPage';
type Props = ViewProps & { model: string; onAction: (event: any) => void; onDraftChanged: (event: any) => void; onScrollPosition: (event: any) => void; onReady: () => void };
export default forwardRef<NativePlazaPageHandle, Props>(function NativePlazaPage(props, ref) {
  useImperativeHandle(ref, () => ({ scrollToIndex() {}, scrollToOffset() {} }));
  return <View {...props} />;
});
