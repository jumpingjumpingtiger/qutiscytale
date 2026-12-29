import { requireNativeView } from 'expo';
import { Platform, View, type ViewProps } from 'react-native';

export type NativeChatMessageSearchAction = { action: 'select'; id: string };
type Props = ViewProps & {
  model: string;
  onAction: (event: { nativeEvent: NativeChatMessageSearchAction }) => void;
};

const Native = Platform.OS === 'android'
  ? requireNativeView<Props>('ChatThread', 'NativeChatMessageSearchView')
  : null;

export default function NativeChatMessageSearch(props: Props) {
  return Native ? <Native {...props} /> : <View style={props.style} />;
}
