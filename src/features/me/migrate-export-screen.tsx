import { useSQLiteContext } from 'expo-sqlite';
import MigrateExportScreenCore from '@/features/me/migrate-export-screen-core';

export default function MigrateExportScreen() {
  return <MigrateExportScreenCore db={useSQLiteContext()} />;
}
