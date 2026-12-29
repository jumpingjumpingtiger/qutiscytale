/**
 * Learn more about light and dark modes:
 * https://docs.expo.dev/guides/color-schemes/
 */

import { useColorScheme } from '@/hooks/use-color-scheme';
import { resolveThemeColors } from '@/constants/theme';
import { useThemePalette } from '@/providers/theme-provider';

export function useTheme() {
  const scheme = useColorScheme();
  const { paletteId } = useThemePalette();
  const mode = scheme === 'dark' ? 'dark' : 'light';
  return resolveThemeColors(paletteId, mode);
}
