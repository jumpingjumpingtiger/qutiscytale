import { selectNativeTab } from '@/utils/native-tab-navigation';
import { router, type Href } from 'expo-router';
import { useRef, useState } from 'react';
import { NativeDetailHost, type DetailChild, type DetailParams } from './native-detail';
import Scan from '@/features/me/scan-screen.android';
import { CreateGroupScreenCore } from '@/features/groups/create-group-screen.android';
import { PlazaThreadAndroidContent } from '@/app/plaza/[plazaId].android';
import { PlazaInfoContent } from '@/app/plaza-info.android';
import Files from '@/features/me/files-screen.android';
import MigrateImportScreenCore from '@/features/me/migrate-import-screen-core';
import { FileTicketQrContent } from '@/app/file-ticket-qr.android';

type Entry = { kind: 'scan'; returnToFiles?: { autoPull?: string } } | { kind: 'create-group' } |
  { kind: 'plaza' | 'plaza-info'; plazaId: string; name?: string; targetId?: string } |
  { kind: 'files'; autoPull?: string } | { kind: 'file-qr'; fileId: string; autoPull?: string } |
  { kind: 'migration'; scanToken: string };

/** Keep the caller mounted. Ignore an asynchronous scanner/create result if
 * the user has already dismissed that particular instance. */
export function useDirectoryDetail() {
  const [entry, setEntry] = useState<Entry | null>(null);
  const owner = useRef<Entry | null>(null);
  function open(kind: 'scan' | 'create-group') {
    if (owner.current) return;
    const next = { kind };
    owner.current = next;
    setEntry(next);
  }
  function finish(to?: Href | (() => void)) {
    if (!entry || owner.current !== entry) return;
    if (!to && entry.kind === 'file-qr') {
      const next: Entry = { kind: 'files', autoPull: entry.autoPull };
      owner.current = next;
      setEntry(next);
      return;
    }
    if (!to && entry.kind === 'scan' && entry.returnToFiles) {
      const next: Entry = { kind: 'files', ...entry.returnToFiles };
      owner.current = next;
      setEntry(next);
      return;
    }
    owner.current = null;
    setEntry(null);
    if (typeof to === 'function') to();
    else if (to === '/(tabs)/discover') selectNativeTab('discover');
    else if (to === '/(tabs)/me') selectNativeTab('me');
    else if (to) router.push(to);
  }
  function openChild(page: DetailChild, params?: DetailParams) {
    if (!entry || owner.current !== entry) return;
    if (entry.kind === 'files' && page === 'fileQr' && params?.fileId) {
      const next: Entry = { kind: 'file-qr', fileId: params.fileId, autoPull: entry.autoPull };
      owner.current = next;
      setEntry(next);
      return;
    }
    if (entry.kind === 'files' && page === 'scan') {
      const next: Entry = { kind: 'scan', returnToFiles: { autoPull: entry.autoPull } };
      owner.current = next;
      setEntry(next);
      return;
    }
    if (entry.kind === 'scan' && (page === 'fileList' || (page === 'importMigration' && params?.scanToken))) {
      const next: Entry = page === 'fileList'
        ? { kind: 'files', autoPull: params?.autoPull }
        : { kind: 'migration', scanToken: params!.scanToken! };
      owner.current = next;
      setEntry(next);
      return;
    }
    if ((entry.kind === 'scan' && page === 'plazaInfo' ||
      entry.kind === 'plaza-info' && page === 'plazaThread') && params?.plazaId) {
      const next: Entry = {
        kind: page === 'plazaInfo' ? 'plaza-info' : 'plaza',
        plazaId: params.plazaId, name: params.name, targetId: params.targetId,
      };
      owner.current = next;
      setEntry(next);
    }
  }
  const surface = entry && <NativeDetailHost binding={{
    source: 'directory', migrationScan: false, close: () => finish(),
    handoff: finish, open: openChild,
  }}>
    {entry.kind === 'scan' ? <Scan /> : entry.kind === 'files' ? <Files autoPull={entry.autoPull} />
      : entry.kind === 'file-qr' ? <FileTicketQrContent fileId={entry.fileId} />
      : entry.kind === 'migration' ? <MigrateImportScreenCore db={null} params={{ scanToken: entry.scanToken }} />
      : entry.kind === 'plaza'
      ? <PlazaThreadAndroidContent plazaId={entry.plazaId} initialTargetId={entry.targetId} onClose={() => finish()} />
      : entry.kind === 'plaza-info'
      ? <PlazaInfoContent params={entry}
          onOpenThread={() => openChild('plazaThread', entry)}
          onPlazaResult={(targetId) => openChild('plazaThread', { ...entry, targetId })} />
      : <CreateGroupScreenCore onCreatedPlaza={(plazaId) => {
          if (owner.current !== entry) return;
          const next: Entry = { kind: 'plaza', plazaId };
          owner.current = next;
          setEntry(next);
        }} />}
  </NativeDetailHost>;
  return { open, surface };
}
