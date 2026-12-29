import { useRef, useState } from 'react';
import { Modal, StyleSheet, Text, View } from 'react-native';
import Animated from 'react-native-reanimated';
import { InteractionPressable as Pressable } from '@/components/interaction-pressable';
import { useSafeAreaInsets } from 'react-native-safe-area-context';

import { Fonts, Spacing } from '@/constants/theme';
import { useTheme } from '@/hooks/use-theme';
import { useOverlayMotion } from '@/hooks/use-overlay-motion';
import type { ScreenRect } from '@/utils/profile-transition';

export type GroupMenuAction = {
  key: string;
  /** Visible label, e.g. Members / QR */
  label: string;
  /** Leading glyph: Members / QR / + / … */
  icon: string;
  destructive?: boolean;
  onPress: () => void;
};

type Props = {
  visible: boolean;
  actions: GroupMenuAction[];
  onClose: () => void;
  anchor?: ScreenRect | null;
};

/** Vertical dropdown under the group header ⋯ control. */
export function GroupOverflowMenu({ visible, actions, onClose, anchor }: Props) {
  const theme = useTheme();
  const insets = useSafeAreaInsets();
  const root = useRef<View>(null);
  const pending = useRef<(() => void) | null>(null);
  const [box, setBox] = useState<ScreenRect | null>(null);
  const [height, setHeight] = useState(0);
  const motion = useOverlayMotion(visible, () => { const action = pending.current; pending.current = null; action?.(); });
  const localY = anchor && box ? anchor.y + anchor.height - box.y : insets.top + 44;
  const top = box ? Math.max(insets.top + 4, Math.min(localY, box.height - height - insets.bottom - 8)) : localY;
  const right = anchor && box ? Math.max(8, box.width - (anchor.x + anchor.width - box.x)) : 10;

  return (
    <Modal visible={motion.mounted} transparent animationType="none" onRequestClose={onClose}>
      <Animated.View ref={root} onLayout={() => root.current?.measureInWindow((x, y, width, height) => setBox({ x, y, width, height }))}
        pointerEvents={visible ? 'auto' : 'none'} style={[{ flex: 1 }, motion.fadeStyle]}>
      <Pressable style={styles.backdrop} onPress={onClose}>
        <Animated.View onLayout={(e) => setHeight(e.nativeEvent.layout.height)}
          style={[styles.anchor, { top, right, transformOrigin: 'right top', opacity: anchor && (!box || !height) ? 0 : 1 }, motion.cardStyle]} pointerEvents="box-none">
          <Pressable
            style={[
              styles.sheet,
              {
                backgroundColor: theme.backgroundElement,
                borderColor: theme.border,
              },
            ]}
            onPress={(e) => e.stopPropagation()}>
            {actions.map((action, index) => (
              <Pressable
                key={action.key}
                accessibilityRole="button"
                accessibilityLabel={action.label}
                onPress={() => {
                  if (pending.current) return;
                  pending.current = action.onPress;
                  onClose();
                }}
                style={({ pressed }) => [
                  styles.row,
                  index > 0 && {
                    borderTopColor: theme.border,
                    borderTopWidth: StyleSheet.hairlineWidth,
                  },
                  { backgroundColor: pressed ? theme.backgroundSelected : 'transparent' },
                ]}>
                <Text
                  style={[
                    styles.icon,
                    {
                      color: action.destructive ? theme.danger : theme.text,
                      fontFamily: Fonts.rounded,
                    },
                  ]}>
                  {action.icon}
                </Text>
                <Text
                  style={[
                    styles.label,
                    {
                      color: action.destructive ? theme.danger : theme.text,
                      fontFamily: Fonts.rounded,
                    },
                  ]}>
                  {action.label}
                </Text>
              </Pressable>
            ))}
          </Pressable>
        </Animated.View>
      </Pressable>
      </Animated.View>
    </Modal>
  );
}

const styles = StyleSheet.create({
  backdrop: {
    flex: 1,
    backgroundColor: 'rgba(15, 23, 42, 0.28)',
  },
  anchor: {
    position: 'absolute',
    right: 10,
    minWidth: 200,
  },
  sheet: {
    borderRadius: 12,
    borderWidth: StyleSheet.hairlineWidth,
    overflow: 'hidden',
    shadowColor: '#000',
    shadowOpacity: 0.18,
    shadowRadius: 12,
    shadowOffset: { width: 0, height: 6 },
    elevation: 8,
  },
  row: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: Spacing.two,
    paddingHorizontal: Spacing.three,
    paddingVertical: 14,
    minHeight: 48,
  },
  icon: {
    width: 36,
    textAlign: 'center',
    fontSize: 17,
    fontWeight: '700',
  },
  label: {
    flex: 1,
    fontSize: 16,
    fontWeight: '600',
  },
});
