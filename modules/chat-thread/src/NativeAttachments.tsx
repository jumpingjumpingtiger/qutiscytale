import { requireNativeView } from 'expo';
import { Platform, View, type ViewProps } from 'react-native';
type Props = ViewProps & { model: string; onAction: (event: { nativeEvent: { action: string; id?: string; ids?: string[]; items?: { uri?: string | null; name: string; mime: string; size?: number; width?: number; height?: number }[]; uri?: string | null; name?: string; mime?: string; size?: number; x?: number; y?: number; width?: number; height?: number } }) => void };
const Native = Platform.OS === 'android' ? requireNativeView<Props>('ChatThread', 'NativeAttachmentsView') : null;
export default function NativeAttachments(props: Props) { return Native ? <Native {...props} /> : <View style={props.style} />; }
