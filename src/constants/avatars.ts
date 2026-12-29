import type { ImageSourcePropType } from 'react-native';

/** Reserved local avatar pack — ids 1..3; default is 1. */
export const AVATAR_IDS = [1, 2, 3] as const;
export type AvatarId = (typeof AVATAR_IDS)[number];
export const DEFAULT_AVATAR_ID: AvatarId = 1;
/** Fixed group avatar (cat) — not user-editable. */
export const GROUP_AVATAR_ID: AvatarId = 3;

export type AvatarPackItem = {
  name: string;
  /** Short English reading of the avatar's meaning. */
  meaning: string;
};

/** 1 golden hamster · 2 pudding · 3 cat */
export const AVATAR_PACK: Record<AvatarId, AvatarPackItem> = {
  1: {
    name: 'Golden hamster',
    meaning: 'Healing — a gentle comfort.',
  },
  2: {
    name: 'Pudding',
    meaning: 'Small joys — small but certain happiness.',
  },
  3: {
    name: 'Cat',
    meaning: 'Companionship — quietly beside you.',
  },
};

const AVATAR_SOURCES: Record<AvatarId, ImageSourcePropType> = {
  1: require('../../assets/avatars/avatar-1.png'),
  2: require('../../assets/avatars/avatar-2.png'),
  3: require('../../assets/avatars/avatar-3.png'),
};

export function normalizeAvatarId(value: unknown): AvatarId {
  const n = typeof value === 'number' ? value : Number(value);
  if (n === 2 || n === 3) return n;
  return DEFAULT_AVATAR_ID;
}

export function avatarSource(id: AvatarId | number | null | undefined): ImageSourcePropType {
  return AVATAR_SOURCES[normalizeAvatarId(id)];
}

export function avatarPack(id: AvatarId | number | null | undefined): AvatarPackItem {
  return AVATAR_PACK[normalizeAvatarId(id)];
}
