import { selectNativeTab } from '@/utils/native-tab-navigation';
import { usePlazaInfoDetail } from '@/components/plaza-info-detail.android';
import { NativeRootTab } from '@/components/native-root-tab';
import { useApp } from '@/providers/app-provider';
import { openProfile } from '@/utils/profile-transition';

export function DiscoverTabScreen() {
  const { activeIdentity } = useApp();
  const plazaDetail = usePlazaInfoDetail();
  return <><NativeRootTab tab="discover" session={{
    selfIdentityId: activeIdentity?.identityId ?? '',
  }} onAction={(e) => {
    if (e.source !== 'row' || e.nativeOpened) return;
    if (e.kind === 'peer' && e.id === activeIdentity?.identityId) selectNativeTab('me');
    else if (e.kind === 'peer' || e.kind === 'group') openProfile(e.kind, e.id, undefined, 'discover');
    else if (e.kind === 'plaza') plazaDetail.open({ plazaId: e.id, name: e.title, source: 'discover' });
  }} />{plazaDetail.surface}</>;
}

/** Route anchor for Android deep links. The Activity tab shell owns the visible root. */
export default function TabRoute() { return null; }
