import { requireNativeView } from 'expo';
import { Platform, View, type ViewProps } from 'react-native';
type Props = ViewProps & { model: string; onSelect: (event: { nativeEvent: { id: string } }) => void };
const Native = Platform.OS === 'android' ? requireNativeView<Props>('ChatThread', 'NativeChoiceListView') : null;
export default function NativeChoiceList(props: Props) { return Native ? <Native {...props} /> : <View style={props.style} />; }
