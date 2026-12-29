import { createContext, useCallback, useContext, useEffect, useMemo, useState, type ReactNode } from 'react';

import { isAppLanguage, localizedCopy, type AppLanguage, type LocalizationKey } from '@/constants/localization';
import { readAppPreference, writeAppPreference } from '@/services/app-preferences';

const STORAGE_KEY = 'qutiscytale.language.v1';
type LocaleContextValue = {
  language: AppLanguage;
  setLanguage: (language: AppLanguage) => Promise<void>;
  t: (key: LocalizationKey, values?: Record<string, string | number>) => string;
};
const LocaleContext = createContext<LocaleContextValue | null>(null);

export function LocaleProvider({ children }: { children: ReactNode }) {
  const [language, setLanguageState] = useState<AppLanguage>('en');
  const [hydrated, setHydrated] = useState(false);

  useEffect(() => {
    let active = true;
    void readAppPreference(STORAGE_KEY).then((saved) => {
      if (active && isAppLanguage(saved)) setLanguageState(saved);
    }).catch(() => undefined).finally(() => {
      if (active) setHydrated(true);
    });
    return () => { active = false; };
  }, []);

  const setLanguage = useCallback(async (next: AppLanguage) => {
    setLanguageState(next);
    try {
      await writeAppPreference(STORAGE_KEY, next);
    } catch (error) {
      console.warn('[Locale] Could not persist language', error);
    }
  }, []);
  const value = useMemo<LocaleContextValue>(() => ({
    language,
    setLanguage,
    t: (key, values) => localizedCopy(language, key, values),
  }), [language, setLanguage]);

  if (!hydrated) return null;
  return <LocaleContext.Provider value={value}>{children}</LocaleContext.Provider>;
}

export function useLocale() {
  const value = useContext(LocaleContext);
  if (!value) throw new Error('useLocale must be used inside LocaleProvider');
  return value;
}
