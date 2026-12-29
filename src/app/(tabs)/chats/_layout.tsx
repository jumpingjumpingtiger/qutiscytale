import { Slot, Stack } from 'expo-router';
import { Platform } from 'react-native';

export default function ChatsStackLayout() {
  // Android's chat list and chat thread are native hosts. This tab has only
  // one route, so avoid inserting a second JS-managed stack between tabs and
  // the native conversation list. iOS keeps its existing router stack.
  return Platform.OS === 'android'
    ? <Slot />
    : <Stack screenOptions={{ headerShadowVisible: false }} />;
}
