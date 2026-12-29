import { Animated, Easing } from 'react-native';

type TransitionProgress = Animated.AnimatedInterpolation<number>;
type CardInterpolatorArgs = {
  current: { progress: TransitionProgress };
  layouts: { screen: { width: number; height: number } };
};

/**
 * Keep the pushed card directly tied to stack progress so an interactive pop
 * follows the finger instead of reaching a short travel limit before removal.
 */
const shortCardInterpolator = ({ current, layouts: { screen } }: CardInterpolatorArgs) => {
  const dismissTravel = Math.min(112, screen.width * 0.28);
  const incomingX = current.progress.interpolate({
    inputRange: [0, 1],
    // Move only a short segment; the matching opacity reaches zero before the
    // route is removed, avoiding a full-width drag trail on interactive pop.
    outputRange: [dismissTravel, 0],
    extrapolate: 'clamp',
  });

  const openingOpacity = current.progress.interpolate({
    inputRange: [0, 0.55, 1],
    outputRange: [0, 0.4, 1],
    extrapolate: 'clamp',
  });
  return {
    cardStyle: {
      // Keep the small reveal fade as a direct interpolation. Composing native
      // add/multiply/subtract nodes races node teardown when several JS-stack
      // routes are opened and popped quickly. Android then logs an invalid
      // Animated node ID and drops animation frames.
      opacity: openingOpacity,
      transform: [{ translateX: incomingX }],
    },
  };
};

const shortTiming = {
  animation: 'timing' as const,
  config: {
    duration: 245,
    easing: Easing.out(Easing.cubic),
    useNativeDriver: true,
  },
};

const shortCloseTiming = {
  animation: 'timing' as const,
  config: {
    duration: 150,
    // Finish the short retreat promptly, then fade fully before removing the route.
    easing: Easing.out(Easing.cubic),
    useNativeDriver: true,
  },
};

export const shortPreparedTransition = {
  gestureDirection: 'horizontal' as const,
  gestureEnabled: true,
  gestureResponseDistance: 28,
  animationTypeForReplace: 'push' as const,
  transitionSpec: { open: shortTiming, close: shortCloseTiming },
  cardStyleInterpolator: shortCardInterpolator,
  headerMode: 'screen' as const,
  detachPreviousScreen: false,
  freezeOnBlur: false,
  cardShadowEnabled: false,
  cardOverlayEnabled: false,
};

/** Native-stack presets used by the app's root Expo Router navigator. */
export const nativePushTransition = {
  animation: 'ios_from_right' as const,
  animationTypeForReplace: 'push' as const,
  freezeOnBlur: false,
};

export const nativeChatTransition = {
  ...nativePushTransition,
  // Use react-native-screens' coordinated foreground/background Fragment
  // transaction. Android resource overrides keep this parallax short so Chat
  // does not travel the full screen width.
  animation: 'ios_from_right' as const,
};

export const nativeDetailTransition = {
  ...nativePushTransition,
  // Native Stack accepts `ios_from_right` on Android and resolves it to its
  // supported iOS-style push. `fade_from_right` is a JS-stack-only preset and
  // crashes react-native-screens when passed to this native navigator.
};

export const nativeModalTransition = {
  animation: 'fade' as const,
  freezeOnBlur: false,
};

const modalRoutes = new Set([
  'share-targets',
  'identity-share-open',
  'scan',
  'identity-qr',
  'group-invite-qr',
  'invite-send',
  'invite-open',
  'file-ticket-qr',
  'banner-reward-wait',
]);

export const detailScreenOptions = shortPreparedTransition;

export function rootTransitionOptions(routeName: string) {
  return modalRoutes.has(routeName) ? nativeModalTransition : nativePushTransition;
}

export function profileScreenOptions(params: unknown) {
  const transitionId = typeof params === 'object' && params !== null &&
    'transitionId' in params ? (params as { transitionId?: unknown }).transitionId : undefined;
  if (typeof transitionId === 'string' && transitionId.length > 0) {
    // A staged avatar hero owns this navigation's motion; avoid layering a
    // second horizontal route animation over it.
    return {
      animation: 'none' as const,
      headerShown: false,
      freezeOnBlur: false,
      // Android's native-stack gesture is disabled while the avatar hero owns
      // the push. ProfileTransitionFrame supplies the matching interactive pop.
      gestureEnabled: false,
    };
  }
  return nativeDetailTransition;
}
