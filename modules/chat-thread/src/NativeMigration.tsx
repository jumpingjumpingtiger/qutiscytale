import { requireNativeView } from 'expo';
import { Platform, View, type ViewProps } from 'react-native';
type Props = ViewProps & { model: string; onAction: (event: { nativeEvent: { id: string } }) => void };
const Native = Platform.OS === 'android' ? requireNativeView<Props>('ChatThread', 'NativeMigrationView') : null;
export default function NativeMigration(props: Props) { return Native ? <Native {...props} /> : <View style={props.style} />; }
