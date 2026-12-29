import { Stack } from 'expo-router';

/** Native Activity pages own the visible transition and back gesture. */
export default function DirectoryStackLayout() {
  return <Stack screenOptions={{ headerShown: false, animation: 'none', gestureEnabled: false, freezeOnBlur: false }} />;
}
