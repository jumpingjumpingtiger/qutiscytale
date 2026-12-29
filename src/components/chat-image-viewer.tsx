import { AppAlert as Alert } from '@/components/app-alert';
/* eslint-disable react-hooks/immutability -- Reanimated SharedValues are intentionally mutated by gesture worklets. */
import {useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  ActivityIndicator, Modal, Platform, StatusBar, StyleSheet, Text, useWindowDimensions, View} from 'react-native';
import { InteractionPressable as Pressable } from '@/components/interaction-pressable';
import { Image } from 'expo-image';
import { Gesture, GestureDetector, GestureHandlerRootView } from 'react-native-gesture-handler';
import Animated, {
  Easing,
  Extrapolation,
  interpolate,
  runOnJS,
  useAnimatedStyle,
  useSharedValue,
  useReducedMotion,
  withTiming,
} from 'react-native-reanimated';
import { useSafeAreaInsets } from 'react-native-safe-area-context';

import { DownloadIcon, ForwardIcon, ShareIcon } from '@/components/qr-icons';
import { Fonts, Spacing } from '@/constants/theme';
import { useTheme } from '@/hooks/use-theme';
import { Motion } from '@/constants/motion';
import { saveLocalFile, shareLocalFile } from '@/services/chat-media-actions';

export type ChatImageOrigin = {
  /** Absolute screen coordinates supplied by the native message cell. */
  x: number;
  y: number;
  width: number;
  height: number;
};

