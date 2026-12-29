/* eslint-disable react-hooks/immutability -- Reanimated SharedValues are animation state. */
import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { Platform, ScrollView, StyleSheet, Text, View, useWindowDimensions, type StyleProp, type ViewStyle } from 'react-native';
import { router } from 'expo-router';
import { Gesture, GestureDetector, GestureHandlerRootView } from 'react-native-gesture-handler';
import Animated, { Easing, interpolate, runOnJS, useAnimatedStyle, useReducedMotion, useSharedValue, withSpring, withTiming } from 'react-native-reanimated';
import type { SharedValue } from 'react-native-reanimated';
import { useSafeAreaInsets } from 'react-native-safe-area-context';
import { ChatShellHeaderBar } from '@/components/chat-thread/chat-shell-header';
import { IdentityAvatar } from '@/components/identity-avatar';
import { Motion } from '@/constants/motion';
import { useTheme } from '@/hooks/use-theme';
import { getProfileTransition, releaseProfileTransition, retainProfileTransition, type ScreenRect } from '@/utils/profile-transition';
import type { AvatarId } from '@/constants/avatars';

const ProfileProgressContext = createContext<SharedValue<number> | null>(null);

/** Reveal a profile section later on the same timeline as its avatar hero. */
export function ProfileTransitionPhase({ children, start, end, offsetY = 8 }: {
  children: ReactNode; start: number; end: number; offsetY?: number;
}) {
  const progress = useContext(ProfileProgressContext);
  const style = useAnimatedStyle(() => progress ? ({
    // Keep content legible on the first frame; a fully transparent start made
    // rows look like they blinked into existence after the avatar landed.
    opacity: interpolate(progress.value, [start, end], [0.92, 1], 'clamp'),
    transform: [{ translateY: interpolate(progress.value, [start, end], [Math.min(offsetY, 4), 0], 'clamp') }],
  }) : {});
  if (!progress) return <>{children}</>;
  // The profile ScrollView centers its content. Preserve each phase's full
  // row width so the animated wrapper does not shrink-wrap cards and actions.
  return <Animated.View style={[{ alignSelf: 'stretch' }, style]}>{children}</Animated.View>;
}

function measure(view: View | null): Promise<ScreenRect | null> {
  return new Promise((resolve) => {
    if (!view) { resolve(null); return; }
    const timer = setTimeout(() => resolve(null), 150);
    view.measureInWindow((x, y, width, height) => {
      clearTimeout(timer);
      resolve(width > 0 && height > 0 ? { x, y, width, height } : null);
    });
  });
}

