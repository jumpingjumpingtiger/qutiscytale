import { memo, useRef } from 'react';
import { StyleSheet, Text, View } from 'react-native';
import { InteractionPressable as Pressable } from '@/components/interaction-pressable';

import { IdentityAvatar } from '@/components/identity-avatar';
import { ChevronLeftIcon } from '@/components/qr-icons';
import { DEFAULT_AVATAR_ID } from '@/constants/avatars';
import { Fonts } from '@/constants/theme';
import { useAvatarOrigin } from '@/hooks/use-avatar-origin';
import { GroupNameAvatar } from '@/components/group-name-avatar';
import type { AvatarOrigin, ScreenRect } from '@/utils/profile-transition';

/**
 * Thin stack header titles for chat routes. Group live counts / ⋯ menu are
 * owned by the thread screen (native ChatThread path). Pressable from the start
 * so the header does not change element type once the body mounts.
 */
export const GroupShellHeader = memo(function GroupShellHeader({
  name,
  memberCount,
  onlineCount,
  textColor,
  metaColor,
  onPress,
}: {
  name: string;
  memberCount: number;
  onlineCount: number;
  textColor: string;
  metaColor: string;
  onPress?: (origin?: AvatarOrigin) => void;
}) {
  const avatarContent = (size: number) => <GroupNameAvatar name={name} size={size} />;
  const { ref, press } = useAvatarOrigin(undefined, onPress, avatarContent);
  return (
    <Pressable
      accessibilityRole="button"
      accessibilityLabel={`${name} profile`}
      disabled={!onPress}
      onPress={press}
      style={styles.titleWrap}>
      <View ref={ref} collapsable={false}>{avatarContent(32)}</View>
      <View style={styles.titleTextCol}>
        <Text numberOfLines={1} style={[styles.title, { color: textColor, fontFamily: Fonts.rounded }]}>
          {name}
        </Text>
        <Text numberOfLines={1} style={[styles.titleMeta, { color: metaColor }]}>
          {memberCount > 0
            ? `total ${memberCount} · online ${onlineCount}`
            : 'Group chat'}
        </Text>
      </View>
    </Pressable>
  );
});

export const P2pShellHeader = memo(function P2pShellHeader({
  name,
  avatarId = DEFAULT_AVATAR_ID,
  textColor,
  onPress,
}: {
  name: string;
  avatarId?: number;
  textColor: string;
  onPress?: (origin?: AvatarOrigin) => void;
}) {
  const { ref, press } = useAvatarOrigin(avatarId as 1 | 2 | 3, onPress);
  return (
    <Pressable
      accessibilityRole="button"
      accessibilityLabel={`${name} profile`}
      disabled={!onPress}
      onPress={press}
      style={styles.titleWrap}>
      <View ref={ref} collapsable={false}><IdentityAvatar avatarId={avatarId} size={32} /></View>
      <Text numberOfLines={1} style={[styles.title, { color: textColor, fontFamily: Fonts.rounded }]}>
        {name}
      </Text>
    </Pressable>
  );
});

/** Header-right "⋯" for both personal and group chats. */
export const HeaderMenuButton = memo(function HeaderMenuButton({
  color,
  onPress,
}: {
  color: string;
  onPress: (anchor?: ScreenRect) => void;
}) {
  const ref = useRef<View>(null);
  return (
    <Pressable
      accessibilityRole="button"
      accessibilityLabel="Chat menu"
      ref={ref}
      onPress={() => ref.current?.measureInWindow((x, y, width, height) => onPress({ x, y, width, height }))}
      hitSlop={10}
      style={({ pressed }) => [styles.menuBtn, { opacity: pressed ? 0.6 : 1 }]}>
      <Text style={[styles.menuDots, { color }]}>⋯</Text>
    </Pressable>
  );
});

/** Android root-stack headers otherwise inherit an extra native top inset on MIUI. */
export const ChatShellHeaderBar = memo(function ChatShellHeaderBar({
  title,
  right,
  backgroundColor,
  textColor,
  onBack,
}: {
  title: React.ReactNode;
  right?: React.ReactNode;
  backgroundColor: string;
  textColor: string;
  onBack: () => void;
}) {
  return (
    <View style={[styles.headerBar, { backgroundColor }]}>
      <Pressable
        accessibilityRole="button"
        accessibilityLabel="Back"
        hitSlop={8}
        onPress={onBack}
        style={styles.backButton}>
        <ChevronLeftIcon size={28} color={textColor} />
      </Pressable>
      <View style={styles.headerTitle}>{title}</View>
      <View style={styles.headerRight}>{right}</View>
    </View>
  );
});

const styles = StyleSheet.create({
  headerBar: {
    height: 56,
    flexDirection: 'row',
    alignItems: 'center',
  },
  backButton: {
    width: 56,
    height: 56,
    alignItems: 'center',
    justifyContent: 'center',
  },
  headerTitle: {
    flex: 1,
    minWidth: 0,
    justifyContent: 'center',
  },
  headerRight: {
    width: 56,
    alignItems: 'center',
    justifyContent: 'center',
  },
  titleWrap: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 10,
    maxWidth: 260,
  },
  titleTextCol: {
    flexShrink: 1,
    minWidth: 0,
    // Reserve a stable count slot for `total 10000 · online 10000`; loading a
    // roster must not resize the title row while the Chat transition settles.
    width: 205,
  },
  title: {
    fontSize: 17,
    fontWeight: '700',
  },
  titleMeta: {
    fontSize: 11,
    fontWeight: '500',
    marginTop: 1,
    fontVariant: ['tabular-nums'],
  },
  menuBtn: {
    paddingHorizontal: 10,
    paddingVertical: 4,
    minWidth: 36,
    alignItems: 'center',
  },
  menuDots: {
    fontSize: 28,
    fontWeight: '700',
    lineHeight: 30,
  },
});
