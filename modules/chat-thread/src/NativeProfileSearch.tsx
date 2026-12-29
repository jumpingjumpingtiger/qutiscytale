import { requireNativeView } from 'expo';
import { Platform, View, type ViewProps } from 'react-native';
type Action = { action: 'close' | 'select'; kind?: 'message' | 'member' | 'group'; id?: string; conversationId?: string };
type Props = ViewProps & { model: string; onAction: (event: { nativeEvent: Action }) => void };
const Native = Platform.OS === 'android' ? requireNativeView<Props>('ChatThread', 'NativeProfileSearchView') : null;
export default function NativeProfileSearch(props: Props) { return Native ? <Native {...props} /> : <View style={props.style} />; }
