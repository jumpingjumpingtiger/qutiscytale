import { useCallback, useRef } from 'react';
import type { ReactNode } from 'react';
import { View } from 'react-native';
import type { AvatarId } from '@/constants/avatars';
import type { AvatarOrigin, ScreenRect } from '@/utils/profile-transition';

export function useAvatarOrigin(avatarId: AvatarId | undefined, onPress?: (origin?: AvatarOrigin) => void, avatarContent?: (size: number) => ReactNode) {
  const ref = useRef<View>(null);
  const press = useCallback(() => {
    const resolveSource = () => new Promise<ScreenRect | null>((resolve) => {
      if (!ref.current) { resolve(null); return; }
      const timer = setTimeout(() => resolve(null), 100);
      ref.current.measureInWindow((x, y, width, height) => {
        clearTimeout(timer);
        resolve(width > 0 && height > 0 ? { x, y, width, height } : null);
      });
    });
    void resolveSource().then((rect) => onPress?.(rect ? { ...rect, avatarId, avatarContent, resolveSource } : undefined));
  }, [avatarId, avatarContent, onPress]);
  return { ref, press };
}
