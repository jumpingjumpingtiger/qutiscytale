import type { ReactNode } from 'react';
import { memo, useCallback, useEffect, useRef, useState } from 'react';
import {
  Keyboard,
  Platform,
  StyleSheet,
  Text,
  TextInput,
  View,
  type TextInput as TextInputType,
} from 'react-native';
import { InteractionPressable as Pressable } from '@/components/interaction-pressable';
import Animated from 'react-native-reanimated';
import { KeyboardController } from 'react-native-keyboard-controller';

import { ChatQuotePreview } from '@/components/chat-quote-preview';
import { ChatType, Spacing } from '@/constants/theme';
import { useKeyboardBottomSpacer } from '@/hooks/use-keyboard-bottom-spacer';
import { useTheme } from '@/hooks/use-theme';
import type { ChatReplyRef } from '@/types/models';
import {
  pickChatDocumentAsset,
  type PickedChatDocument,
} from '@/services/chat-files';
import { registerChatComposerFocus } from '@/utils/chat-ime';
import { diag } from '@/utils/diag';

/** Leave the IME before / after DocumentPicker (matches mainstream chat apps). */
function dismissIme(): void {
  Keyboard.dismiss();
  try {
    KeyboardController.dismiss();
  } catch {
    // optional API
  }
}

type Props = {
  /**
   * External value — seed draft on open, clear after send, restore on send
   * failure. The composer owns the live draft; parents must NOT echo every
   * keystroke back through this prop (that re-rendered the whole chat body
   * per key).
   */
  value: string;
  /** Live draft (per keystroke) — for persistence only; do not setState on it. */
  onChangeText: (text: string) => void;
  /** Receives the trimmed body; should kick optimistic UI and return without awaiting network. */
  onSend: (text: string) => void | Promise<void>;
  placeholder?: string;
  busy?: boolean;
  sendBlocked?: boolean;
  /** Called after the picker returns; composer resets to the bottom (IME dismissed). */
  onAttach?: (asset: PickedChatDocument) => void | Promise<void>;
  /** Replace the default single-file picker with an app-specific attachment menu. */
  onAttachPress?: () => void;
  attachDisabled?: boolean;
  leftAccessory?: ReactNode;
  replyTo?: ChatReplyRef | null;
  onClearReply?: () => void;
  onFocus?: () => void;
  /** 'none' inside the chat shell (shell lifts the sheet); 'spacer' elsewhere. */
  keyboardLift?: 'spacer' | 'none';
};

/** Single-line composer height — locked until a real wrap/newline (agent.35 #2). */
const INPUT_MIN_H = 40;
const INPUT_MAX_H = 120;
/** Android contentSize overshoot on first key — ignore until clearly multi-line. */
const INPUT_SINGLE_LINE_SLACK = 28;

/** Only mounted for keyboardLift === 'spacer' — keeps the keyboard handler out of the chat visit. */
function ComposerKeyboardSpacer() {
  const { spacerStyle } = useKeyboardBottomSpacer();
  return <Animated.View style={spacerStyle} />;
}

