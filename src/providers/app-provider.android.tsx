import type { ReactNode } from 'react';
import { AppProviderCore, useActivityNotices, useApp } from './app-provider-core';

export function AppProvider({ children }: { children: ReactNode }) {
  return <AppProviderCore db={null}>{children}</AppProviderCore>;
}

export { useActivityNotices, useApp };
