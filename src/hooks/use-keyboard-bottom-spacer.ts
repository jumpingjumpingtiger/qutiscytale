import { useAnimatedStyle, useSharedValue } from 'react-native-reanimated';
import { useGenericKeyboardHandler } from 'react-native-keyboard-controller';

/**
 * Spacer height that lifts a bottom composer above the soft keyboard on
 * screens that do NOT use the chat shell (the shell translates the whole
 * sheet itself and renders the composer with keyboardLift === 'none').
 *
 * Only ever mount this inside a component that is rendered exclusively when
 * the spacer is wanted — a mounted keyboard handler is a second keyboard
 * subscriber, and the chat visit must have exactly one.
 */
export function useKeyboardBottomSpacer() {
  const kbHeight = useSharedValue(0);

  useGenericKeyboardHandler(
    {
      onMove: (e) => {
        'worklet';
        kbHeight.value = Math.abs(e.height);
      },
      onEnd: (e) => {
        'worklet';
        kbHeight.value = e.progress >= 0.5 ? Math.abs(e.height) : 0;
      },
    },
    []
  );

  const spacerStyle = useAnimatedStyle(() => ({ height: kbHeight.value }), [kbHeight]);

  return { spacerStyle };
}
