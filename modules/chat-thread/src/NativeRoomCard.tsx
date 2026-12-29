import { requireNativeView } from 'expo';
import { Platform, View, type ViewProps } from 'react-native';
type Props = ViewProps & { model: string; onAction: (event: { nativeEvent: { action: string } }) => void; onContentSize: (event: { nativeEvent: { height: number } }) => void };
const Native = Platform.OS === 'android' ? requireNativeView<Props>('ChatThread', 'NativeRoomCardView') : null;
export default function NativeRoomCard(props: Props) { return Native ? <Native {...props} /> : <View style={props.style} />; }
