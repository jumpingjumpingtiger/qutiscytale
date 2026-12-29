import type { ReactNode } from 'react';
import { StyleSheet, Text, View } from 'react-native';

import { InteractionPressable as Pressable } from '@/components/interaction-pressable';
import { ChevronRightIcon } from '@/components/qr-icons';
import { GroupNameAvatar } from '@/components/group-name-avatar';
import { IdentityAvatar } from '@/components/identity-avatar';
import { DEFAULT_AVATAR_ID } from '@/constants/avatars';
import { Spacing } from '@/constants/theme';
import { useTheme } from '@/hooks/use-theme';

type RecordKind = 'person' | 'group' | 'plaza';
type Presence = 'Online' | 'Offline' | 'Open' | 'You';

type Props = {
  kind: RecordKind;
  title: string;
  typeLabel: string;
  presence: Presence;
  onPress: () => void;
  accessibilityLabel?: string;
  trailing?: ReactNode;
  avatarId?: number;
};

export function PersonGroupRecordRow({
  kind,
  title,
  typeLabel,
  presence,
  onPress,
  accessibilityLabel,
  trailing,
  avatarId = DEFAULT_AVATAR_ID,
}: Props) {
  const theme = useTheme();
  const presenceColor = presence === 'Offline' ? theme.textSecondary : theme.tint;

  return (
    <Pressable
      accessibilityRole="button"
      accessibilityLabel={accessibilityLabel ?? `${title}, ${typeLabel}, ${presence}`}
      feedback="none"
      unstable_pressDelay={0}
      android_ripple={{ color: 'transparent' }}
      onPress={onPress}
      style={({ pressed }) => [
        styles.row,
        {
          backgroundColor: pressed ? theme.backgroundSelected : theme.backgroundRecord,
        },
      ]}>
      {kind === 'person' ? <IdentityAvatar avatarId={avatarId} size={42} /> : <GroupNameAvatar name={title} size={42} />}
      <View style={styles.main}>
        <Text selectable numberOfLines={2} style={[styles.title, { color: theme.text }]}>
          {title}
        </Text>
        <View style={styles.metaLine}>
          <Text style={[styles.type, { color: theme.textSecondary }]} numberOfLines={1}>
            {typeLabel}
          </Text>
          <Text style={[styles.separator, { color: theme.textSecondary }]}>·</Text>
          <View style={[styles.presenceDot, { backgroundColor: presenceColor }]} />
          <Text style={[styles.presence, { color: presenceColor }]}>{presence}</Text>
        </View>
      </View>
      {trailing ?? <ChevronRightIcon size={19} color={theme.textSecondary} />}
    </Pressable>
  );
}

const styles = StyleSheet.create({
  row: {
    minHeight: 72,
    marginHorizontal: Spacing.three,
    marginBottom: Spacing.one,
    paddingHorizontal: Spacing.three,
    paddingVertical: Spacing.two,
    borderRadius: 14,
    flexDirection: 'row',
    alignItems: 'center',
    gap: Spacing.three,
  },
  main: {
    flex: 1,
    minWidth: 0,
    gap: 3,
  },
  title: {
    fontSize: 16,
    lineHeight: 21,
    fontWeight: '600',
  },
  metaLine: {
    minHeight: 17,
    flexDirection: 'row',
    alignItems: 'center',
    gap: 6,
  },
  type: {
    flexShrink: 1,
    fontSize: 12,
    lineHeight: 16,
    fontWeight: '500',
  },
  separator: {
    fontSize: 12,
    lineHeight: 16,
  },
  presenceDot: {
    width: 7,
    height: 7,
    borderRadius: 4,
  },
  presence: {
    fontSize: 12,
    lineHeight: 16,
    fontWeight: '600',
  },
});
