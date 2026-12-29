import type { SQLiteDatabase } from 'expo-sqlite';

import { repo } from '@/db/repository';
import type { FileAnnouncement } from '@/types/models';

// Me preloads this tiny local list before the push. Files can then paint its
// first frame with actual rows instead of rendering EmptyState and replacing it.
let openingFiles: FileAnnouncement[] | null = null;

export function readFilesScreenSnapshot(): FileAnnouncement[] {
  return openingFiles ?? [];
}

export async function warmFilesScreenSnapshot(db: SQLiteDatabase | null): Promise<FileAnnouncement[]> {
  const rows = await repo.listFiles(db);
  openingFiles = rows;
  return rows;
}
