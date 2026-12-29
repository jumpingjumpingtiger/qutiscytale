import { Slot, usePathname, useSegments } from 'expo-router';
import { useLayoutEffect } from 'react';
import { ChatsTabScreen } from '@/app/(tabs)/chats/index.android';
import { DiscoverTabScreen } from '@/app/(tabs)/discover/index.android';
import { ContactsTabScreen } from '@/app/(tabs)/contacts/index.android';
import { GroupsTabScreen } from '@/app/(tabs)/groups/index.android';
import { MeTabScreen } from '@/app/(tabs)/me/index.android';
import {
  attachNativeTabShell, isNativeTab, selectNativeTab, useNativeTabNavigation,
} from '@/utils/native-tab-navigation';

const screens = {
  chats: ChatsTabScreen, discover: DiscoverTabScreen, contacts: ContactsTabScreen,
  groups: GroupsTabScreen, me: MeTabScreen,
};

/** Keep visited native root models mounted. Expo routes remain available for
 * external links and legacy detail destinations. */
export default function AndroidTabShell() {
  const segments = useSegments();
  const pathname = usePathname();
  const routeTab = isNativeTab(segments[1]) ? segments[1] : null;
  const { visited } = useNativeTabNavigation();
  useLayoutEffect(() => attachNativeTabShell(), []);
  useLayoutEffect(() => {
    if (routeTab) selectNativeTab(routeTab);
  }, [routeTab, pathname]);
  return <>
    {visited.map(tab => {
      const Screen = screens[tab];
      return <Screen key={tab} />;
    })}
    <Slot />
  </>;
}