export function ChatImageViewer({
  uri,
  fileName,
  origin,
  onClose,
  onForward,
}: {
  uri: string;
  fileName: string;
  origin?: ChatImageOrigin | null;
  onClose: () => void;
  onForward?: () => void;
}) {
  const insets = useSafeAreaInsets();
  // Lock before StatusBar.hide collapses top inset to 0 on MIUI (agent.61 §2).
  const [lockedInsets, setLockedInsets] = useState({ top: insets.top, bottom: insets.bottom });
  if (insets.top > lockedInsets.top || insets.bottom > lockedInsets.bottom) {
    setLockedInsets({ top: Math.max(lockedInsets.top, insets.top), bottom: Math.max(lockedInsets.bottom, insets.bottom) });
  }
  const statusPad = Math.max(lockedInsets.top, insets.top, 0);
  const navPad = Math.max(lockedInsets.bottom, insets.bottom, 0);
  const theme = useTheme();
  const { width: screenW, height: screenH } = useWindowDimensions();
  const [busy, setBusy] = useState(false);
  const [actionsOpen, setActionsOpen] = useState(false);
  const [viewport, setViewport] = useState<{
    x: number;
    y: number;
    width: number;
    height: number;
  } | null>(null);
  const rootRef = useRef<View>(null);
  const opened = useSharedValue(false);
  const closingFlag = useSharedValue(false);
  const [closing, setClosing] = useState(false);
  const reduced = useReducedMotion();
  const transition = useSharedValue(origin ? 0 : 1);
  const scale = useSharedValue(1);
  const savedScale = useSharedValue(1);
  const tx = useSharedValue(0);
  const ty = useSharedValue(0);

  useEffect(() => {
    const previousStyle = StatusBar.pushStackEntry({
      animated: true,
      barStyle: 'light-content',
      backgroundColor: '#000000',
      translucent: true,
    });
    if (Platform.OS === 'android') {
      StatusBar.setBackgroundColor('#000000', true);
      StatusBar.setHidden(true, 'fade');
    }
    return () => {
      if (Platform.OS === 'android') {
        StatusBar.setHidden(false, 'fade');
      }
      StatusBar.popStackEntry(previousStyle);
      if (Platform.OS === 'android') {
        StatusBar.setBackgroundColor(theme.background, true);
      }
    };
  }, [theme.background]);

  const measureViewport = useCallback(() => {
    requestAnimationFrame(() => {
      rootRef.current?.measureInWindow((x, y, width, height) => {
        if (width <= 0 || height <= 0) return;
        setViewport((previous) => {
          if (
            previous &&
            previous.x === x &&
            previous.y === y &&
            previous.width === width &&
            previous.height === height
          ) {
            return previous;
          }
          return { x, y, width, height };
        });
      });
    });
  }, []);

  const startOpenTransition = useCallback(() => {
    if (!viewport || opened.get() || closingFlag.get()) return;
    opened.set(true);
    if (!origin) {
      transition.value = 1;
      return;
    }
    transition.value = 0;
    transition.value = withTiming(1, {
      duration: reduced ? 0 : Motion.heroIn,
      easing: Easing.out(Easing.cubic),
    });
  }, [origin, transition, viewport, reduced, opened, closingFlag]);

  const closeAnimated = useCallback(() => {
    if (closingFlag.get()) return;
    closingFlag.set(true);
    setClosing(true);
    setActionsOpen(false);
    const closeDuration = reduced ? 0 : Motion.heroOut;
    const closeEasing = Easing.inOut(Easing.cubic);
    // The gesture transform and hero rectangle must land on the source in the
    // same frame. A shorter 140ms gesture reset made the image briefly change
    // scale inside the still-running 200ms hero close, which reads as a bounce.
    scale.value = withTiming(1, { duration: closeDuration, easing: closeEasing });
    savedScale.value = 1;
    tx.value = withTiming(0, { duration: closeDuration, easing: closeEasing });
    ty.value = withTiming(0, { duration: closeDuration, easing: closeEasing });
    if (!opened.get()) {
      onClose();
      return;
    }
    transition.value = withTiming(
      0,
      { duration: closeDuration, easing: closeEasing },
      (finished) => {
        if (finished) runOnJS(onClose)();
      }
    );
  }, [onClose, savedScale, scale, transition, tx, ty, reduced, opened, closingFlag]);

  const openActions = useCallback(() => {
    setActionsOpen(true);
  }, []);

  const pinch = useMemo(
    () =>
      Gesture.Pinch()
        .onUpdate((e) => {
          scale.value = Math.min(4, Math.max(1, savedScale.value * e.scale));
        })
        .onEnd(() => {
          savedScale.value = scale.value;
        }),
    [scale, savedScale]
  );

  const pan = useMemo(
    () =>
      Gesture.Pan()
        .onUpdate((e) => {
          if (scale.value <= 1) return;
          tx.value = e.translationX;
          ty.value = e.translationY;
        })
        .onEnd(() => {
          if (scale.value <= 1) {
            tx.value = withTiming(0);
            ty.value = withTiming(0);
          }
        }),
    [scale, tx, ty]
  );

  const doubleTap = useMemo(
    () =>
      Gesture.Tap()
        .numberOfTaps(2)
        .onEnd(() => {
          if (scale.value > 1) {
            scale.value = withTiming(1);
            savedScale.value = 1;
            tx.value = withTiming(0);
            ty.value = withTiming(0);
          } else {
            scale.value = withTiming(2);
            savedScale.value = 2;
          }
        }),
    [scale, savedScale, tx, ty]
  );

  const longPress = useMemo(
    () =>
      Gesture.LongPress()
        .minDuration(320)
        .maxDistance(12)
        .onStart(() => {
          runOnJS(openActions)();
        }),
    [openActions]
  );

  const singleTap = useMemo(
    () =>
      Gesture.Tap()
        .numberOfTaps(1)
        .onEnd((_event, success) => {
          if (success) runOnJS(closeAnimated)();
        }),
    [closeAnimated]
  );

  const composed = useMemo(
    () =>
      Gesture.Simultaneous(
        pinch,
        pan,
        // Confirm a single tap only after double-tap / long-press fail.
        Gesture.Exclusive(doubleTap, longPress, singleTap)
      ),
    [pinch, pan, doubleTap, longPress, singleTap]
  );

  const animStyle = useAnimatedStyle(() => ({
    transform: [
      { translateX: tx.value },
      { translateY: ty.value },
      { scale: scale.value },
    ],
  }));

  const startRect = useMemo(() => {
    if (!origin || !viewport) return null;
    return {
      x: origin.x - viewport.x,
      y: origin.y - viewport.y,
      width: Math.max(1, origin.width),
      height: Math.max(1, origin.height),
    };
  }, [origin, viewport]);

  const targetRect = useMemo(() => {
    if (!startRect) return null;
    const width = viewport?.width ?? screenW;
    const height = Math.max(1, (viewport?.height ?? screenH) - statusPad - navPad);
    const aspect = startRect.width / Math.max(1, startRect.height);
    const fittedWidth = Math.min(width, height * aspect);
    const fittedHeight = fittedWidth / aspect;
    return {
      x: (width - fittedWidth) / 2,
      y: statusPad + (height - fittedHeight) / 2,
      width: fittedWidth,
      height: fittedHeight,
    };
  }, [navPad, screenH, screenW, startRect, statusPad, viewport]);

  const transitionStyle = useAnimatedStyle(() => {
    const start = startRect;
    const targetWidth = viewport?.width ?? screenW;
    const targetHeight = Math.max(1, (viewport?.height ?? screenH) - statusPad - navPad);
    if (!start) {
      return {
        left: 0,
        top: statusPad,
        width: targetWidth,
        height: targetHeight,
        borderRadius: 0,
        opacity: transition.value,
        transform: [{ scale: 0.96 + 0.04 * transition.value }],
      };
    }
    const p = transition.value;
    const end = targetRect ?? {
      x: 0,
      y: statusPad,
      width: targetWidth,
      height: targetHeight,
    };
    return {
      // Both ends use the same image aspect ratio. Animating a card rectangle
      // to the whole viewport made contain-fit media change scale again when
      // the modal unmounted back to the list cell.
      left: interpolate(p, [0, 1], [start.x, end.x], Extrapolation.CLAMP),
      top: interpolate(p, [0, 1], [start.y, end.y], Extrapolation.CLAMP),
      width: interpolate(p, [0, 1], [start.width, end.width], Extrapolation.CLAMP),
      height: interpolate(p, [0, 1], [start.height, end.height], Extrapolation.CLAMP),
      borderRadius: interpolate(p, [0, 1], [6, 0], Extrapolation.CLAMP),
      opacity: 1,
    };
  }, [screenH, screenW, startRect, targetRect, transition, viewport, statusPad, navPad]);

  const backdropStyle = useAnimatedStyle(() => ({
    opacity: interpolate(transition.value, [0, 1], [0, 1], Extrapolation.CLAMP),
  }));

  const chromeStyle = useAnimatedStyle(() => ({
    opacity: transition.value,
  }));

  async function onSave() {
    setBusy(true);
    try {
      await saveLocalFile(uri, fileName);
      Alert.alert('Saved', 'Image saved to gallery / Files.');
    } catch (e) {
      Alert.alert('Save failed', e instanceof Error ? e.message : 'Unknown error');
    } finally {
      setBusy(false);
    }
  }

  async function onShare() {
    setBusy(true);
    try {
      await shareLocalFile(uri, fileName);
    } catch (e) {
      Alert.alert('Share failed', e instanceof Error ? e.message : 'Unknown error');
    } finally {
      setBusy(false);
    }
  }

  function runAction(fn: () => void) {
    setActionsOpen(false);
    fn();
  }

  return (
    <Modal
      visible
      animationType="none"
      hardwareAccelerated
      transparent
      statusBarTranslucent
      navigationBarTranslucent
      onRequestClose={closeAnimated}>
      <GestureHandlerRootView style={styles.root}>
        <View ref={rootRef} pointerEvents={closing ? 'none' : 'auto'} style={styles.root} onLayout={measureViewport}>
          <Animated.View pointerEvents="none" style={[styles.backdrop, backdropStyle]} />
          {/* Cover status / nav chrome while open so MIUI restores in sync on close. */}
          <Animated.View
            pointerEvents="none"
            style={[styles.systemScrim, backdropStyle, { top: 0, height: statusPad }]}
          />
          <Animated.View
            pointerEvents="none"
            style={[styles.systemScrim, backdropStyle, { bottom: 0, height: navPad }]}
          />
          {viewport ? (
            <Animated.View
              style={[
                styles.imageTransition,
                transitionStyle,
              ]}>
              <GestureDetector gesture={composed}>
                <Animated.View style={[styles.imageWrap, animStyle]}>
                  <Image
                    source={{ uri }}
                    style={styles.image}
                    contentFit="contain"
                    cachePolicy="memory-disk"
                    priority="high"
                    transition={0}
                    onLoad={startOpenTransition}
                    onError={startOpenTransition}
                  />
                </Animated.View>
              </GestureDetector>
            </Animated.View>
          ) : null}
          <Animated.View
            style={[styles.top, { paddingTop: statusPad + 8 }, chromeStyle]}
            pointerEvents="box-none">
            <View style={styles.topActions}>
              <Pressable
                accessibilityRole="button"
                accessibilityLabel="Image actions"
                onPress={openActions}
                style={({ pressed }) => [styles.chip, { opacity: pressed ? 0.7 : 1 }]}>
                <Text style={styles.menuLabel}>•••</Text>
              </Pressable>
              <Pressable
                accessibilityRole="button"
                accessibilityLabel="Close"
                onPress={closeAnimated}
                style={({ pressed }) => [styles.chip, { opacity: pressed ? 0.7 : 1 }]}>
                <Text style={styles.chipLabel}>×</Text>
              </Pressable>
            </View>
          </Animated.View>
          {busy ? (
            <View style={[styles.busy, { paddingBottom: navPad + 12 }]}>
              <ActivityIndicator color="#fff" />
            </View>
          ) : null}

          {actionsOpen ? (
            <Pressable
              style={styles.actionsBackdrop}
              onPress={() => setActionsOpen(false)}
              accessibilityRole="button"
              accessibilityLabel="Dismiss actions">
              <Pressable
                style={[
                  styles.actionsSheet,
                  {
                    backgroundColor: theme.backgroundElement,
                    marginBottom: navPad + Spacing.three,
                  },
                ]}
                onPress={(e) => e.stopPropagation()}>
                <Text
                  style={[
                    styles.actionsTitle,
                    { color: theme.textSecondary, fontFamily: Fonts.rounded },
                  ]}
                  numberOfLines={1}>
                  {fileName}
                </Text>
                <View style={styles.actionsRowHorizontal}>
                  <Pressable
                    accessibilityRole="button"
                    disabled={busy}
                    onPress={() => runAction(() => void onSave())}
                    style={({ pressed }) => [
                      styles.actionCell,
                      { opacity: pressed ? 0.7 : 1 },
                    ]}>
                    <DownloadIcon size={26} color={theme.text} />
                    <Text
                      style={[styles.actionsLabel, { color: theme.text, fontFamily: Fonts.rounded }]}>
                      Save
                    </Text>
                  </Pressable>
                  <Pressable
                    accessibilityRole="button"
                    disabled={busy}
                    onPress={() => runAction(() => void onShare())}
                    style={({ pressed }) => [
                      styles.actionCell,
                      { opacity: pressed ? 0.7 : 1 },
                    ]}>
                    <ShareIcon size={26} color={theme.text} />
                    <Text
                      style={[styles.actionsLabel, { color: theme.text, fontFamily: Fonts.rounded }]}>
                      Share
                    </Text>
                  </Pressable>
                  {onForward ? <Pressable
                    accessibilityRole="button"
                    disabled={busy}
                    onPress={() => runAction(() => { onForward(); closeAnimated(); })}
                    style={({ pressed }) => [styles.actionCell, { opacity: pressed ? 0.7 : 1 }]}>
                    <ForwardIcon size={26} color={theme.text} />
                    <Text style={[styles.actionsLabel, { color: theme.text, fontFamily: Fonts.rounded }]}>Forward</Text>
                  </Pressable> : null}
                </View>
              </Pressable>
            </Pressable>
          ) : null}
        </View>
      </GestureHandlerRootView>
    </Modal>
  );
}

