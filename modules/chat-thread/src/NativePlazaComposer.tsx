import { requireNativeView } from 'expo';
import { Platform, View, type ViewProps } from 'react-native';

type Props = ViewProps & {
  model: string;
  draftCommand: string;
  onAction: (event: { nativeEvent: { action: 'send' | 'attach' | 'clear-reply'; text?: string } }) => void;
  onDraftChanged: (event: { nativeEvent: { text: string } }) => void;
  onContentSize: (event: { nativeEvent: { height: number } }) => void;
};
const Native = Platform.OS === 'android' ? requireNativeView<Props>('ChatThread', 'NativePlazaComposerView') : null;

export default function NativePlazaComposer(props: Props) {
  return Native ? <Native {...props} /> : <View style={props.style} />;
}
