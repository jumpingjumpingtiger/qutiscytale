import { requireNativeView } from 'expo';
import { Platform, View, type ViewProps } from 'react-native';
type Props = ViewProps & { model: string; onAction: (event: { nativeEvent: { action: string; message?: string } }) => void };
const Native = Platform.OS === 'android' ? requireNativeView<Props>('ChatThread', 'NativeRoomSetupView') : null;
export default function NativeRoomSetup(props: Props) { return Native ? <Native {...props} /> : <View style={props.style} />; }
