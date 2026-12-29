import { requireNativeView } from 'expo';
import { Platform, View, type ViewProps } from 'react-native';

type Props = ViewProps & {
  model: string;
  onOpen: (event: { nativeEvent: { id: string } }) => void;
};
const Native = Platform.OS === 'android' ? requireNativeView<Props>('ChatThread', 'NativePlazaSearchView') : null;
export default function NativePlazaSearch(props: Props) { return Native ? <Native {...props} /> : <View style={props.style} />; }
