import { useEffect, useState } from 'react';
import type { ReactNode } from 'react';
import { ActivityIndicator, View } from 'react-native';
import ChatThreadModule from 'chat-thread';

import { markChatDatabaseReady } from '@/utils/chat-open-perf';
import { diag } from '@/utils/diag';

export function DatabaseProvider({ children }: { children: ReactNode }) {
  const [status, setStatus] = useState<{ ready: boolean; error: Error | null }>({ ready: false, error: null });

  useEffect(() => {
    let mounted = true;
    const startedAt = globalThis.performance?.now?.() ?? Date.now();
    diag('chat/db', 'provider-onInit-start');
    const ensureSchema = ChatThreadModule.ensureNativeDatabaseSchema;
    const initialization = ensureSchema
      ? ensureSchema()
      : Promise.reject(new Error('Native SQLite schema initializer is unavailable on Android'));
    void initialization
      .then((schemaVersion) => {
        if (schemaVersion !== 23) throw new Error(`Unexpected native SQLite schema version ${schemaVersion}`);
        const initMs = (globalThis.performance?.now?.() ?? Date.now()) - startedAt;
        diag('chat/db', 'provider-onInit-ready', { initMs: Math.round(initMs) });
        markChatDatabaseReady(initMs);
        if (mounted) setStatus({ ready: true, error: null });
      })
      .catch((error: unknown) => {
        const failure = error instanceof Error ? error : new Error(String(error));
        diag('chat/db', 'provider-onInit-failed', {
          error: failure.message,
        });
        if (mounted) setStatus({ ready: false, error: failure });
      });

    return () => { mounted = false; };
  }, []);

  if (status.error) throw status.error;
  if (!status.ready) {
    return (
      <View style={{ flex: 1, alignItems: 'center', justifyContent: 'center' }}>
        <ActivityIndicator />
      </View>
    );
  }
  return children;
}
