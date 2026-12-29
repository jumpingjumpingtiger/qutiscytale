import { useSQLiteContext } from 'expo-sqlite';
import MigrateImportScreenCore from '@/features/me/migrate-import-screen-core';

export default function MigrateImportScreen() {
  return <MigrateImportScreenCore db={useSQLiteContext()} />;
}
