import { useEffect } from 'react';
import { AppState, Platform } from 'react-native';
import { useLocale } from '@/providers/locale-provider';
import { checkForPlayUpdate, setPlayUpdateActive } from '@/services/play-updates';

export function PlayUpdateHost() {
  const { language } = useLocale();
  useEffect(() => {
    if (Platform.OS !== 'android') return;
    const onState = (state: string) => {
      const active = state === 'active';
      setPlayUpdateActive(active, language);
      if (active) void checkForPlayUpdate(false, language);
    };
    onState(AppState.currentState);
    const subscription = AppState.addEventListener('change', onState);
    return () => subscription.remove();
  }, [language]);
  return null;
}
