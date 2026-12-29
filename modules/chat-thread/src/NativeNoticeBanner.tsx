import { requireNativeView } from 'expo';
import { Platform, View, type ViewProps } from 'react-native';
type Props = ViewProps & { model: string; onAction: (event: { nativeEvent: { action: string; id: string; kind?: string; tab?: string; title?: string; body?: string; peerIdentityId?: string; groupId?: string; message?: string } }) => void; onDismissed: (event: { nativeEvent: { id: string; snapshot?: string } }) => void; onContentSize: (event: { nativeEvent: { height: number } }) => void };
const Native = Platform.OS === 'android' ? requireNativeView<Props>('ChatThread', 'NativeNoticeBannerView') : null;
export default function NativeNoticeBanner(props: Props) { return Native ? <Native {...props} /> : <View style={props.style} />; }
