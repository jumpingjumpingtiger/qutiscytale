import { Stack } from 'expo-router';

/** Android detail routes are stationary anchors for the Activity page host. */
export default function MeStackLayout() {
  return <Stack screenOptions={{ headerShown: false, animation: 'none', gestureEnabled: false, freezeOnBlur: false }} />;
}
