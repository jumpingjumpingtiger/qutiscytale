import { useSQLiteContext } from 'expo-sqlite';
import { CreateGroupScreenCore } from '@/features/groups/create-group-screen';

export default function CreateGroupScreen() {
  const db = useSQLiteContext();
  return <CreateGroupScreenCore db={db} />;
}
