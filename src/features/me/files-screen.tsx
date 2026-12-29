import { useSQLiteContext } from 'expo-sqlite';

import FilesScreenCore from '@/features/me/files-screen-core';

export default function FilesScreen() {
  return <FilesScreenCore db={useSQLiteContext()} />;
}
