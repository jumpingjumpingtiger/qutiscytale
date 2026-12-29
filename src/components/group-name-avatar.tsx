import { StyleSheet, Text, View } from 'react-native';
import { useTheme } from '@/hooks/use-theme';

/** A stable, type-agnostic group avatar derived from its display name. */
export function getGroupInitials(name: string) {
  const normalized = name.trim().replace(/^#+/, '').trim();
  return Array.from(normalized).filter((character) => !/\s/u.test(character)).slice(0, 2).join('').toLocaleUpperCase();
}

export function GroupNameAvatar({ name, size = 40 }: { name: string; size?: number }) {
  const theme = useTheme();
  const initials = getGroupInitials(name) || '群';
  return (
    <View
      accessible
      accessibilityLabel={`${name} group`}
      style={[
        styles.avatar,
        {
          width: size,
          height: size,
          borderRadius: size / 2,
          backgroundColor: theme.tintMuted,
          borderColor: theme.border,
        },
      ]}>
      <Text numberOfLines={1} adjustsFontSizeToFit style={[styles.initials, { color: theme.tint, fontSize: size * 0.36 }]}>
        {initials}
      </Text>
    </View>
  );
}

const styles = StyleSheet.create({
  avatar: {
    alignItems: 'center',
    justifyContent: 'center',
    borderWidth: StyleSheet.hairlineWidth,
  },
  initials: {
    fontWeight: '700',
    letterSpacing: 0.2,
  },
});
