import { requireNativeView } from 'expo';
import { Platform, View, type ViewProps } from 'react-native';
type Props = ViewProps & { model: string; onAction: (event: { nativeEvent: { action: 'save' | 'cancel'; nickname?: string; avatar?: number } }) => void };
const Native = Platform.OS === 'android' ? requireNativeView<Props>('ChatThread', 'NativeAccountEditorView') : null;
export default function NativeAccountEditor(props: Props) { return Native ? <Native {...props} /> : <View style={props.style} />; }
