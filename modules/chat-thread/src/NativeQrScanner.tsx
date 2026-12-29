import { requireNativeView } from 'expo';
import { Platform, View, type ViewProps } from 'react-native';

export type NativeQrScannerProps = ViewProps & {
  active?: boolean;
  backgroundColor?: string;
  textColor?: string;
  onQrScanned?: (event: { nativeEvent: { data: string; payloadJson?: string; errorCode?: string } }) => void;
  onStatus?: (event: { nativeEvent: { type: string; message?: string; granted?: boolean } }) => void;
};

const NativeView = Platform.OS === 'android'
  ? requireNativeView<NativeQrScannerProps>('ChatThread', 'NativeQrScannerView')
  : null;

export default function NativeQrScanner(props: NativeQrScannerProps) {
  return NativeView ? <NativeView {...props} /> : <View style={props.style} />;
}
