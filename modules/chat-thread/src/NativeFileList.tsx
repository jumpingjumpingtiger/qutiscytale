import { requireNativeView } from 'expo';
import { Platform, View, type ViewProps } from 'react-native';
type Props = ViewProps & { model: string; onAction: (event: { nativeEvent: { action: string; id: string; announcementJson?: string } }) => void };
const Native = Platform.OS === 'android' ? requireNativeView<Props>('ChatThread', 'NativeFileListView') : null;
export default function NativeFileList(props: Props) { return Native ? <Native {...props} /> : <View style={props.style} />; }
