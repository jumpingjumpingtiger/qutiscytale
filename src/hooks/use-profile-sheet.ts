import { useCallback, useEffect, useRef, useState } from 'react';

export type ProfileSheetKind = 'search' | 'share';

// Both sheet components animate their Modal window out for 190 ms. Keep a
// short handoff gap so a second Modal cannot appear over the closing one.
const SHEET_HANDOFF_MS = 220;

export function useProfileSheet() {
  const [active, setActive] = useState<ProfileSheetKind | null>(null);
  const reopenAt = useRef(0);
  const pendingOpen = useRef<ReturnType<typeof setTimeout> | null>(null);

  const open = useCallback((kind: ProfileSheetKind) => {
    if (pendingOpen.current) clearTimeout(pendingOpen.current);
    const delay = Math.max(0, reopenAt.current - Date.now());
    if (delay === 0) {
      setActive(kind);
      return;
    }
    pendingOpen.current = setTimeout(() => {
      pendingOpen.current = null;
      setActive(kind);
    }, delay);
  }, []);

  const close = useCallback(() => {
    if (pendingOpen.current) clearTimeout(pendingOpen.current);
    pendingOpen.current = null;
    reopenAt.current = Date.now() + SHEET_HANDOFF_MS;
    setActive(null);
  }, []);

  useEffect(() => () => {
    if (pendingOpen.current) clearTimeout(pendingOpen.current);
  }, []);

  return {
    searchVisible: active === 'search',
    shareVisible: active === 'share',
    openSearch: () => open('search'),
    openShare: () => open('share'),
    close,
  };
}
