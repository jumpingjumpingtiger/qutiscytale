import { View, type ViewProps } from 'react-native';
type Props = ViewProps & { model: string; onOpen: (event: { nativeEvent: { id: string } }) => void };
export default function NativePlazaSearch(props: Props) { return <View style={props.style} />; }
