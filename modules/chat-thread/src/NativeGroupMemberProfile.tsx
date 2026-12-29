import { requireNativeView } from 'expo';
import { Platform, View, type ViewProps } from 'react-native';

type NativeEvent<T> = { nativeEvent: T };
export type NativeGroupMemberProfileAction = { action: 'back' | 'message'; identityId?: string };
type Props = ViewProps & {
  model: string;
  onAction: (event: NativeEvent<NativeGroupMemberProfileAction>) => void;
};
const Native = Platform.OS === 'android'
  ? requireNativeView<Props>('ChatThread', 'NativeGroupMemberProfileView')
  : null;
export default function NativeGroupMemberProfile(props: Props) {
  return Native ? <Native {...props} /> : <View style={props.style} />;
}
