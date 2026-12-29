import { useState } from 'react';
import {
  Image,
  StyleSheet,
  Text,
  View,
  type StyleProp,
  type ViewStyle,
} from 'react-native';
import { InteractionPressable as Pressable } from '@/components/interaction-pressable';

import {
  AVATAR_IDS,
  AVATAR_PACK,
  avatarPack,
  avatarSource,
  normalizeAvatarId,
  type AvatarId,
} from '@/constants/avatars';
import { Fonts } from '@/constants/theme';
import { useTheme } from '@/hooks/use-theme';
import type { AvatarOrigin } from '@/utils/profile-transition';
import { useAvatarOrigin } from '@/hooks/use-avatar-origin';

/** Match the native avatar renderer's light/dark ink selection. */
function avatarInk(background: string, text: string, tint: string): string {
  const rgb = Number.parseInt(background.slice(1), 16);
  const luminance = (((rgb >> 16) & 255) * 299 + ((rgb >> 8) & 255) * 587 + (rgb & 255) * 114) / 1000;
  return luminance < 110 ? tint : text;
}

export function IdentityAvatar({
  avatarId,
  size = 40,
  style,
  onPress,
}: {
  avatarId?: AvatarId | number | null;
  size?: number;
  style?: StyleProp<ViewStyle>;
  onPress?: (origin?: AvatarOrigin) => void;
}) {
  const theme = useTheme();
  const id = normalizeAvatarId(avatarId);
  const { ref: view, press } = useAvatarOrigin(id, onPress);
  const pack = avatarPack(id);
  const inner = (
    <View
      ref={view}
      collapsable={false}
      accessibilityLabel={onPress ? undefined : pack.name}
      style={[
        styles.wrap,
        {
          width: size,
          height: size,
          borderRadius: size / 2,
          borderColor: theme.border,
          backgroundColor: theme.backgroundSelected,
        },
        style,
      ]}>
      <Image
        source={avatarSource(id)}
        resizeMode="cover"
        tintColor={avatarInk(theme.background, theme.text, theme.tint)}
        style={{ width: size, height: size }}
      />
    </View>
  );
  if (!onPress) return inner;
  return (
    <Pressable
      accessibilityRole="button"
      accessibilityLabel={`${pack.name}. ${pack.meaning}`}
      onPress={press}
      hitSlop={6}>
      {inner}
    </Pressable>
  );
}

/** Compact picker for create-identity flows (1 / 2 / 3). Tap a picture to reveal its meaning. */
export function AvatarPicker({
  value,
  onChange,
}: {
  value: AvatarId;
  onChange: (id: AvatarId) => void;
}) {
  const theme = useTheme();
  const [shownId, setShownId] = useState<AvatarId | null>(null);
  const shown = shownId != null ? AVATAR_PACK[shownId] : null;

  return (
    <View>
      <View style={styles.pickerRow}>
        {AVATAR_IDS.map((id) => {
          const selected = id === value;
          const pack = AVATAR_PACK[id];
          return (
            <Pressable
              key={id}
              accessibilityRole="button"
              accessibilityLabel={`${pack.name}. ${pack.meaning}`}
              accessibilityHint="Shows this avatar's meaning"
              accessibilityState={{ selected }}
              onPress={() => {
                onChange(id);
                setShownId(id);
              }}
              style={[
                styles.pickerItem,
                {
                  borderColor: selected ? theme.tint : theme.border,
                  backgroundColor: selected ? theme.tintMuted : theme.background,
                },
              ]}>
              <IdentityAvatar avatarId={id} size={56} />
            </Pressable>
          );
        })}
      </View>
      <View style={styles.intro} accessibilityLiveRegion="polite">
        {shown ? (
          <>
            <Text style={[styles.introName, { color: theme.text, fontFamily: Fonts.rounded }]}>
              {shown.name}
            </Text>
            <Text style={[styles.introMeaning, { color: theme.textSecondary }]}>{shown.meaning}</Text>
          </>
        ) : (
          <Text style={[styles.introHint, { color: theme.textSecondary }]}>
            Tap a picture to see its meaning
          </Text>
        )}
      </View>
    </View>
  );
}

const styles = StyleSheet.create({
  wrap: {
    overflow: 'hidden',
    borderWidth: StyleSheet.hairlineWidth,
    alignItems: 'center',
    justifyContent: 'center',
  },
  pickerRow: {
    flexDirection: 'row',
    gap: 12,
    marginBottom: 8,
  },
  pickerItem: {
    borderWidth: 2,
    borderRadius: 16,
    padding: 6,
  },
  intro: {
    minHeight: 44,
    marginBottom: 12,
    justifyContent: 'center',
  },
  introName: {
    fontSize: 14,
    fontWeight: '700',
  },
  introMeaning: {
    fontSize: 13,
    lineHeight: 18,
    marginTop: 2,
  },
  introHint: {
    fontSize: 13,
    lineHeight: 18,
  },
});
