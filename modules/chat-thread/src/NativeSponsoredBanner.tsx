import { requireNativeView } from 'expo';
import { Platform, View, type ViewProps } from 'react-native';

type Props = ViewProps & {
  model: string;
  onAction: (event: { nativeEvent: { action: 'close' | 'loaded' | 'failed' } }) => void;
};

const Native = Platform.OS === 'android'
  ? requireNativeView<Props>('ChatThread', 'NativeSponsoredBannerView')
  : null;

export default function NativeSponsoredBanner(props: Props) {
  return Native ? <Native {...props} /> : <View style={props.style} />;
}
