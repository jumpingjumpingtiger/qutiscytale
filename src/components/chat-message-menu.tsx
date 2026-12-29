import type { ComponentType } from 'react';
import { useEffect, useRef, useState } from 'react';
import { Modal, StyleSheet, Text, View } from 'react-native';
import Animated from 'react-native-reanimated';
import type { useOverlayMotion } from '@/hooks/use-overlay-motion';
import { InteractionPressable as Pressable } from '@/components/interaction-pressable';
import { KeyboardController } from 'react-native-keyboard-controller';
import { useSafeAreaInsets } from 'react-native-safe-area-context';

import { Fonts } from '@/constants/theme';

export type ChatMenuAnchor = {
  x: number;
  y: number;
  width: number;
  height: number;
};

export type ChatMenuAction = {
  key: string;
  label: string;
  Icon: ComponentType<{ size?: number; color: string }>;
  onPress: () => void;
  destructive?: boolean;
};

const CELL_W = 62;
const CELL_H = 68;
const MENU_PAD = 8;
/** Diamond half-size used as hang past the card edge. */
const ARROW = 12;
const ARROW_HANG = 6;
/**
 * Space from the arrow *tip* to the bubble edge — about one `delivered`
 * status line (statusSlot is 18, type 11). Keep this small; a large visual
 * gap is almost always a window-vs-overlay coordinate mismatch, not this number.
 */
const TIP_GAP = 4;
const GAP = TIP_GAP + ARROW_HANG;
const MENU_BG = 'rgba(44, 44, 46, 0.78)';

function computeMenuLayout(params: {
  anchor: ChatMenuAnchor;
  actionCount: number;
  overlayW: number;
  overlayH: number;
  safeTop: number;
  safeBottom: number;
}): { left: number; top: number; menuWidth: number; menuHeight: number; arrowBelow: boolean; arrowLeft: number } {
  const { anchor, actionCount, overlayW, overlayH, safeTop, safeBottom } = params;
  const cols = Math.min(5, Math.max(2, actionCount));
  const rows = Math.ceil(actionCount / cols);
  const menuWidth = Math.min(overlayW - 24, cols * CELL_W + MENU_PAD * 2);
  const menuHeight = rows * CELL_H + MENU_PAD * 2;

  const bubbleCenterX = anchor.x + anchor.width / 2;
  let left = bubbleCenterX - menuWidth / 2;
  left = Math.max(12, Math.min(left, overlayW - menuWidth - 12));

  const aboveTop = anchor.y - menuHeight - GAP;
  const belowTop = anchor.y + anchor.height + GAP;
  const aboveFits = aboveTop >= safeTop;
  const belowFits = belowTop + menuHeight <= overlayH - safeBottom;

  let top: number;
  let arrowBelow: boolean;

  if (aboveFits) {
    top = aboveTop;
    arrowBelow = false;
  } else if (belowFits) {
    top = belowTop;
    arrowBelow = true;
  } else {
    const spaceAbove = anchor.y - safeTop;
    const spaceBelow = overlayH - safeBottom - (anchor.y + anchor.height);
    if (spaceAbove >= spaceBelow) {
      top = Math.max(safeTop, aboveTop);
      arrowBelow = false;
    } else {
      top = Math.min(belowTop, overlayH - menuHeight - safeBottom);
      arrowBelow = true;
    }
  }

  const arrowLeft = Math.max(
    16,
    Math.min(bubbleCenterX - left - ARROW / 2, menuWidth - 28)
  );

  return { left, top, menuWidth, menuHeight, arrowBelow, arrowLeft };
}

