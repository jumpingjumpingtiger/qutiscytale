import { createContext, useContext, useState, type ComponentProps } from 'react';
import type { ModalProps, PressableProps } from 'react-native';
import { Modal } from 'react-native';
import Animated from 'react-native-reanimated';
import { useOverlayMotion } from '@/hooks/use-overlay-motion';
import { InteractionPressable } from '@/components/interaction-pressable';

const CardMotion = createContext<ReturnType<typeof useOverlayMotion>['cardStyle'] | null>(null);
const AnimatedCard = Animated.createAnimatedComponent(InteractionPressable);

export function MotionCard({ style, ...props }: ComponentProps<typeof Animated.View>) {
  const motion = useContext(CardMotion);
  return <Animated.View {...props} style={[style, motion]} />;
}

export function MotionPressableCard({ style, ...props }: PressableProps) {
  const motion = useContext(CardMotion);
  return <AnimatedCard {...props} feedback="none"
    style={[typeof style === 'function' ? style({ pressed: false, hovered: false }) : style, motion]} />;
}

/** Full-screen backdrop fades on the same clock; child layout stays unchanged. */
export function MotionModal({ visible = true, children, ...props }: ModalProps) {
  const motion = useOverlayMotion(visible);
  const [retained, setRetained] = useState(children);
  if (visible && retained !== children) setRetained(children);
  return <Modal {...props} visible={motion.mounted} animationType="none">
    <Animated.View pointerEvents={visible ? 'auto' : 'none'} style={[{ flex: 1 }, motion.fadeStyle]}>
      <CardMotion.Provider value={motion.cardStyle}>{visible ? children : retained}</CardMotion.Provider>
    </Animated.View>
  </Modal>;
}
