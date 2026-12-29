import type { ReactNode } from 'react';
import { View, type StyleProp, type ViewStyle } from 'react-native';

import { useBottomSafePadding } from '@/hooks/use-bottom-safe-padding';

type Props = {
  children: ReactNode;
  style?: StyleProp<ViewStyle>;
  /** Extra space above the system inset (e.g. Spacing.two). */
  extra?: number;
};

/**
 * Wraps fixed bottom chrome (composer, action row, sticky CTA).
 * Only adds bottom padding from system gesture / nav bar insets —
 * does not pad the whole screen.
 */
export function BottomSafeArea({ children, style, extra = 0 }: Props) {
  const paddingBottom = useBottomSafePadding(extra);

  return <View style={[{ paddingBottom }, style]}>{children}</View>;
}