export function ChatMessageMenu({
  visible,
  anchor,
  actions,
  onClose,
  mode = 'modal',
  cardStyle,
  onAction,
}: {
  visible: boolean;
  anchor: ChatMenuAnchor | null;
  actions: ChatMenuAction[];
  onClose: () => void;
  /** `overlay` keeps the soft keyboard open; `modal` dims the full screen. */
  mode?: 'modal' | 'overlay';
  cardStyle?: ReturnType<typeof useOverlayMotion>['cardStyle'];
  onAction?: (action: () => void) => void;
}) {
  const insets = useSafeAreaInsets();
  const overlayRef = useRef<View>(null);
  const [backdropActive, setBackdropActive] = useState(false);
  const [overlayBox, setOverlayBox] = useState<{ x: number; y: number; w: number; h: number } | null>(
    null
  );
  const [previousVisible, setPreviousVisible] = useState(visible);
  if (previousVisible !== visible) {
    setPreviousVisible(visible);
    if (!visible) { setBackdropActive(false); setOverlayBox(null); }
  }

  useEffect(() => {
    if (!visible) return;
    const timer = setTimeout(() => setBackdropActive(true), 300);
    return () => clearTimeout(timer);
  }, [visible]);

  if (!visible || !anchor || actions.length === 0) return null;

  const keyboardInset = mode === 'overlay' ? Math.max(KeyboardController.state().height, 0) : 0;

  const localAnchor =
    overlayBox != null
      ? {
          x: anchor.x - overlayBox.x,
          y: anchor.y - overlayBox.y,
          width: anchor.width,
          height: anchor.height,
        }
      : null;

  const layout =
    localAnchor && overlayBox
      ? computeMenuLayout({
          anchor: localAnchor,
          actionCount: actions.length,
          overlayW: overlayBox.w,
          overlayH: overlayBox.h,
          safeTop: insets.top + 8,
          safeBottom: insets.bottom + 12 + keyboardInset,
        })
      : null;

  const menuBody = (
    <Pressable
      ref={overlayRef}
      style={[styles.backdrop, mode === 'overlay' && styles.backdropOverlay]}
      onLayout={() => {
        overlayRef.current?.measure((_x, _y, w, h, pageX, pageY) => {
          if (w <= 0 || h <= 0) return;
          setOverlayBox((prev) => {
            if (
              prev &&
              prev.x === pageX &&
              prev.y === pageY &&
              prev.w === w &&
              prev.h === h
            ) {
              return prev;
            }
            return { x: pageX, y: pageY, w, h };
          });
        });
      }}
      onPress={() => {
        if (backdropActive) onClose();
      }}>
      {layout ? (
        <Animated.View
          style={[
            styles.menu,
            { left: layout.left, top: layout.top, width: layout.menuWidth, height: layout.menuHeight,
              transformOrigin: [layout.arrowLeft + ARROW / 2, layout.arrowBelow ? 0 : layout.menuHeight, 0] },
            cardStyle,
          ]}
          pointerEvents="box-none">
          <Pressable style={styles.menuInner} onPress={(e) => e.stopPropagation()}>
            <View style={styles.grid}>
              {actions.map((action) => (
                <Pressable
                  key={action.key}
                  accessibilityRole="button"
                  accessibilityLabel={action.label}
                  onPress={() => {
                    if (onAction) onAction(action.onPress);
                    else { action.onPress(); onClose(); }
                  }}
                  style={({ pressed }) => [styles.cell, { opacity: pressed ? 0.65 : 1 }]}>
                  <action.Icon size={22} color={action.destructive ? '#FCA5A5' : '#FFFFFF'} />
                  <Text
                    style={[
                      styles.label,
                      { color: action.destructive ? '#FCA5A5' : '#FFFFFF' },
                    ]}
                    numberOfLines={1}>
                    {action.label}
                  </Text>
                </Pressable>
              ))}
            </View>
          </Pressable>
          <View
            style={[
              styles.arrow,
              layout.arrowBelow ? styles.arrowTop : styles.arrowBottom,
              { left: layout.arrowLeft },
            ]}
          />
        </Animated.View>
      ) : null}
    </Pressable>
  );

  if (mode === 'overlay') {
    return menuBody;
  }

  return (
    <Modal visible transparent animationType="fade" onRequestClose={onClose}>
      {menuBody}
    </Modal>
  );
}

const styles = StyleSheet.create({
  backdrop: {
    flex: 1,
    backgroundColor: 'rgba(0,0,0,0.28)',
  },
  backdropOverlay: {
    backgroundColor: 'rgba(0,0,0,0.18)',
  },
  menu: {
    position: 'absolute',
  },
  menuInner: {
    flex: 1,
    backgroundColor: MENU_BG,
    borderRadius: 12,
    padding: MENU_PAD,
    shadowColor: '#000',
    shadowOpacity: 0.22,
    shadowRadius: 12,
    shadowOffset: { width: 0, height: 4 },
    elevation: 8,
  },
  grid: {
    flexDirection: 'row',
    flexWrap: 'wrap',
    justifyContent: 'flex-start',
  },
  cell: {
    width: CELL_W,
    height: CELL_H,
    alignItems: 'center',
    justifyContent: 'center',
    gap: 6,
    paddingHorizontal: 2,
  },
  label: {
    fontSize: 11,
    fontWeight: '500',
    fontFamily: Fonts.rounded,
    textAlign: 'center',
  },
  arrow: {
    position: 'absolute',
    width: ARROW,
    height: ARROW,
    backgroundColor: MENU_BG,
    transform: [{ rotate: '45deg' }],
  },
  arrowBottom: {
    bottom: -ARROW_HANG,
  },
  arrowTop: {
    top: -ARROW_HANG,
  },
});
