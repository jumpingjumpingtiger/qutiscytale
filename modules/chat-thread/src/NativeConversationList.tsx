import { requireNativeView } from 'expo';
import { Platform, View, type ViewProps } from 'react-native';

type Props = ViewProps & {
  sessionContext?: string;
  palette: string;
  onRowAction: (event: { nativeEvent: { id: string; action: string; kind: string; groupId?: string; nativeSessionId?: number; targetMessageId?: string; title?: string } }) => void;
};
const Native = Platform.OS === 'android' ? requireNativeView<Props>('ChatThread', 'NativeConversationListView') : null;
export default function NativeConversationList(props: Props) {
  return Native ? <Native {...props} /> : <View style={props.style} />;
}
