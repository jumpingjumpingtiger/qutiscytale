import { router, type Href } from 'expo-router';
import { useState } from 'react';
import { NativeDetailHost } from '@/components/native-detail';
import { PlazaInfoContent } from '@/app/plaza-info.android';
import { PlazaThreadAndroidContent } from '@/app/plaza/[plazaId].android';

type PlazaInfoParams = { plazaId: string; name?: string; source: 'groups' | 'discover' };

export function usePlazaInfoDetail() {
  const [entry, setEntry] = useState<(PlazaInfoParams & { screen: 'info' | 'thread'; targetId?: string }) | null>(null);
  const open = (params: PlazaInfoParams) => setEntry({ ...params, screen: 'info' });
  const surface = entry && <NativeDetailHost binding={{
    close: () => setEntry(null),
    handoff: (to: Href | (() => void)) => {
      setEntry(null);
      if (typeof to === 'function') to();
      else router.push(to);
    },
    open: () => undefined,
    migrationScan: false,
  }}>
    {entry.screen === 'info'
      ? <PlazaInfoContent params={entry} onOpenThread={() => setEntry({ ...entry, screen: 'thread' })}
          onPlazaResult={(targetId) => setEntry({ ...entry, screen: 'thread', targetId })} />
      : <PlazaThreadAndroidContent plazaId={entry.plazaId} initialTargetId={entry.targetId} onClose={() => setEntry(null)} />}
  </NativeDetailHost>;
  return { open, surface };
}
