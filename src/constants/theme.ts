import '@/global.css';

import { Platform } from 'react-native';

export const AppGreen = '#3390EC';
export const AppGreenPressed = '#2678CC';

export const ThemePalettes = {
  blue: {
    id: 'blue',
    colors: {
      light: {
        text: '#172B45', textSecondary: '#496581', background: '#D7E7FA', backgroundElement: '#EAF3FF',
        backgroundRecord: '#DFEDFD', backgroundSelected: '#BFD9F7', border: '#AEC8E7', tint: '#246FC2', tintPressed: '#1C57A0',
        tintMuted: '#C8DFF9', danger: '#B64448', success: '#2D74C4', online: '#2D74C4', bubbleMine: '#2878C5',
        bubbleTheirs: '#FFFFFF', bubbleMineText: '#FFFFFF', bubbleTheirsText: '#172B45', textOnAccent: '#FFFFFF', textOnDanger: '#FFFFFF',
        neutralControl: '#45678B', neutralControlPressed: '#345575', dangerPressed: '#93383B', dangerSurface: '#F7E2E2', warningSurface: '#F5EDD5',
      },
      dark: {
        text: '#EEF5FF', textSecondary: '#AEC4DE', background: '#0C1B30', backgroundElement: '#162D49',
        backgroundRecord: '#1C3656', backgroundSelected: '#264D77', border: '#365A81', tint: '#86B9FF', tintPressed: '#609CEB',
        tintMuted: '#20446D', danger: '#F18B8D', success: '#86B9FF', online: '#86B9FF', bubbleMine: '#2764A7',
        bubbleTheirs: '#203650', bubbleMineText: '#FFFFFF', bubbleTheirsText: '#EEF5FF', textOnAccent: '#10253F', textOnDanger: '#281113',
        neutralControl: '#93B3D6', neutralControlPressed: '#B5CDE6', dangerPressed: '#D97578', dangerSurface: '#49282B', warningSurface: '#453B24',
      },
    },
  },
  night: {
    id: 'night',
    fixedMode: 'dark',
    colors: {
      light: {
        text: '#E6EAF0', textSecondary: '#A2ADBA', background: '#17212B', backgroundElement: '#1D2935',
        backgroundRecord: '#202D3A', backgroundSelected: '#2A3B4C', border: '#344555', tint: '#62AEEF', tintPressed: '#4A94D4',
        tintMuted: '#263D51', danger: '#F08080', success: '#62AEEF', online: '#62AEEF', bubbleMine: '#2B5278',
        bubbleTheirs: '#202B36', bubbleMineText: '#F4F7FA', bubbleTheirsText: '#E6EAF0', textOnAccent: '#FFFFFF', textOnDanger: '#2B1414',
        neutralControl: '#9AA8B7', neutralControlPressed: '#BBC5D0', dangerPressed: '#D66D6D', dangerSurface: '#47282C', warningSurface: '#443B27',
      },
      dark: {
        text: '#E6EAF0', textSecondary: '#A2ADBA', background: '#17212B', backgroundElement: '#1D2935',
        backgroundRecord: '#202D3A', backgroundSelected: '#2A3B4C', border: '#344555', tint: '#62AEEF', tintPressed: '#4A94D4',
        tintMuted: '#263D51', danger: '#F08080', success: '#62AEEF', online: '#62AEEF', bubbleMine: '#2B5278',
        bubbleTheirs: '#202B36', bubbleMineText: '#F4F7FA', bubbleTheirsText: '#E6EAF0', textOnAccent: '#FFFFFF', textOnDanger: '#2B1414',
        neutralControl: '#9AA8B7', neutralControlPressed: '#BBC5D0', dangerPressed: '#D66D6D', dangerSurface: '#47282C', warningSurface: '#443B27',
      },
    },
  },
  mono: {
    id: 'mono',
    fixedMode: 'dark',
    colors: {
      light: {
        text: '#EEEEEE', textSecondary: '#AAAAAA', background: '#181818', backgroundElement: '#222222',
        backgroundRecord: '#303030', backgroundSelected: '#3C3C3C', border: '#414141', tint: '#DDDDDD', tintPressed: '#BBBBBB',
        tintMuted: '#353535', danger: '#F08080', success: '#DDDDDD', online: '#DDDDDD', bubbleMine: '#555555',
        bubbleTheirs: '#303030', bubbleMineText: '#FFFFFF', bubbleTheirsText: '#EEEEEE', textOnAccent: '#FFFFFF', textOnDanger: '#2B1414',
        neutralControl: '#AAAAAA', neutralControlPressed: '#CCCCCC', dangerPressed: '#D66D6D', dangerSurface: '#382828', warningSurface: '#383329',
      },
      dark: {
        text: '#EEEEEE', textSecondary: '#AAAAAA', background: '#181818', backgroundElement: '#222222',
        backgroundRecord: '#303030', backgroundSelected: '#3C3C3C', border: '#414141', tint: '#DDDDDD', tintPressed: '#BBBBBB',
        tintMuted: '#353535', danger: '#F08080', success: '#DDDDDD', online: '#DDDDDD', bubbleMine: '#555555',
        bubbleTheirs: '#303030', bubbleMineText: '#FFFFFF', bubbleTheirsText: '#EEEEEE', textOnAccent: '#FFFFFF', textOnDanger: '#2B1414',
        neutralControl: '#AAAAAA', neutralControlPressed: '#CCCCCC', dangerPressed: '#D66D6D', dangerSurface: '#382828', warningSurface: '#383329',
      },
    },
  },
  emerald: {
    id: 'emerald',
    fixedMode: 'dark',
    colors: {
      light: {
        text: '#B7F7C5', textSecondary: '#80B990', background: '#080D0A', backgroundElement: '#101B13',
        backgroundRecord: '#142319', backgroundSelected: '#1C3825', border: '#294732', tint: '#45F078', tintPressed: '#2CC65E',
        tintMuted: '#193D24', danger: '#F08080', success: '#45F078', online: '#45F078', bubbleMine: '#174B28',
        bubbleTheirs: '#14251A', bubbleMineText: '#D2FFDB', bubbleTheirsText: '#B7F7C5', textOnAccent: '#082411', textOnDanger: '#2B1414',
        neutralControl: '#80B990', neutralControlPressed: '#A8DDB4', dangerPressed: '#D66D6D', dangerSurface: '#382124', warningSurface: '#383222',
      },
      dark: {
        text: '#B7F7C5', textSecondary: '#80B990', background: '#080D0A', backgroundElement: '#101B13',
        backgroundRecord: '#142319', backgroundSelected: '#1C3825', border: '#294732', tint: '#45F078', tintPressed: '#2CC65E',
        tintMuted: '#193D24', danger: '#F08080', success: '#45F078', online: '#45F078', bubbleMine: '#174B28',
        bubbleTheirs: '#14251A', bubbleMineText: '#D2FFDB', bubbleTheirsText: '#B7F7C5', textOnAccent: '#082411', textOnDanger: '#2B1414',
        neutralControl: '#80B990', neutralControlPressed: '#A8DDB4', dangerPressed: '#D66D6D', dangerSurface: '#382124', warningSurface: '#383222',
      },
    },
  },

} as const;

