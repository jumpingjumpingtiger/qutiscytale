import { View, type ViewProps } from 'react-native';
export default function NativeProfileSheet(props: ViewProps & { model: string; onAction: (event: { nativeEvent: { action: string; key?: string; title?: string; count?: number } }) => void }) { return <View style={props.style} />; }
