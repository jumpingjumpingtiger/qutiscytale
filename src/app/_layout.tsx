import '@/utils/crypto-polyfill';
import { NativeChatRuntimeHost } from '@/components/native-chat-runtime-host';

import { ThemeProvider, DarkTheme, DefaultTheme } from 'expo-router';
import { Stack } from 'expo-router';
import * as SplashScreen from 'expo-splash-screen';
import { Suspense, useEffect } from 'react';
import { ActivityIndicator, Platform, useColorScheme, View } from 'react-native';
import { KeyboardProvider } from 'react-native-keyboard-controller';

import { ChatMessageMenuHost } from '@/components/chat-message-menu-host';
import { AppAlertHost } from '@/components/app-alert';
import { PlayUpdateHost } from '@/components/play-update-host';
import { AdsProvider } from '@/providers/ads-provider';
import { DatabaseProvider } from '@/providers/database-provider';
import { AppProvider } from '@/providers/app-provider';
import { PlazaProvider } from '@/providers/plaza-provider';
import { LocaleProvider } from '@/providers/locale-provider';
import { ThemePaletteProvider } from '@/providers/theme-provider';
import { useTheme } from '@/hooks/use-theme';
import { chatPushScreenOptions, chatThreadPreparedTransition, chatThreadScreenOptions } from '@/constants/chat-navigation';
import { nativeDetailTransition, profileScreenOptions, rootTransitionOptions } from '@/constants/screen-transitions';
import { markChatOpenPerf } from '@/utils/chat-open-perf';
import { diag } from '@/utils/diag';

SplashScreen.preventAutoHideAsync();

// Android's Activity page host owns the visible transition from the first frame.
const hostedPageOptions = Platform.OS === 'android' ? {
  presentation: 'transparentModal' as const,
  animation: 'none' as const,
  gestureEnabled: false,
  headerShown: false,
  contentStyle: { backgroundColor: 'transparent' },
} : {};

function BootFallback() {
  return (
    <View style={{ flex: 1, alignItems: 'center', justifyContent: 'center' }}>
      <ActivityIndicator />
    </View>
  );
}

export default function RootLayout() {
  return (
    <KeyboardProvider statusBarTranslucent navigationBarTranslucent>
      <LocaleProvider>
        <ThemePaletteProvider>
          <RootLayoutContent />
        </ThemePaletteProvider>
      </LocaleProvider>
    </KeyboardProvider>
  );
}