export type ThemePaletteId = keyof typeof ThemePalettes;
export type ThemeColor = keyof typeof ThemePalettes.blue.colors.light;
export type ThemeColors = typeof ThemePalettes.blue.colors.light;

/** Map retired palettes to the closest supported palette on upgrade. */
export function migrateThemePaletteId(value: string): ThemePaletteId | null {
  const retired: Record<string, ThemePaletteId> = {
    frost: 'blue', warm: 'blue', day: 'blue', mist: 'blue', glass: 'blue', pixelGlass: 'blue',
  };
  return isThemePaletteId(value) ? value : retired[value] ?? null;
}

export function isThemePaletteId(value: string): value is ThemePaletteId {
  return Object.prototype.hasOwnProperty.call(ThemePalettes, value);
}

export function resolveThemeColors(paletteId: ThemePaletteId, systemMode: 'light' | 'dark'): ThemeColors {
  const palette = ThemePalettes[paletteId];
  const mode = 'fixedMode' in palette ? palette.fixedMode : systemMode;
  return palette.colors[mode] as ThemeColors;
}

/** Convert a palette color to an alpha color without hardcoding a light/dark value. */
export function withThemeAlpha(color: string, alpha: number): string {
  const hex = color.replace('#', '');
  if (hex.length !== 6) return color;
  const value = Math.max(0, Math.min(1, alpha));
  const red = Number.parseInt(hex.slice(0, 2), 16);
  const green = Number.parseInt(hex.slice(2, 4), 16);
  const blue = Number.parseInt(hex.slice(4, 6), 16);
  return `rgba(${red}, ${green}, ${blue}, ${value})`;
}

/** Default palette, kept for consumers that need a non-reactive base color. */
export const Colors = ThemePalettes.blue.colors;

export const Fonts = Platform.select({
  ios: {
    sans: 'ui-rounded',
    serif: 'ui-serif',
    rounded: 'ui-rounded',
    mono: 'ui-monospace',
  },
  default: {
    sans: 'sans-serif-medium',
    serif: 'serif',
    rounded: 'sans-serif',
    mono: 'monospace',
  },
  web: {
    sans: 'var(--font-rounded)',
    serif: 'var(--font-serif)',
    rounded: 'var(--font-rounded)',
    mono: 'var(--font-mono)',
  },
});

export const Spacing = {
  half: 2,
  one: 4,
  two: 8,
  three: 16,
  four: 24,
  five: 32,
  six: 64,
} as const;

export const ChatType = {
  body: 15,
  bodyLineHeight: 21,
  meta: 11,
  sender: 12,
  composer: 15,
} as const;

export const MaxContentWidth = 800;
