import { useSQLiteContext } from 'expo-sqlite';
import type { ReactNode } from 'react';
import { PlazaProviderCore, usePlazas } from './plaza-provider-core';

export function PlazaProvider({ children }: { children: ReactNode }) {
  return <PlazaProviderCore db={useSQLiteContext()}>{children}</PlazaProviderCore>;
}

export { usePlazas };
