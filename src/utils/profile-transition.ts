import { Platform } from 'react-native';
import { tryPresentNativeProfile } from '@/utils/native-chat-host';
import { router, type Href } from 'expo-router';
import type { ReactNode } from 'react';
import type { AvatarId } from '@/constants/avatars';

export type ScreenRect = { x: number; y: number; width: number; height: number };
export type AvatarOrigin = ScreenRect & { avatarId?: AvatarId; avatarContent?: (size: number) => ReactNode; resolveSource?: () => Promise<ScreenRect | null> };
export type AvatarTransition = AvatarOrigin;
export type ProfileSource = 'discover' | 'contacts' | 'groups' | 'chat';
const origins = new Map<string, AvatarTransition>();
const active = new Set<string>();
const releases = new Map<string, ReturnType<typeof setTimeout>>();
let lastOpen = 0;
let transitionSequence = 0;

function stageProfileTransition(origin?: AvatarOrigin): string | undefined {
  if (!origin) return undefined;
  const id = `profile-${Date.now()}-${++transitionSequence}`;
  origins.set(id, origin);
  releases.set(id, setTimeout(() => {
    origins.delete(id);
    releases.delete(id);
    active.delete(id);
  }, 5_000));
  return id;
}

export function profileRoutePath(kind: 'peer' | 'group', source: string = 'chat'): string {
  const screen = kind === 'peer' ? 'peer-profile' : 'group-profile';
  if (source === 'discover' || source === 'contacts' || source === 'groups') {
    return `/(tabs)/${source}/${screen}`;
  }
  return `/${screen}`;
}

export function openProfile(
  kind: 'peer' | 'group',
  id: string,
  origin?: AvatarOrigin,
  source: ProfileSource = 'chat'
) {
  if (!id || Date.now() - lastOpen < 350) return;
  lastOpen = Date.now();
  if (Platform.OS === 'android' && tryPresentNativeProfile(kind, id, source, origin ? {
    x: origin.x, y: origin.y, width: origin.width, height: origin.height, avatarId: origin.avatarId,
  } : undefined)) return;
  const transitionId = stageProfileTransition(origin);
  const pathname = profileRoutePath(kind, source);
  router.push({ pathname, params: { [kind === 'peer' ? 'identityId' : 'groupId']: id, source, ...(transitionId ? { transitionId } : {}) } } as Href);
}

export function openPlazaInfo(plazaId: string, name: string, origin?: AvatarOrigin) {
  if (!plazaId) return;
  const transitionId = stageProfileTransition(origin);
  router.push({ pathname: '/plaza-info', params: { plazaId, name, source: 'chat', ...(transitionId ? { transitionId } : {}) } } as Href);
}

export function openGroupMembers(groupId: string, source: ProfileSource = 'chat') {
  if (!groupId) return;
  if (Platform.OS === 'android' && tryPresentNativeProfile('group', groupId, source, undefined, 'members')) return;
  router.push({ pathname: '/group-members', params: { groupId } } as Href);
}

export function getProfileTransition(id?: string) { return id ? origins.get(id) : undefined; }
export function retainProfileTransition(id?: string) {
  if (!id) return;
  active.add(id);
  clearTimeout(releases.get(id));
  releases.delete(id);
}
export function releaseProfileTransition(id?: string) {
  if (!id) return;
  retainProfileTransition(id);
  releases.set(id, setTimeout(() => { origins.delete(id); releases.delete(id); active.delete(id); }, 0));
}
