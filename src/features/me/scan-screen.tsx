import { useSQLiteContext } from 'expo-sqlite';
import ScanScreenCore from './scan-screen-core';

export default function ScanScreen() {
  const db = useSQLiteContext();
  return <ScanScreenCore db={db} />;
}
