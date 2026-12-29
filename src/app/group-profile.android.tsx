import { useLocalSearchParams } from 'expo-router';
import { NativeProfileRouteScreen } from '@/components/native-profile-route-screen';

export default function GroupProfileAndroidScreen() {
  const { groupId, source, transitionId } = useLocalSearchParams<{
    groupId?: string;
    source?: string;
    transitionId?: string;
  }>();
  return (
    <NativeProfileRouteScreen
      kind="group"
      groupId={typeof groupId === 'string' ? groupId : ''}
      source={typeof source === 'string' ? source : 'chat'}
      transitionId={typeof transitionId === 'string' ? transitionId : undefined}
    />
  );
}