function RootLayoutContent() {
  const colorScheme = useColorScheme();
  const theme = useTheme();
  const surface = theme.background;
  const navTheme = {
    ...(colorScheme === 'dark' ? DarkTheme : DefaultTheme),
    colors: {
      ...(colorScheme === 'dark' ? DarkTheme.colors : DefaultTheme.colors),
      // Match chat push surface — default RN theme card/bg is white and flashes
      // when the Chats tab slides away during ios_from_right.
      background: surface,
      card: surface,
      // The app palette can be dark while Android's system scheme is light.
      // Navigation headers must follow the selected app palette, not OS theme.
      text: theme.text,
      primary: theme.tint,
      border: theme.border,
      notification: theme.danger,
    },
  };

  useEffect(() => {
    SplashScreen.hideAsync();
  }, []);

  return (
      <ThemeProvider value={navTheme}>
        <Suspense fallback={<BootFallback />}>
          <DatabaseProvider>
            <AdsProvider>
              <AppProvider>
                <PlazaProvider>
                    <View style={{ flex: 1, backgroundColor: surface }}>
                      <Stack
                        screenOptions={({ route }) => ({
                          ...rootTransitionOptions(route.name),
                          headerShadowVisible: false,
                          headerStyle: { backgroundColor: surface },
                          headerTintColor: theme.text,
                          headerTitleStyle: { color: theme.text },
                          contentStyle: { backgroundColor: surface },
                        })}>
                  <Stack.Screen name="index" options={{ headerShown: false }} />
                  <Stack.Screen name="(onboarding)" options={{ headerShown: false }} />
                  <Stack.Screen
                    name="(tabs)"
                    // Keep the tab surface live under pushed routes. Freezing
                    // this entire nested NativeTabs tree makes its first frame
                    // stale when Chat/detail pops, which reads as a flash or
                    // a list remount even though the route key is preserved.
                    // This is the app's landing route after index redirects;
                    // it should appear directly instead of inheriting the
                    // root stack's ios_from_right push animation.
                    options={{ headerShown: false, freezeOnBlur: false, animation: 'none' }}
                  />
                  <Stack.Screen
                    name="plaza/[plazaId]"
                    options={{
                      ...chatThreadScreenOptions,
                      ...(Platform.OS === 'android' ? {
                        presentation: 'transparentModal' as const,
                        animation: 'none' as const,
                        gestureEnabled: false,
                      } : {}),
                      headerShown: false,
                      contentStyle: { backgroundColor: Platform.OS === 'android' ? 'transparent' : surface },
                    }}
                  />
                  <Stack.Screen name="plaza-info" options={({ route }: any) => ({
                    title: 'Public plaza',
                    ...nativeDetailTransition,
                    ...(typeof route.params?.transitionId === 'string' ? { animation: 'none' as const, headerShown: false } : {}),
                    ...hostedPageOptions,
                  })} />
                  <Stack.Screen name="plaza-search" options={{ title: 'Search plaza', ...chatPushScreenOptions, ...hostedPageOptions }} />
                  <Stack.Screen name="profile-search" options={{ title: 'Search', ...chatPushScreenOptions, ...hostedPageOptions }} />
                  <Stack.Screen name="share-targets" options={{ title: 'Share', presentation: 'modal', ...hostedPageOptions }} />
                  <Stack.Screen name="identity-share-open" options={{ title: 'Shared contact', presentation: 'modal', ...hostedPageOptions }} />
                  <Stack.Screen
                    name="chat/[conversationId]"
                    listeners={{
                      transitionStart: (event: any) => {
                        if (!event.data?.closing) markChatOpenPerf('native-transition-start');
                      },
                      transitionEnd: (event: any) => {
                        if (!event.data?.closing) markChatOpenPerf('native-transition-end');
                      },
                    }}
                    options={{
                      title: 'Chat',
                      ...chatThreadScreenOptions,
                      // Android's route stays transparent and stationary; the
                      // Chat route's native host owns its single card motion.
                      ...(Platform.OS === 'android' ? {
                        presentation: 'transparentModal' as const,
                        animation: 'none' as const,
                        gestureEnabled: false,
                      } : {}),
                      headerShown: Platform.OS !== 'android',
                      headerShadowVisible: false,
                      headerStyle: { backgroundColor: surface },
                      contentStyle: { backgroundColor: Platform.OS === 'android' ? 'transparent' : surface },
                    }}
                  />
                  <Stack.Screen
                    name="lab-chat/[conversationId]"
                    options={{
                      title: 'Chat',
                      ...chatThreadScreenOptions,
                      ...(Platform.OS === 'android' ? chatThreadPreparedTransition : {}),
                      ...(Platform.OS === 'android' ? { presentation: 'transparentModal' as const } : {}),
                      headerShown: Platform.OS !== 'android',
                      headerShadowVisible: false,
                      headerStyle: { backgroundColor: surface },
                      contentStyle: { backgroundColor: surface },
                    }}
                  />
                  <Stack.Screen
                    name="group/[groupId]"
                    options={{
                      title: 'Group',
                      ...chatPushScreenOptions,
                      headerShadowVisible: false,
                      headerStyle: { backgroundColor: surface },
                      contentStyle: { backgroundColor: surface },
                    }}
                  />
                  <Stack.Screen
                    name="peer-profile"
                    options={({ route }: any) => ({ title: 'Profile', ...profileScreenOptions(route.params), ...hostedPageOptions })}
                  />
                  <Stack.Screen
                    name="group-profile"
                    options={({ route }: any) => ({ title: 'Group profile', ...profileScreenOptions(route.params), ...hostedPageOptions })}
                  />
                  <Stack.Screen
                    name="group-member-profile"
                    options={({ route }: any) => ({ title: 'Group member', ...profileScreenOptions(route.params), ...hostedPageOptions })}
                  />
                  <Stack.Screen
                    name="group-members"
                    options={{ title: 'Members', ...nativeDetailTransition, ...hostedPageOptions }}
                  />
                  <Stack.Screen name="scan" options={{ title: 'Scan', presentation: 'modal', ...hostedPageOptions }} />
                  <Stack.Screen name="identity-qr" options={{ title: 'My QR', presentation: 'modal', ...hostedPageOptions }} />
                  <Stack.Screen
                    name="group-invite-qr"
                    options={{ title: 'Group QR', presentation: 'modal', ...hostedPageOptions }}
                  />
                  <Stack.Screen
                    name="invite-send"
                    options={{ title: 'Send invite', presentation: 'modal', ...hostedPageOptions }}
                  />
                  <Stack.Screen
                    name="invite-open"
                    options={{ title: 'Group invite', presentation: 'modal', ...hostedPageOptions }}
                  />
                  <Stack.Screen
                    name="file-ticket-qr"
                    options={{ title: 'File QR', presentation: 'modal', ...hostedPageOptions }}
                  />
                  <Stack.Screen
                    name="create-group"
                    options={{
                      title: 'Create group',
                      presentation: 'card',
                      ...chatPushScreenOptions,
                      ...hostedPageOptions,
                    }}
                  />
                  <Stack.Screen
                    name="files"
                    options={{
                      title: 'Files',
                      presentation: 'card',
                      ...chatPushScreenOptions,
                      ...hostedPageOptions,
                    }}
                  />
                  <Stack.Screen
                    name="migrate"
                    options={{
                      title: 'Device migration',
                      presentation: 'card',
                      ...chatPushScreenOptions,
                      ...hostedPageOptions,
                    }}
                  />
                  <Stack.Screen
                    name="migrate-export"
                    options={{ title: 'Export · QR', ...nativeDetailTransition, ...hostedPageOptions }}
                  />
                  <Stack.Screen
                    name="migrate-import"
                    options={{ title: 'Import migration', ...nativeDetailTransition, ...hostedPageOptions }}
                  />
                  <Stack.Screen
                    name="banner-reward-wait"
                    options={{ title: 'Hide banner', presentation: 'modal', ...hostedPageOptions }}
                  />
                      </Stack>
                      <NativeChatRuntimeHost />
                      <ChatMessageMenuHost />
                      <AppAlertHost />
                      <PlayUpdateHost />
                    </View>
                </PlazaProvider>
              </AppProvider>
            </AdsProvider>
          </DatabaseProvider>
        </Suspense>
      </ThemeProvider>
  );
}
