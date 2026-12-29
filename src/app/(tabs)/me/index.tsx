import MeScreenCore from '@/features/me/me-screen-core';
import { useSQLiteContext } from 'expo-sqlite';

export default function MeScreen() {
  const db = useSQLiteContext();
  return <MeScreenCore db={db} />;
}
