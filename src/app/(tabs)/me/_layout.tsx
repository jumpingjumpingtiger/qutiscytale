import { Stack } from 'expo-router/js-stack';
import { detailScreenOptions } from '@/constants/screen-transitions';

/** Keep both Me/detail surfaces attached and transition them as one stack. */
export default function MeStackLayout() {
  return (
    <Stack screenOptions={{ ...detailScreenOptions, headerShadowVisible: false }}>
      <Stack.Screen name="index" options={{ title: 'Me' }} />
      <Stack.Screen name="settings" options={{ title: 'Settings' }} />
      <Stack.Screen name="language" options={{ title: 'Language' }} />
      <Stack.Screen name="theme" options={{ title: 'Theme' }} />
      <Stack.Screen name="account" options={{ title: 'Account' }} />
      <Stack.Screen name="install" options={{ title: 'Install' }} />
      <Stack.Screen name="cohort" options={{ title: 'Cohort' }} />
      <Stack.Screen name="migrate" options={{ title: 'Device migration' }} />
      <Stack.Screen name="migrate-export" options={{ title: 'Export migration' }} />
      <Stack.Screen name="migrate-import" options={{ title: 'Import migration' }} />
      <Stack.Screen name="files" options={{ title: 'Files' }} />
      <Stack.Screen name="scan" options={{ title: 'Scan' }} />
    </Stack>
  );
}
