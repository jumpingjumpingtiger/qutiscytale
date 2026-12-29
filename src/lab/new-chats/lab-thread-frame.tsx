import { useLayoutEffect, useState, type ReactNode, type RefObject } from 'react';
import {
  FlatList,
  Platform,
  StyleSheet,
  View,
  type FlatList as FlatListType,
  type ListRenderItem,
} from 'react-native';
import Animated, {
  useAnimatedStyle,
  useSharedValue,
} from 'react-native-reanimated';
import {
  AndroidSoftInputModes,
  KeyboardController,
  useKeyboardHandler,
} from 'react-native-keyboard-controller';
import { useSafeAreaInsets } from 'react-native-safe-area-context';

import { Spacing } from '@/constants/theme';
import { diag } from '@/utils/diag';

/** Matches LabComposer single-line dock (margins + 40px input + paddings). */
const COMPOSER_BLOCK = 56;

type Props<T> = {
  listRef?: RefObject<FlatListType<T> | null>;
  data: readonly T[];
  keyExtractor: (item: T) => string;
  renderItem: ListRenderItem<T>;
  backgroundColor: string;
  composer: ReactNode;
  listEmpty?: ReactNode;
  onStartReached?: () => void;
};

/**
 * Lab IME — C6c
 *
 * Do NOT use Animated.FlatList + JS useRef: Reanimated freezes the ref and
 * clearing it on unmount throws
 * "set the key `current` … immutable and has been frozen" (blamed on random
 * row render like lab-bubble).
 *
 * Regular FlatList keeps a normal ref; keyboard inset is an Animated footer.
 */
export function LabThreadFrame<T>({
  listRef,
  data,
  keyExtractor,
  renderItem,
  backgroundColor,
  composer,
  listEmpty,
  onStartReached,
}: Props<T>) {
  const insets = useSafeAreaInsets();
  const [bottomGap] = useState(() => Math.max(0, Math.round(insets.bottom)));
  /** Negative when open (same convention as useReanimatedKeyboardAnimation.height). */
  const kbHeight = useSharedValue(0);
  const progress = useSharedValue(0);

  useLayoutEffect(() => {
    if (Platform.OS !== 'android') return;
    KeyboardController.setInputMode(AndroidSoftInputModes.SOFT_INPUT_ADJUST_NOTHING);
    diag('lab/ime', 'mode', { mode: 'flatlist+animatedFooter', bottomGap });
    return () => {
      KeyboardController.setDefaultMode();
    };
  }, [bottomGap]);

  useKeyboardHandler(
    {
      onMove: (e) => {
        'worklet';
        kbHeight.value = -e.height;
        progress.value = e.progress;
      },
      onInteractive: (e) => {
        'worklet';
        kbHeight.value = -e.height;
        progress.value = e.progress;
      },
      onEnd: (e) => {
        'worklet';
        kbHeight.value = -e.height;
        progress.value = e.progress;
      },
    },
    []
  );

  const listFooterStyle = useAnimatedStyle(
    () => ({
      height: COMPOSER_BLOCK + bottomGap * (1 - progress.value) - kbHeight.value + Spacing.one,
    }),
    [bottomGap]
  );

  const composerLiftStyle = useAnimatedStyle(
    () => ({
      transform: [{ translateY: kbHeight.value }],
    }),
    []
  );

  const homeGapStyle = useAnimatedStyle(
    () => ({
      height: bottomGap * (1 - progress.value),
    }),
    [bottomGap]
  );

  return (
    <View style={[styles.root, { backgroundColor }]}>
      <FlatList
        ref={listRef}
        style={[styles.list, { backgroundColor }]}
        contentContainerStyle={styles.listContent}
        data={data as T[]}
        keyExtractor={keyExtractor}
        renderItem={renderItem}
        keyboardShouldPersistTaps="handled"
        keyboardDismissMode={Platform.OS === 'ios' ? 'interactive' : 'on-drag'}
        removeClippedSubviews={false}
        onStartReached={onStartReached}
        onStartReachedThreshold={0.2}
        ListFooterComponent={<Animated.View style={listFooterStyle} />}
        ListEmptyComponent={
          listEmpty ? <View style={styles.empty}>{listEmpty}</View> : null
        }
      />
      <Animated.View
        style={[styles.composerAbs, { backgroundColor }, composerLiftStyle]}
        collapsable={false}>
        {composer}
        <Animated.View style={homeGapStyle} pointerEvents="none" collapsable={false} />
      </Animated.View>
    </View>
  );
}

const styles = StyleSheet.create({
  root: {
    flex: 1,
    minHeight: 0,
    overflow: 'hidden',
  },
  list: {
    flex: 1,
    minHeight: 0,
  },
  listContent: {
    flexGrow: 1,
    justifyContent: 'flex-end',
    paddingTop: Spacing.two,
  },
  composerAbs: {
    position: 'absolute',
    left: 0,
    right: 0,
    bottom: 0,
  },
  empty: {
    flexGrow: 1,
    alignItems: 'center',
    justifyContent: 'center',
    padding: Spacing.four,
  },
});
