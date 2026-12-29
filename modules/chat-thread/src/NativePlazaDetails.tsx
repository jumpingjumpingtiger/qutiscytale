import { requireNativeView } from 'expo';
import { Platform, View, type ViewProps } from 'react-native';
type Props = ViewProps & { model: string; onAction: (event: { nativeEvent: { action: string; value?: string; joined?: boolean; activitySnapshot?: string } }) => void; onState?: (event: { nativeEvent: { name: string; nickname: string; joined: boolean; exists: boolean; blocked: boolean } }) => void; onContentSize: (event: { nativeEvent: { height: number } }) => void };
const Native = Platform.OS === 'android' ? requireNativeView<Props>('ChatThread', 'NativePlazaDetailsView') : null;
export default function NativePlazaDetails(props: Props) { return Native ? <Native {...props} /> : <View style={props.style} />; }
