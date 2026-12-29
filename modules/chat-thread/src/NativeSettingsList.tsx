import { requireNativeView } from 'expo';
import { Platform, View, type ViewProps } from 'react-native';
type Props = ViewProps & { model: string; onAction: (event: { nativeEvent: {
  id: string;
  checked?: boolean;
  identityId?: string;
  nickname?: string;
  avatarId?: number;
} }) => void };
const Native = Platform.OS === 'android' ? requireNativeView<Props>('ChatThread', 'NativeSettingsListView') : null;
export default function NativeSettingsList(props: Props) { return Native ? <Native {...props} /> : <View style={props.style} />; }
