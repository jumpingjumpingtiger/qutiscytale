import { forwardRef, useEffect, useState } from 'react';
import { Pressable, StyleSheet, type PressableProps, type View } from 'react-native';
import Animated, { useAnimatedStyle, useReducedMotion, useSharedValue, withTiming } from 'react-native-reanimated';
import { Motion } from '@/constants/motion';

const AnimatedPressable = Animated.createAnimatedComponent(Pressable);

/** Preserve Pressable's layout, responder cancellation and refs; never add ripple. */
export const InteractionPressable = forwardRef<View, PressableProps & {
  feedback?: 'auto' | 'none';
}>(function InteractionPressable({ style, onPressIn, onPressOut, feedback = 'auto', disabled, ...props }, ref) {
  const [pressed, setPressed] = useState(false);
  const progress = useSharedValue(0);
  const reduced = useReducedMotion();
  const animate = feedback !== 'none' && props.accessibilityRole === 'button' && !disabled;
  if (disabled && pressed) setPressed(false);
  const restStyle = typeof style === 'function' ? style({ pressed: false, hovered: false }) : style;
  const restOpacity = StyleSheet.flatten(restStyle)?.opacity;
  const opacity = typeof restOpacity === 'number' ? restOpacity : 1;
  useEffect(() => { if (disabled) progress.set(0); }, [disabled, progress]);
  const pressStyle = useAnimatedStyle(() => ({ opacity: animate ? opacity * (1 - 0.18 * progress.value) : opacity }));
  return <AnimatedPressable {...props} ref={ref} disabled={disabled}
    // An explicitly transparent config also protects callers forwarding a config.
    android_ripple={undefined}
    onPressIn={(event) => {
      if (typeof style === 'function') setPressed(true);
      if (animate) progress.value = withTiming(1, { duration: reduced ? 0 : Motion.pressIn });
      onPressIn?.(event);
    }}
    onPressOut={(event) => {
      if (typeof style === 'function') setPressed(false);
      if (animate) progress.value = withTiming(0, { duration: reduced ? 0 : Motion.pressOut });
      onPressOut?.(event);
    }}
    style={[typeof style === 'function' ? style({ pressed: !disabled && pressed, hovered: false }) : style, pressStyle]} />;
});