/** Bottom input bar — keyboard stays open on send; quote does not toggle IME. */
export const ChatComposerBar = memo(function ChatComposerBar({
  value,
  onChangeText,
  onSend,
  placeholder = 'Message',
  busy = false,
  sendBlocked = false,
  onAttach,
  onAttachPress,
  attachDisabled = false,
  leftAccessory,
  replyTo,
  onClearReply,
  onFocus,
  keyboardLift = 'none',
}: Props) {
  const theme = useTheme();
  const inputRef = useRef<TextInputType>(null);
  const sendingRef = useRef(false);
  /** Local draft so Send turns green on the same frame as IME commit. */
  const [draft, setDraft] = useState(value);
  /** Latest draft for stable callbacks (written on every draft change, never read in render). */
  const draftRef = useRef(value);
  const [inputScrollEnabled, setInputScrollEnabled] = useState(false);
  /** Locked height — Android multiline jumps on first key when contentSize/lineHeight reflow. */
  const [inputHeight, setInputHeight] = useState(INPUT_MIN_H);
  const canSend = draft.trim().length > 0 && !busy && !sendBlocked;

  // External set only (seed / clear / restore) — never per keystroke. Derived
  // during render (React "adjust state on prop change" pattern), no effect.
  const [seenValue, setSeenValue] = useState(value);
  if (value !== seenValue) {
    setSeenValue(value);
    setDraft(value);
    if (value.length === 0) {
      setInputHeight(INPUT_MIN_H);
      setInputScrollEnabled(false);
    }
  }

  useEffect(() => {
    draftRef.current = draft;
  }, [draft]);

  const keepComposerFocused = useCallback(() => {
    inputRef.current?.focus();
    requestAnimationFrame(() => {
      inputRef.current?.focus();
    });
  }, []);

  useEffect(() => {
    registerChatComposerFocus(keepComposerFocused);
    return () => registerChatComposerFocus(null);
  }, [keepComposerFocused]);

  const handleChangeText = useCallback(
    (next: string) => {
      draftRef.current = next;
      setDraft(next);
      onChangeText(next);
    },
    [onChangeText]
  );

  async function submit() {
    if (sendingRef.current) return;
    const trimmed = draftRef.current.trim();
    if (!trimmed || busy || sendBlocked) return;
    sendingRef.current = true;
    diag('composer', 'submit', { len: trimmed.length });
    // Clear locally first — Send goes gray, input empties this frame.
    draftRef.current = '';
    setDraft('');
    setInputHeight(INPUT_MIN_H);
    setInputScrollEnabled(false);
    onChangeText('');
    keepComposerFocused();
    try {
      // Parent should only await optimistic paint path, not network fan-out.
      await Promise.resolve(onSend(trimmed));
    } catch (e) {
      diag('composer', 'submit-error', {
        err: e instanceof Error ? e.message : String(e),
      });
      draftRef.current = trimmed;
      setDraft(trimmed);
      onChangeText(trimmed);
      throw e;
    } finally {
      sendingRef.current = false;
      keepComposerFocused();
    }
  }

  async function attach() {
    if (!onAttach || attachDisabled || busy || sendBlocked) return;
    diag('composer', 'attach-start', { imeWasOpen: KeyboardController.isVisible() });
    inputRef.current?.blur();
    dismissIme();
    try {
      const asset = await pickChatDocumentAsset();
      dismissIme();
      if (!asset) return;
      void Promise.resolve(onAttach(asset)).catch((e) => {
        diag('composer', 'attach-error', {
          err: e instanceof Error ? e.message : String(e),
        });
      });
    } finally {
      dismissIme();
    }
  }

  const onContentSizeChange = useCallback(
    (e: { nativeEvent: { contentSize: { height: number } } }) => {
      const contentHeight = e.nativeEvent.contentSize.height;
      const text = draftRef.current;
      const hasNewline = text.includes('\n');

      // Android: never grow the composer shell until Enter — scroll inside fixed height.
      if (Platform.OS === 'android' && !hasNewline) {
        const needsScroll =
          contentHeight > INPUT_MIN_H + 4 || text.length > 48;
        setInputScrollEnabled(needsScroll);
        setInputHeight((prev) => (prev === INPUT_MIN_H ? prev : INPUT_MIN_H));
        return;
      }

      // Stay at min height until a real wrap/newline — Mi11 first-key overshoot.
      if (!hasNewline && contentHeight <= INPUT_MIN_H + INPUT_SINGLE_LINE_SLACK) {
        setInputScrollEnabled(false);
        setInputHeight((prev) => (prev === INPUT_MIN_H ? prev : INPUT_MIN_H));
        return;
      }

      const nextH = Math.min(
        INPUT_MAX_H,
        Math.max(INPUT_MIN_H, Math.ceil(contentHeight))
      );
      const scrollOn = nextH >= INPUT_MAX_H - 2;
      setInputHeight((prev) => (prev === nextH ? prev : nextH));
      setInputScrollEnabled((prev) => (prev === scrollOn ? prev : scrollOn));
    },
    []
  );

  return (
    <View style={styles.wrap}>
      <View
        style={[
          styles.inputShell,
          {
            backgroundColor: theme.backgroundElement,
            opacity: sendBlocked ? 0.55 : 1,
          },
        ]}>
        {replyTo ? (
          <View style={[styles.replyInset, { backgroundColor: theme.backgroundSelected }]}>
            <View style={styles.replyPreview}>
              <ChatQuotePreview replyTo={replyTo} inComposer fullWidth />
            </View>
            <Pressable
              accessibilityRole="button"
              accessibilityLabel="Cancel reply"
              onPress={onClearReply}
              hitSlop={8}
              style={({ pressed }) => [styles.replyClear, { opacity: pressed ? 0.6 : 1 }]}>
              <Text style={[styles.replyClearLabel, { color: theme.textSecondary }]}>×</Text>
            </Pressable>
          </View>
        ) : null}
        <View style={styles.row}>
          {leftAccessory}
          <View style={styles.inputWrap}>
            <Text
              pointerEvents="none"
              numberOfLines={1}
              style={[
                styles.placeholder,
                { color: theme.textSecondary, opacity: draft.length === 0 ? 1 : 0 },
              ]}>
              {placeholder}
            </Text>
            <TextInput
              ref={inputRef}
              value={draft}
              onChangeText={handleChangeText}
              placeholder=""
              editable={!sendBlocked}
              multiline
              maxLength={4000}
              scrollEnabled={inputScrollEnabled}
              spellCheck={false}
              autoCorrect={false}
              autoComplete="off"
              underlineColorAndroid="transparent"
              onContentSizeChange={onContentSizeChange}
              textAlignVertical="top"
              returnKeyType="send"
              enterKeyHint="send"
              blurOnSubmit={false}
              submitBehavior="submit"
              enablesReturnKeyAutomatically
              onFocus={onFocus}
              onSubmitEditing={() => {
                void submit();
              }}
              style={[
                styles.input,
                { color: theme.text, height: inputHeight, fontSize: ChatType.composer },
                Platform.OS === 'android' ? styles.inputAndroid : null,
              ]}
            />
          </View>
          {onAttach ? (
            <Pressable
              focusable={false}
              accessibilityRole="button"
              accessibilityLabel="Attach"
              disabled={attachDisabled || busy || sendBlocked}
              onPress={() => {
                if (onAttachPress) {
                  inputRef.current?.blur();
                  dismissIme();
                  onAttachPress();
                } else {
                  void attach();
                }
              }}
              style={({ pressed }) => [
                styles.plus,
                {
                  opacity: attachDisabled || busy || sendBlocked ? 0.4 : pressed ? 0.85 : 1,
                },
              ]}>
              <Text style={[styles.plusLabel, { color: theme.tint }]}>+</Text>
            </Pressable>
          ) : null}
          <Pressable
            focusable={false}
            accessibilityRole="button"
            accessibilityLabel="Send"
            disabled={!canSend}
            onPress={() => {
              keepComposerFocused();
              void submit();
            }}
            style={({ pressed }) => [
              styles.send,
              {
                backgroundColor: canSend ? theme.tint : theme.backgroundSelected,
                opacity: pressed && canSend ? 0.85 : 1,
              },
            ]}>
            <Text style={[styles.sendLabel, { color: canSend ? theme.textOnAccent : theme.textSecondary }]}>
              Send
            </Text>
          </Pressable>
        </View>
      </View>
      {keyboardLift === 'spacer' ? <ComposerKeyboardSpacer /> : null}
    </View>
  );
});

