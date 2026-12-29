import { requireNativeView } from 'expo';
import { Platform, View, type ViewProps } from 'react-native';
type Props = ViewProps & { model: string; onAction: (event: { nativeEvent: { action: string; key?: string; title?: string; count?: number } }) => void };
const Native = Platform.OS === 'android' ? requireNativeView<Props>('ChatThread', 'NativeProfileSheetView') : null;
export default function NativeProfileSheet(props: Props) { return Native ? <Native {...props} /> : <View style={props.style} />; }
