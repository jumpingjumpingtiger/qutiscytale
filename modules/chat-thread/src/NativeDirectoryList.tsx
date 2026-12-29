import { requireNativeView } from 'expo';
import { Platform, View, type ViewProps } from 'react-native';

type Props = ViewProps & {
  mode: 'contacts' | 'groups' | 'discover';
  sessionContext: string;
  palette: string;
  onControlAction?: (event: { nativeEvent: { action: string; enabled?: boolean } }) => void;
  onRowAction: (event: { nativeEvent: { id: string; kind: string; title: string; nativeOpened: boolean } }) => void;
};
const Native = Platform.OS === 'android' ? requireNativeView<Props>('ChatThread', 'NativeDirectoryView') : null;
export default function NativeDirectoryList(props: Props) { return Native ? <Native {...props} /> : <View style={props.style} />; }
