import { useSafeAreaInsets } from 'react-native-safe-area-context';

/**
 * Expo / React Navigation recommended approach for system bars:
 * read live insets via react-native-safe-area-context (WindowInsetsCompat on Android)
 * and apply only the edges you need — typically bottom for composers / action bars.
 *
 * @see https://docs.expo.dev/develop/user-interface/safe-areas/
 * @see https://reactnavigation.org/docs/handling-safe-area/
 */
export function useBottomSafePadding(extra = 0): number {
  const insets = useSafeAreaInsets();
  return insets.bottom + extra;
}
