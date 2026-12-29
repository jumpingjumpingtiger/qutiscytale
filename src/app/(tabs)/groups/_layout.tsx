import { Stack } from 'expo-router';
import { profileScreenOptions } from '@/constants/screen-transitions';

export default function GroupsStackLayout() {
  return <Stack screenOptions={({ route }) => ({ ...profileScreenOptions(route.params), headerShadowVisible: false })} />;
}
