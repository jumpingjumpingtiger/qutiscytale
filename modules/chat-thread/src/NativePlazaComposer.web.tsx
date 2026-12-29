import { View, type ViewProps } from 'react-native';
type Props = ViewProps & { model: string; draftCommand: string; onAction: (event: { nativeEvent: { action: string; text?: string } }) => void; onDraftChanged: (event: { nativeEvent: { text: string } }) => void };
export default function NativePlazaComposer(props: Props) { return <View style={props.style} />; }
