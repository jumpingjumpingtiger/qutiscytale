import type { ReactNode } from 'react';
import { useSQLiteContext } from 'expo-sqlite';
import { AppProviderCore, useActivityNotices, useApp } from './app-provider-core';

export function AppProvider({ children }: { children: ReactNode }) {
  return <AppProviderCore db={useSQLiteContext()}>{children}</AppProviderCore>;
}

export { useActivityNotices, useApp };
