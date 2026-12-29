import { requireNativeView } from 'expo';
import { Platform, View, type ViewProps } from 'react-native';
type Props = ViewProps & { value: string };
const Native = Platform.OS === 'android' ? requireNativeView<Props>('ChatThread', 'NativeQrCodeView') : null;
export default function NativeQrCode(props: Props) { return Native ? <Native {...props} /> : <View style={props.style} />; }
