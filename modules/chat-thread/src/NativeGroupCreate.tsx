import { requireNativeView } from 'expo';
import { Platform, View, type ViewProps } from 'react-native';

export type NativeGroupCreateAction = {
  action: 'create';
  name: string;
  groupType: 'lan_unbound' | 'lan_bound' | 'plaza';
};

type Props = ViewProps & {
  model: string;
  onAction: (event: { nativeEvent: NativeGroupCreateAction }) => void;
};

const Native = Platform.OS === 'android'
  ? requireNativeView<Props>('ChatThread', 'NativeGroupCreateView')
  : null;

export default function NativeGroupCreate(props: Props) {
  return Native ? <Native {...props} /> : <View style={props.style} />;
}
