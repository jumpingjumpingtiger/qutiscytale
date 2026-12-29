import { Stack } from 'expo-router';
import { profileScreenOptions } from '@/constants/screen-transitions';

export default function DiscoverStackLayout() {
  return <Stack screenOptions={({ route }) => ({ ...profileScreenOptions(route.params), headerShadowVisible: false })} />;
}
