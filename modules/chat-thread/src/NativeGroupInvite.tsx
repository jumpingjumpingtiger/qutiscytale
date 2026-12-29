import { requireNativeView } from 'expo';
import { Platform, View, type ViewProps } from 'react-native';

type Props = ViewProps & {
  model: string;
  onAction: (event: { nativeEvent: { action: string; groupId?: string } }) => void;
};

const Native = Platform.OS === 'android'
  ? requireNativeView<Props>('ChatThread', 'NativeGroupInviteView')
  : null;

export default function NativeGroupInvite(props: Props) {
  return Native ? <Native {...props} /> : <View style={props.style} />;
}
