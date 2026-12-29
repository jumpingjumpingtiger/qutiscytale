import { NativeTabs } from 'expo-router/unstable-native-tabs';
import { useSegments } from 'expo-router';
import type { ComponentProps } from 'react';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { usePlazas } from '@/providers/plaza-provider';
import { useLocale } from '@/providers/locale-provider';

const nativeTabHostProps: NonNullable<ComponentProps<typeof NativeTabs>['unstable_nativeProps']> = {
  // Native selection can advance before a deferred JS render reaches the host.
  // Discard that older render instead of switching back to its previous tab.
  rejectStaleNavStateUpdates: true,
  onTabSelectionRejected: ({ nativeEvent }) => {
    if (nativeEvent.rejectionReason === 'stale') {
      console.info('[NativeTabs] stale selection rejected', JSON.stringify(nativeEvent));
    }
  },
};

export default function TabsLayout() {
  const segments = useSegments();
  const colors = useTheme();
  const { contactsBadgeCount, groupsBadgeCount, chatsUnreadCount } = useApp();
  const { t } = useLocale();
  const hideTabBar = segments[0] === '(tabs)' && segments.length > 2;
  const contactsBadge =
    contactsBadgeCount > 99 ? '99+' : contactsBadgeCount > 0 ? String(contactsBadgeCount) : null;
  const groupsBadge =
    groupsBadgeCount > 99 ? '99+' : groupsBadgeCount > 0 ? String(groupsBadgeCount) : null;

  return (
    <NativeTabs
      hidden={hideTabBar}
      unstable_nativeProps={nativeTabHostProps}
      screenListeners={({ route }) => ({
        tabPress: () => console.info('[NativeTabs] native press', route.name),
        focus: () => console.info('[NativeTabs] focus', route.name),
      })}
      backgroundColor={colors.background}
      disableIndicator
      rippleColor="transparent"
      tintColor={colors.text}
      iconColor={{ default: colors.textSecondary, selected: colors.text }}
      labelStyle={{
        default: { color: colors.textSecondary, fontSize: 10 },
        selected: { color: colors.text, fontSize: 10 },
      }}>
      <NativeTabs.Trigger name="chats">
        <NativeTabs.Trigger.Icon sf={{ default: 'bubble.left', selected: 'bubble.left.fill' }} md="chat" />
        <NativeTabs.Trigger.Label>{t('tabs.chats')}</NativeTabs.Trigger.Label>
        <LegacyChatsBadge chatsUnreadCount={chatsUnreadCount} />
      </NativeTabs.Trigger>
      <NativeTabs.Trigger name="discover">
        <NativeTabs.Trigger.Icon
          sf={{ default: 'antenna.radiowaves.left.and.right', selected: 'antenna.radiowaves.left.and.right' }}
          md="wifi_tethering"
        />
        <NativeTabs.Trigger.Label>{t('tabs.discover')}</NativeTabs.Trigger.Label>
      </NativeTabs.Trigger>
      <NativeTabs.Trigger name="contacts">
        <NativeTabs.Trigger.Icon sf={{ default: 'person', selected: 'person.fill' }} md="person" />
        <NativeTabs.Trigger.Label>{t('tabs.contacts')}</NativeTabs.Trigger.Label>
        {contactsBadge ? <NativeTabs.Trigger.Badge>{contactsBadge}</NativeTabs.Trigger.Badge> : null}
      </NativeTabs.Trigger>
      <NativeTabs.Trigger name="groups">
        <NativeTabs.Trigger.Icon sf={{ default: 'person.3', selected: 'person.3.fill' }} md="groups" />
        <NativeTabs.Trigger.Label>{t('tabs.groups')}</NativeTabs.Trigger.Label>
        {groupsBadge ? <NativeTabs.Trigger.Badge>{groupsBadge}</NativeTabs.Trigger.Badge> : null}
      </NativeTabs.Trigger>
      <NativeTabs.Trigger name="me">
        <NativeTabs.Trigger.Icon
          sf={{ default: 'person.crop.circle', selected: 'person.crop.circle.fill' }}
          md="person"
        />
        <NativeTabs.Trigger.Label>{t('tabs.me')}</NativeTabs.Trigger.Label>
      </NativeTabs.Trigger>
    </NativeTabs>
  );
}

function LegacyChatsBadge({ chatsUnreadCount }: { chatsUnreadCount: number }) {
  const { plazas } = usePlazas();
  const total = chatsUnreadCount + plazas.reduce((sum, plaza) => sum + plaza.unread, 0);
  const value = total > 99 ? '99+' : total > 0 ? String(total) : null;
  return value ? <NativeTabs.Trigger.Badge>{value}</NativeTabs.Trigger.Badge> : null;
}
