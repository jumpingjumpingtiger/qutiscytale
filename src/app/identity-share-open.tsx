import { useSQLiteContext } from 'expo-sqlite';
import { IdentityShareOpenScreenCore } from '@/features/identity/identity-share-open-screen';

export default function IdentityShareOpenScreen() {
  const db = useSQLiteContext();
  return <IdentityShareOpenScreenCore db={db} />;
}
