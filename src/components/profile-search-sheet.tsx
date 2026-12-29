import { useEffect, useState } from 'react';
import { Modal, Platform, Pressable, StyleSheet, Text, View, useWindowDimensions } from 'react-native';
import { router } from 'expo-router';
import { NativeProfileSearch, NativeProfileSheet } from 'chat-thread';
import { useApp } from '@/providers/app-provider';
import Animated, { Easing, runOnJS, useAnimatedStyle, useReducedMotion, useSharedValue, withTiming } from 'react-native-reanimated';

import { CloseIcon } from '@/components/qr-icons';
import { ProfileSearchPanel, navigateToResult, type ProfileSearchResult, type ProfileSearchScope } from '@/app/profile-search';
import { Spacing } from '@/constants/theme';
import { profileSheetLayout } from '@/constants/profile-sheet-layout';
import { useBottomSafePadding } from '@/hooks/use-bottom-safe-padding';
import { useTheme } from '@/hooks/use-theme';
import { createConversationId } from '@/utils/ids';
import { openGroupChatNative, openP2pChatNative } from '@/utils/chat-open';
import { openProfile } from '@/utils/profile-transition';

export function ProfileSearchSheet({ visible, scope, targetId, title, onClose, onPlazaResult }: {
  visible: boolean;
  scope: ProfileSearchScope;
  targetId: string;
  title: string;
  onClose: () => void;
  onPlazaResult?: (messageId: string) => void;
}) {
  if (Platform.OS === 'android') {
    return <AndroidProfileSearchSheet visible={visible} scope={scope} targetId={targetId} title={title} onClose={onClose} onPlazaResult={onPlazaResult} />;
  }
  return <NonAndroidProfileSearchSheet visible={visible} scope={scope} targetId={targetId} title={title} onClose={onClose} />;
}

function AndroidProfileSearchSheet({ visible, scope, targetId, title, onClose, onPlazaResult }: {
  visible: boolean;
  scope: ProfileSearchScope;
  targetId: string;
  title: string;
  onClose: () => void;
  onPlazaResult?: (messageId: string) => void;
}) {
  const theme = useTheme();
  const { activeIdentity } = useApp();
  if (scope === 'plaza') return <NativeProfileSheet style={{ width: 0, height: 0 }}
    model={JSON.stringify({ visible, mode: 'plaza-search', scope: `${activeIdentity?.identityId ?? ''}:${targetId}:search`, ownerId: activeIdentity?.identityId ?? '', plazaId: targetId, palette: theme, title: `Search · ${title}` })}
    onAction={({ nativeEvent }) => {
      onClose();
      if (nativeEvent.action !== 'result' || !nativeEvent.key) return;
      if (onPlazaResult) onPlazaResult(nativeEvent.key);
      else router.push({ pathname: '/plaza/[plazaId]', params: { plazaId: targetId, targetId: nativeEvent.key } });
    }} />;
  return <NativeProfileSearch style={{ width: 0, height: 0 }}
    model={JSON.stringify({ visible, scope, scopeKey: `${activeIdentity?.identityId ?? ''}:${targetId}:profile-search`, ownerId: activeIdentity?.identityId ?? '', targetId, title, palette: theme })}
    onAction={({ nativeEvent }) => {
      if (nativeEvent.action === 'close') { onClose(); return; }
      if (nativeEvent.action !== 'select' || !nativeEvent.id) return;
      onClose();
      if (nativeEvent.kind === 'member') {
        openProfile('peer', nativeEvent.id, undefined, 'chat');
      } else if (nativeEvent.kind === 'group') {
        openProfile('group', nativeEvent.id, undefined, 'contacts');
      } else if (scope === 'group') {
        openGroupChatNative(targetId, { title, from: 'chat-search' });
      } else if (activeIdentity?.identityId) {
        void createConversationId(activeIdentity.identityId, targetId).then((conversationId) =>
          openP2pChatNative(conversationId, { title, from: 'chat-search' }));
      }
    }} />;
}

function NonAndroidProfileSearchSheet({ visible, scope, targetId, title, onClose }: {
  visible: boolean;
  scope: ProfileSearchScope;
  targetId: string;
  title: string;
  onClose: () => void;
}) {
  const theme = useTheme();
  const bottomPadding = useBottomSafePadding(Spacing.two);
  const { height } = useWindowDimensions();
  const reducedMotion = useReducedMotion();
  const [mounted, setMounted] = useState(visible);
  const progress = useSharedValue(0);

  useEffect(() => {
    progress.value = withTiming(visible ? 1 : 0, {
      duration: reducedMotion ? 0 : visible ? 260 : 190,
      easing: Easing.out(Easing.cubic),
    }, (finished) => { if (finished && !visible) runOnJS(setMounted)(false); });
  }, [visible, progress, reducedMotion]);

  const sheetStyle = useAnimatedStyle(() => ({ transform: [{ translateY: (1 - progress.value) * Math.min(height, 820) }] }));
  const backdropStyle = useAnimatedStyle(() => ({ opacity: progress.value * 0.42 }));

  function selectResult(result: ProfileSearchResult) {
    onClose();
    setTimeout(() => navigateToResult(result, scope, targetId, title), 205);
  }

  if (!mounted && !visible) return null;

  // Preserve the profile's status-bar inset throughout the sheet animation;
  // Android otherwise switches Modal window insets as it dismisses.
  return <Modal visible={mounted || visible} transparent animationType="none" statusBarTranslucent={false} onRequestClose={onClose}>
    <View style={styles.modalRoot}>
      <Animated.View pointerEvents="none" style={[styles.backdrop, backdropStyle]} />
      <Pressable accessibilityRole="button" accessibilityLabel="Close search panel" onPress={onClose} style={StyleSheet.absoluteFill} />
      <Animated.View style={[styles.sheet, { backgroundColor: theme.background, paddingBottom: bottomPadding }, sheetStyle]}>
        <View style={styles.grabber} />
        <View style={styles.header}>
          <View style={styles.headingBlock}>
            <Text style={[styles.heading, { color: theme.text }]}>Search</Text>
            <Text numberOfLines={1} style={[styles.subtitle, { color: theme.textSecondary }]}>{title}</Text>
          </View>
          <Pressable accessibilityRole="button" accessibilityLabel="Close" onPress={onClose} style={[styles.close, { backgroundColor: theme.backgroundElement }]}>
            <CloseIcon size={18} color={theme.textSecondary} />
          </Pressable>
        </View>
        <ProfileSearchPanel scope={scope} targetId={targetId} title={title} onSelectResult={selectResult} />
      </Animated.View>
    </View>
  </Modal>;
}

const styles = StyleSheet.create({
  modalRoot: { flex: 1, justifyContent: 'flex-end' },
  backdrop: { position: 'absolute', top: 0, right: 0, bottom: 0, left: 0, backgroundColor: '#000' },
  sheet: { ...profileSheetLayout, borderTopLeftRadius: 24, borderTopRightRadius: 24, overflow: 'hidden', paddingTop: 10 },
  grabber: { alignSelf: 'center', width: 38, height: 4, borderRadius: 3, backgroundColor: '#8A929C', opacity: 0.48, marginBottom: 10 },
  header: { flexDirection: 'row', alignItems: 'center', paddingHorizontal: Spacing.four, paddingBottom: Spacing.two, gap: Spacing.two },
  headingBlock: { flex: 1, gap: 3 }, heading: { fontSize: 20, fontWeight: '700' }, subtitle: { fontSize: 13 },
  close: { width: 36, height: 36, borderRadius: 18, alignItems: 'center', justifyContent: 'center' },
});
