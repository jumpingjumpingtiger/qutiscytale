import { createContext, useCallback, useContext, useEffect, useMemo, useState, type ReactNode } from 'react';
import { migrateThemePaletteId, type ThemePaletteId } from '@/constants/theme';
import { readAppPreference, writeAppPreference } from '@/services/app-preferences';

const STORAGE_KEY = 'qutiscytale.theme-palette.v1';
type ThemePaletteContextValue = {
  paletteId: ThemePaletteId;
  setPaletteId: (palette: ThemePaletteId) => Promise<void>;
};
const ThemePaletteContext = createContext<ThemePaletteContextValue | null>(null);

export function ThemePaletteProvider({ children }: { children: ReactNode }) {
  const [paletteId, setPaletteState] = useState<ThemePaletteId>('blue');
  const [hydrated, setHydrated] = useState(false);

  useEffect(() => {
    let active = true;
    void readAppPreference(STORAGE_KEY).then((saved) => {
      if (!active || !saved) return;
      const next = migrateThemePaletteId(saved);
      if (next) {
        setPaletteState(next);
        if (next !== saved) void writeAppPreference(STORAGE_KEY, next).catch(() => undefined);
      }
    }).catch(() => undefined).finally(() => {
      if (active) setHydrated(true);
    });
    return () => { active = false; };
  }, []);

  const setPaletteId = useCallback(async (next: ThemePaletteId) => {
    setPaletteState(next);
    try {
      await writeAppPreference(STORAGE_KEY, next);
    } catch (error) {
      console.warn('[ThemePalette] Could not persist palette', error);
    }
  }, []);
  const value = useMemo(() => ({ paletteId, setPaletteId }), [paletteId, setPaletteId]);
  if (!hydrated) return null;
  return <ThemePaletteContext.Provider value={value}>{children}</ThemePaletteContext.Provider>;
}

export function useThemePalette() {
  const value = useContext(ThemePaletteContext);
  if (!value) throw new Error('useThemePalette must be used inside ThemePaletteProvider');
  return value;
}
