import { Redirect } from 'expo-router';
import { ActivityIndicator, View } from 'react-native';

import { useApp } from '@/providers/app-provider';

export default function Index() {
  const { ready, activeIdentity } = useApp();

  if (!ready) {
    return (
      <View style={{ flex: 1, alignItems: 'center', justifyContent: 'center' }}>
        <ActivityIndicator />
      </View>
    );
  }

  if (!activeIdentity) {
    return <Redirect href="/(onboarding)" />;
  }

  return <Redirect href="/(tabs)/chats" />;
}
