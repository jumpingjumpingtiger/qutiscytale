import { requireNativeView } from 'expo';
import { Platform, View, type ViewProps } from 'react-native';
type Props = ViewProps & { palette: string; onAction: (event: { nativeEvent: { action: 'migrate' | 'files' | 'scan' } }) => void };
const Native = Platform.OS === 'android' ? requireNativeView<Props>('ChatThread', 'NativeMeActionsView') : null;
export default function NativeMeActions(props: Props) { return Native ? <Native {...props} /> : <View style={props.style} />; }
