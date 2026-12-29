import { requireNativeView } from 'expo';
import { Platform, View, type ViewProps } from 'react-native';

export type NativeGroupMembersAction = {
  action: 'back' | 'openPeer' | 'approvedAll';
  identityId?: string;
  memberGrantPublicKey?: string;
  groupId?: string;
};

type NativeEvent<T> = { nativeEvent: T };
type Props = ViewProps & {
  model: string;
  onAction: (event: NativeEvent<NativeGroupMembersAction>) => void;
};

const Native = Platform.OS === 'android'
  ? requireNativeView<Props>('ChatThread', 'NativeGroupMembersView')
  : null;

export default function NativeGroupMembers(props: Props) {
  return Native ? <Native {...props} /> : <View style={props.style} />;
}
