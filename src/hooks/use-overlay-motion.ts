import { useEffect, useRef, useState } from 'react';
import { cancelAnimation, Easing, runOnJS, useAnimatedStyle, useReducedMotion, useSharedValue, withTiming } from 'react-native-reanimated';
import { Motion } from '@/constants/motion';

/** Keep the overlay mounted until exit ends. Reopening cancels the old exit. */
export function useOverlayMotion(visible: boolean, onHidden?: () => void) {
  const [mounted, setMounted] = useState(visible);
  const [previousVisible, setPreviousVisible] = useState(visible);
  if (visible !== previousVisible) {
    setPreviousVisible(visible);
    if (visible) setMounted(true);
  }
  const progress = useSharedValue(0);
  const reduced = useReducedMotion();
  const visibleRef = useRef(visible);
  const hiddenRef = useRef(onHidden);
  useEffect(() => { visibleRef.current = visible; hiddenRef.current = onHidden; });
  useEffect(() => {
    const finish = () => {
      if (visibleRef.current) return;
      setMounted(false);
      hiddenRef.current?.();
    };
    cancelAnimation(progress);
    progress.value = withTiming(visible ? 1 : 0, {
      duration: reduced ? 0 : visible ? Motion.overlayIn : Motion.overlayOut,
      easing: Easing.out(Easing.cubic),
    }, (finished) => { if (finished && !visible) runOnJS(finish)(); });
    return () => cancelAnimation(progress);
  }, [visible, progress, reduced]);
  const fadeStyle = useAnimatedStyle(() => ({ opacity: progress.value }));
  const cardStyle = useAnimatedStyle(() => ({ transform: [{ scale: 0.96 + 0.04 * progress.value }] }));
  return { mounted: mounted || visible, fadeStyle, cardStyle };
}
