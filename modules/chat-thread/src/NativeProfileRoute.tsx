import { requireNativeView } from 'expo';
import { Platform, View, type ViewProps } from 'react-native';

export type NativeProfileRouteAction = {
  action: string;
  targetId?: string;
  identityId?: string;
  memberGrantPublicKey?: string;
  groupId?: string;
  conversationId?: string;
  messageId?: string;
  title?: string;
  content?: string;
  group?: boolean;
  blocked?: boolean;
  mime?: string;
  uri?: string;
  message?: string;
};

export type NativeProfileRouteCommand = {
  requestId: string;
  action: string;
  targetId: string;
  group: boolean;
  name?: string;
  publicKey?: string;
  encPublicKey?: string;
  nickname?: string;
};

type NativeEvent<T> = { nativeEvent: T };
type Props = ViewProps & {
  model: string;
  onAction: (event: NativeEvent<NativeProfileRouteAction>) => void;
  onProfileAction: (event: NativeEvent<NativeProfileRouteCommand>) => void;
};

const Native = Platform.OS === 'android'
  ? requireNativeView<Props>('ChatThread', 'NativeProfileRouteView')
  : null;

export default function NativeProfileRoute(props: Props) {
  return Native ? <Native {...props} /> : <View style={props.style} />;
}
