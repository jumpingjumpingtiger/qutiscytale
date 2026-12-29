import { NativeHostedPage } from '@/components/native-hosted-page';
import { selectNativeTab, useNativeTabNavigation, type NativeTab } from '@/utils/native-tab-navigation';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { useLocale } from '@/providers/locale-provider';
import { nativeLabels } from '@/constants/native-labels';

export function NativeRootTab({ tab, session = {}, extra = {}, onAction }: {
  tab: NativeTab;
  session?: Record<string, unknown>;
  extra?: Record<string, unknown>;
  onAction: (event: any) => void;
}) {
  const palette = useTheme();
  const { selected } = useNativeTabNavigation();
  const { language, t } = useLocale();
  const { chatsUnreadCount, plazaUnreadCount, contactsBadgeCount, groupsBadgeCount } = useApp();
  return <NativeHostedPage kind={`root-${tab}`} activeOverride={selected === tab} style={{ flex: 1 }}
    model={JSON.stringify({
      palette, session, ...extra, nativeLabels: {
        ...nativeLabels(language), chats: t('tabs.chats'), discover: t('tabs.discover'),
        contacts: t('tabs.contacts'), groups: t('tabs.groups'), me: t('tabs.me'),
      },
      labels: { chats: t('tabs.chats'), discover: t('tabs.discover'), contacts: t('tabs.contacts'), groups: t('tabs.groups'), me: t('tabs.me') },
      badges: { chats: chatsUnreadCount + (plazaUnreadCount ?? 0), contacts: contactsBadgeCount, groups: groupsBadgeCount },
    })}
    onAction={({ nativeEvent }) => {
      if (nativeEvent.source === 'tab' && nativeEvent.action === 'tab') {
        if (['chats', 'discover', 'contacts', 'groups', 'me'].includes(nativeEvent.id)) selectNativeTab(nativeEvent.id);
      } else onAction(nativeEvent);
    }}
  />;
}
