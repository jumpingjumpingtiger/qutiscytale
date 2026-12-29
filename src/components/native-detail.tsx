import { createContext, useContext, useState, type ReactNode } from 'react';
import type { Href } from 'expo-router';

/** The Activity hosts the detail above its still-mounted Me root. Only a
 * handoff outside that stack creates an Expo destination. */
export type DetailChild = 'theme' | 'language' | 'install' | 'account' | 'scan' | 'importScan' | 'exportMigration' | 'importMigration' | 'plazaInfo' | 'plazaThread' | 'fileList' | 'fileQr';
export type DetailParams = { scanToken?: string; ticket?: string; plazaId?: string; name?: string; targetId?: string; autoPull?: string; fileId?: string };
export type NativeDetail = {
  close(): void;
  source?: 'directory';
  handoff(to: Href | (() => void)): void;
  open(child: DetailChild, params?: DetailParams): void;
  migrationScan: boolean;
};
const NativeDetailContext = createContext<(NativeDetail & { closing: boolean; closed(): void }) | null>(null);

/** A successful save uses the same native exit as the toolbar and system Back.
 * The React model stays mounted until Android acknowledges removal. */
export function NativeDetailHost({ binding, children }: { binding: NativeDetail; children: ReactNode }) {
  const [closing, setClosing] = useState(false);
  return <NativeDetailContext.Provider value={{
    ...binding, closing, close: () => setClosing(true), closed: binding.close,
  }}>{children}</NativeDetailContext.Provider>;
}
export function useNativeDetail() { return useContext(NativeDetailContext); }