const styles = StyleSheet.create({
  wrap: {
    borderTopWidth: 0,
    backgroundColor: 'transparent',
  },
  inputShell: {
    borderWidth: 0,
    borderRadius: 22,
    marginHorizontal: Spacing.two,
    marginTop: Spacing.one,
    marginBottom: Spacing.one,
    overflow: 'hidden',
    minHeight: 40,
  },
  row: {
    flexDirection: 'row',
    alignItems: 'flex-end',
    paddingLeft: Spacing.two,
    paddingRight: Spacing.one,
    paddingTop: Spacing.one,
    gap: Spacing.one,
  },
  inputWrap: {
    flex: 1,
    position: 'relative',
    minHeight: INPUT_MIN_H,
  },
  placeholder: {
    position: 'absolute',
    left: 6,
    right: 6,
    top: 10,
    fontSize: ChatType.composer,
    lineHeight: ChatType.bodyLineHeight,
    zIndex: 1,
  },
  replyInset: {
    flexDirection: 'row',
    alignItems: 'flex-start',
    gap: 4,
    marginHorizontal: Spacing.two,
    marginTop: Spacing.one,
    paddingHorizontal: 10,
    paddingVertical: 8,
    borderRadius: 10,
  },
  replyPreview: {
    flex: 1,
    minWidth: 0,
  },
  replyClear: {
    width: 24,
    height: 24,
    alignItems: 'center',
    justifyContent: 'center',
  },
  replyClearLabel: {
    fontSize: 20,
    fontWeight: '400',
    marginTop: -2,
  },
  input: {
    flex: 1,
    paddingHorizontal: 6,
    paddingTop: 10,
    paddingBottom: 10,
    fontSize: ChatType.composer,
    lineHeight: ChatType.bodyLineHeight,
  },
  inputAndroid: {
    includeFontPadding: false,
    textAlignVertical: 'top',
  },
  plus: {
    minWidth: 36,
    minHeight: 36,
    alignItems: 'center',
    justifyContent: 'center',
    marginBottom: 2,
  },
  plusLabel: {
    fontSize: 26,
    fontWeight: '400',
    marginTop: -2,
  },
  send: {
    minHeight: 36,
    minWidth: 52,
    borderRadius: 14,
    paddingHorizontal: 12,
    alignItems: 'center',
    justifyContent: 'center',
    marginBottom: 2,
  },
  sendLabel: {
    fontSize: 15,
    fontWeight: '700',
  },
});