/** Keep the route fully visible while its avatar briefly bridges from the source row. */
export function ProfileTransitionFrame({ transitionId, avatarId, avatarContent, title, contentStyle, children }: {
  transitionId?: string; avatarId?: AvatarId; avatarContent?: (size: number) => ReactNode; title: string;
  contentStyle?: StyleProp<ViewStyle>; children: ReactNode;
}) {
  const theme = useTheme();
  const insets = useSafeAreaInsets();
  const [origin] = useState(() => getProfileTransition(transitionId));
  const [overlay, setOverlay] = useState(Boolean(origin));
  const root = useRef<View>(null);
  const avatar = useRef<View>(null);
  const started = useRef(false);
  const alive = useRef(true);
  const reduced = useReducedMotion();
  const { width: windowWidth } = useWindowDimensions();
  const progress = useSharedValue(origin ? 0 : 1);
  const swipeX = useSharedValue(0);
  const swipeClosing = useSharedValue(false);
  const dismissTravel = Math.min(112, windowWidth * 0.28);
  const ready = useSharedValue(0);
  const from = useSharedValue({ x: 0, y: 0, width: 96, height: 96 });
  const to = useSharedValue({ x: 0, y: 0, width: 96, height: 96 });
  const finishOpen = useCallback(() => { if (alive.current) setOverlay(false); }, []);

  const prepare = useCallback(async () => {
    if (!origin || started.current) return;
    const [box, target] = await Promise.all([measure(root.current), measure(avatar.current)]);
    if (!alive.current || !box || !target || started.current) return;
    started.current = true;
    from.value = { x: origin.x - box.x, y: origin.y - box.y, width: origin.width, height: origin.height };
    // The avatar is measured at its final on-screen position. Keep the hero
    // endpoint identical to that position so it does not jump when the overlay
    // disappears and the real avatar becomes visible.
    to.value = { ...target, x: target.x - box.x, y: target.y - box.y };
    ready.value = 1;
    progress.value = withTiming(1, { duration: reduced ? 0 : Motion.heroIn, easing: Easing.out(Easing.cubic) },
      (done) => { if (done) runOnJS(finishOpen)(); });
  }, [origin, from, to, progress, ready, reduced, finishOpen]);
  useEffect(() => {
    alive.current = true;
    retainProfileTransition(transitionId);
    // Never leave the source avatar hidden indefinitely if layout measurement fails.
    const timer = setTimeout(() => {
      if (!started.current) {
        started.current = true;
        progress.value = 1;
        finishOpen();
      }
    }, 500);
    return () => {
      alive.current = false; clearTimeout(timer); releaseProfileTransition(transitionId);
    };
  }, [finishOpen, progress, transitionId]);

  const heroStyle = useAnimatedStyle(() => ({
    opacity: ready.value,
    transform: [
      { translateX: interpolate(progress.value, [0, 1], [from.value.x + from.value.width / 2 - 48, to.value.x + to.value.width / 2 - 48]) },
      { translateY: interpolate(progress.value, [0, 1], [from.value.y + from.value.height / 2 - 48, to.value.y + to.value.height / 2 - 48]) },
      { scale: interpolate(progress.value, [0, 1], [from.value.width / 96, to.value.width / 96]) },
    ],
  }));
  const back = useCallback(() => router.back(), []);
  const swipeStyle = useAnimatedStyle(() => ({
    opacity: interpolate(swipeX.value, [0, dismissTravel], [1, 0]),
    transform: [{ translateX: swipeX.value }],
  }));
  const backGesture = useMemo(() => Gesture.Pan()
    .enabled(Platform.OS === 'android' && Boolean(origin) && !overlay)
    .activeOffsetX(16)
    .failOffsetY([-18, 18])
    .onBegin(() => { swipeClosing.value = false; })
    .onUpdate((event) => {
      swipeX.value = Math.min(dismissTravel, Math.max(0, event.translationX));
    })
    .onEnd((event) => {
      const shouldClose = event.translationX > windowWidth * 0.22 || event.velocityX > 850;
      if (shouldClose) {
        swipeClosing.value = true;
        swipeX.value = withTiming(dismissTravel, { duration: 140, easing: Easing.out(Easing.cubic) }, (finished) => {
          if (finished) runOnJS(back)();
        });
      } else {
        swipeX.value = withSpring(0, { damping: 24, stiffness: 260, mass: 0.7 });
      }
    })
    .onFinalize(() => {
      if (!swipeClosing.value && swipeX.value > 0) {
        swipeX.value = withSpring(0, { damping: 24, stiffness: 260, mass: 0.7 });
      }
    }), [back, dismissTravel, overlay, origin, swipeClosing, swipeX, windowWidth]);

  return <GestureHandlerRootView style={{ flex: 1 }}>
    <GestureDetector gesture={backGesture}>
    <Animated.View ref={root} collapsable={false} style={[{ flex: 1, backgroundColor: theme.background }, swipeStyle]} onLayout={() => void prepare()}>
    <View style={{ flex: 1, paddingTop: origin ? insets.top : 0 }}>
      {origin ? <ChatShellHeaderBar backgroundColor={theme.background} textColor={theme.text} onBack={() => router.back()}
        title={<Text style={{ color: theme.text, fontSize: 18, fontWeight: '600' }}>{title}</Text>} /> : null}
      <ProfileProgressContext.Provider value={progress}>
        <ScrollView contentInsetAdjustmentBehavior={origin ? 'never' : 'automatic'} contentContainerStyle={contentStyle}
          scrollEnabled={!overlay}>
          <View ref={avatar} collapsable={false} onLayout={() => void prepare()} style={{ alignSelf: 'center', opacity: overlay ? 0 : 1 }}>
            {origin?.avatarContent?.(96) ?? avatarContent?.(96) ?? <IdentityAvatar avatarId={origin?.avatarId ?? avatarId} size={96} />}
          </View>
          {children}
        </ScrollView>
      </ProfileProgressContext.Provider>
    </View>
    {overlay ? <Animated.View pointerEvents="none" style={[{ position: 'absolute', width: 96, height: 96 }, heroStyle]}>
      {origin?.avatarContent?.(96) ?? avatarContent?.(96) ?? <IdentityAvatar avatarId={origin?.avatarId ?? avatarId} size={96} />}
    </Animated.View> : null}
    </Animated.View>
    </GestureDetector>
  </GestureHandlerRootView>;
}
