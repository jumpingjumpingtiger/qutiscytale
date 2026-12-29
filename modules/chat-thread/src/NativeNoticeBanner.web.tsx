import { View, type ViewProps } from 'react-native';
export default function NativeNoticeBanner(props: ViewProps & { model: string; onAction: (event: { nativeEvent: { action: string; id: string } }) => void; onContentSize: (event: { nativeEvent: { height: number } }) => void }) { return <View style={props.style} />; }
