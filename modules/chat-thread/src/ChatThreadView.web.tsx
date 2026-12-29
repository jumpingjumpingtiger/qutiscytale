import { StyleSheet, View } from 'react-native';

import type { ChatThreadViewProps } from './ChatThread.types';

/** Web/iOS stub — Android hosts the real native view. */
export default function ChatThreadView(_props: ChatThreadViewProps) {
  return <View style={styles.missing} />;
}

const styles = StyleSheet.create({
  missing: {
    flex: 1,
  },
});
