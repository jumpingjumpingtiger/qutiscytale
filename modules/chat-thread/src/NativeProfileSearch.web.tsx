import { View, type ViewProps } from 'react-native';
type Props = ViewProps & { model: string; onAction: (event: any) => void };
export default function NativeProfileSearch(props: Props) { return <View {...props} />; }
