import type { ReactNode } from 'react';
import { Platform } from 'react-native';
import { SQLiteProvider, type SQLiteDatabase } from 'expo-sqlite';

import { migrateDbIfNeeded } from '@/db/schema';
import { markChatDatabaseReady } from '@/utils/chat-open-perf';
import { diag } from '@/utils/diag';

async function initializeChatDatabase(db: SQLiteDatabase): Promise<void> {
  const startedAt = globalThis.performance?.now?.() ?? Date.now();
  diag('chat/db', 'provider-onInit-start');
  try {
    await migrateDbIfNeeded(db);
    const initMs = (globalThis.performance?.now?.() ?? Date.now()) - startedAt;
    diag('chat/db', 'provider-onInit-ready', { initMs: Math.round(initMs) });
    markChatDatabaseReady(initMs);
  } catch (error) {
    diag('chat/db', 'provider-onInit-failed', {
      error: error instanceof Error ? error.message : String(error),
    });
    throw error;
  }
}

export function DatabaseProvider({ children }: { children: ReactNode }) {
  if (Platform.OS === 'android') {
    throw new Error('Android must resolve database-provider.android.tsx');
  }
  return (
    <SQLiteProvider databaseName="qutiscytale.db" onInit={initializeChatDatabase} useSuspense>
      {children}
    </SQLiteProvider>
  );
}