const styles = StyleSheet.create({
  root: {
    flex: 1,
    backgroundColor: 'transparent',
  },
  backdrop: {
    ...StyleSheet.absoluteFill,
    backgroundColor: '#000',
  },
  systemScrim: {
    position: 'absolute',
    left: 0,
    right: 0,
    backgroundColor: '#000',
    zIndex: 2,
  },
  imageTransition: {
    position: 'absolute',
    left: 0,
    right: 0,
    overflow: 'hidden',
  },
  imageWrap: {
    flex: 1,
    overflow: 'hidden',
  },
  image: {
    width: '100%',
    height: '100%',
  },
  top: {
    position: 'absolute',
    top: 0,
    left: 0,
    right: 0,
    paddingHorizontal: Spacing.three,
    flexDirection: 'row',
    justifyContent: 'flex-end',
  },
  topActions: { flexDirection: 'row', alignItems: 'center', gap: Spacing.two },
  busy: {
    position: 'absolute',
    left: 0,
    right: 0,
    bottom: 0,
    alignItems: 'center',
  },
  chip: {
    backgroundColor: 'rgba(255,255,255,0.16)',
    width: 42,
    height: 42,
    alignItems: 'center',
    justifyContent: 'center',
    borderRadius: 21,
  },
  chipLabel: {
    color: '#fff',
    fontSize: 30,
    lineHeight: 34,
    fontWeight: '400',
  },
  menuLabel: { color: '#fff', fontSize: 20, lineHeight: 22, fontWeight: '700', letterSpacing: 1 },
  actionsBackdrop: {
    ...StyleSheet.absoluteFill,
    backgroundColor: 'rgba(0,0,0,0.45)',
    justifyContent: 'flex-end',
    paddingHorizontal: Spacing.three,
  },
  actionsSheet: {
    borderRadius: 16,
    overflow: 'hidden',
    paddingBottom: Spacing.two,
  },
  actionsTitle: {
    fontSize: 13,
    fontWeight: '600',
    paddingHorizontal: Spacing.three,
    paddingTop: Spacing.three,
    paddingBottom: Spacing.one,
  },
  actionsRowHorizontal: {
    flexDirection: 'row',
    justifyContent: 'space-evenly',
    paddingVertical: Spacing.two,
  },
  actionCell: {
    alignItems: 'center',
    justifyContent: 'center',
    minWidth: 88,
    gap: 8,
    paddingVertical: 10,
  },
  actionsLabel: {
    fontSize: 14,
    fontWeight: '600',
    textAlign: 'center',
  },
});
