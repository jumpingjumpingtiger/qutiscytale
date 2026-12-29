import { NativeAccountEditor } from 'chat-thread';
import { router, type Href } from 'expo-router';
import { useEffect, useRef, useState } from 'react';
import { NativeRootTab } from '@/components/native-root-tab';
import { RoomPassphraseCard } from '@/components/room-passphrase-card';
import { AppAlert as Alert } from '@/components/app-alert';
import { normalizeAvatarId, type AvatarId, DEFAULT_AVATAR_ID } from '@/constants/avatars';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { getAdmobBannerUnitAndroid, rewardedAdsConfiguredForAndroid } from '@/services/ads';
import { isMeBannerHidden, subscribeBannerHide } from '@/services/banner-hide';
import { markMeScanTap } from '@/utils/scan-trace';
import { selectNativeTab, useNativeTabNavigation } from '@/utils/native-tab-navigation';
import { warmSettingsOpenState } from '@/utils/settings-open-state';

import { NativeDetailHost, type DetailChild, type DetailParams } from '@/components/native-detail';
import Settings from './settings';
import Cohort from './cohort';
import IdentityQr from '@/app/identity-qr.android';
import Reward from '@/app/banner-reward-wait.android';
import Scan from '@/features/me/scan-screen.android';
import Files from '@/features/me/files-screen.android';
import Migrate from '@/features/me/migrate-screen';
import ExportMigration from '@/features/me/migrate-export-screen.android';
import MigrateImportScreenCore from '@/features/me/migrate-import-screen-core';
import { PlazaInfoContent } from '@/app/plaza-info.android';
import { PlazaThreadAndroidContent } from '@/app/plaza/[plazaId].android';
import { FileTicketQrContent } from '@/app/file-ticket-qr.android';

import Theme from './theme';
import Language from './language';
import Install from './install';
import Account from './account';

const pages = { settings: Settings, cohort: Cohort, qr: IdentityQr, scan: Scan, files: Files, migrate: Migrate, reward: Reward };
const children = { theme: Theme, language: Language, install: Install, account: Account, scan: Scan, importScan: Scan, exportMigration: ExportMigration };
type Page = keyof typeof pages;
type Entry = { page: Page; params?: DetailParams; fileQr?: string; fileScan?: boolean; child?: { page: DetailChild; params?: DetailParams } };

export function MeTabScreen() {
  const theme = useTheme();
  const { activeIdentity, setActiveAvatar } = useApp();
  const roomAction = useRef<((action: string) => void) | null>(null);
  const [roomRevision, setRoomRevision] = useState('');
  const [bannerHidden, setBannerHidden] = useState<boolean | null>(null);
  const [avatarOpen, setAvatarOpen] = useState(false);
  const [avatar, setAvatar] = useState<AvatarId>(DEFAULT_AVATAR_ID);
  const [busy, setBusy] = useState(false);
  useEffect(() => {
    const refresh = () => { void isMeBannerHidden().then(setBannerHidden).catch(() => setBannerHidden(false)); };
    refresh();
    return subscribeBannerHide(refresh);
  }, []);
  const { selected } = useNativeTabNavigation();
  useEffect(() => { if (selected === 'me') void warmSettingsOpenState(); }, [selected]);

  const [entry, setEntry] = useState<Entry | null>(null);
  const entryRef = useRef<typeof entry>(null);
  const open = (page: Page) => {
    if (entryRef.current) return;
    if (page === 'scan') markMeScanTap();
    entryRef.current = { page };
    setEntry(entryRef.current);
  };
  // React supplies models for the mounted surfaces. Android handles the
  // back gesture and removes the top surface before sending "closed".
  const finish = (owner: Entry, nested: boolean, to?: Href | (() => void)) => {
    if (entryRef.current !== owner || (!nested && owner.child)) return;
    if (to === '/(tabs)/me') {
      entryRef.current = null;
      setEntry(null);
      return;
    }
    const next = nested && owner.page !== 'scan' ? { page: owner.page, params: owner.params } : null;
    entryRef.current = next;
    setEntry(next);
    if (typeof to === 'function') to();
    else if (to === '/(tabs)/discover') selectNativeTab('discover');
    else if (to) router.push(to);
  };
  const openChild = (owner: Entry, page: DetailChild, params?: DetailParams) => {
    if (entryRef.current !== owner) return;
    if (owner.child) {
      if (owner.child.page === 'fileList' && page === 'scan' && !owner.fileScan && !owner.fileQr) {
        const next = { ...owner, fileScan: true };
        entryRef.current = next;
        setEntry(next);
        return;
      }
      if (owner.fileScan && ['fileList', 'importMigration', 'plazaInfo'].includes(page)) {
        const next = { ...owner, fileScan: undefined, child: { page, params } };
        entryRef.current = next;
        setEntry(next);
        return;
      }
      if (owner.child.page === 'fileList' && page === 'fileQr' && params?.fileId && !owner.fileQr) {
        const next = { ...owner, fileQr: params.fileId };
        entryRef.current = next;
        setEntry(next);
        return;
      }
      if (owner.page === 'files' && owner.child.page === 'scan' && page === 'fileList') {
        const next: Entry = { page: 'files', params };
        entryRef.current = next;
        setEntry(next);
        return;
      }
      const scanResult = ['importScan', 'scan'].includes(owner.child.page) &&
        ['importMigration', 'plazaInfo', 'fileList'].includes(page);
      const plazaResult = owner.child.page === 'plazaInfo' && page === 'plazaThread';
      if (!scanResult && !plazaResult) return;
    }
    const next = { page: owner.page, child: { page, params } };
    entryRef.current = next;
    setEntry(next);
  };
  const PageView = entry && pages[entry.page];
  const ChildView = entry?.child && entry.child.page in children
    ? children[entry.child.page as keyof typeof children] : null;

  return <>
    <NativeRootTab tab="me" extra={{
      ownerId: activeIdentity?.identityId ?? '', nickname: activeIdentity?.nickname ?? '',
      avatar: activeIdentity?.avatarId ?? 1, roomRevision, bannerHidden, bannerPending: bannerHidden === null,
      bannerUnit: getAdmobBannerUnitAndroid(), rewardAvailable: rewardedAdsConfiguredForAndroid(),
    }} onAction={(e) => {
      if (e.source === 'room') { roomAction.current?.(e.action); return; }
      if (e.source === 'banner' && e.action === 'reward') { open('reward'); return; }
      if (e.source !== 'me') return;
      if (e.action === 'avatar') { setAvatar(normalizeAvatarId(activeIdentity?.avatarId)); setAvatarOpen(true); }
      else if (Object.prototype.hasOwnProperty.call(pages, e.action)) open(e.action);
    }} />
    {entry && PageView && <NativeDetailHost binding={{
      close: () => finish(entry, false),
      migrationScan: false,
      open: (page, params) => openChild(entry, page, params),
      handoff: (to) => finish(entry, false, to),
    }}>{entry.page === 'files' ? <Files autoPull={entry.params?.autoPull} /> : <PageView />}</NativeDetailHost>}
    {entry?.child && <NativeDetailHost key={entry.child.page} binding={{
      close: () => finish(entry, true),
      migrationScan: entry.child?.page === 'importScan',
      open: (page, params) => openChild(entry, page, params),
      handoff: (to) => finish(entry, true, to),
    }}>{ChildView ? <ChildView />
      : entry.child.page === 'plazaInfo' && entry.child.params?.plazaId
        ? <PlazaInfoContent params={entry.child.params}
            onOpenThread={() => openChild(entry, 'plazaThread', entry.child?.params)}
            onPlazaResult={(targetId) => openChild(entry, 'plazaThread', { ...entry.child?.params, targetId })} />
        : entry.child.page === 'plazaThread' && entry.child.params?.plazaId
          ? <PlazaThreadAndroidContent plazaId={entry.child.params.plazaId} initialTargetId={entry.child.params.targetId} onClose={() => finish(entry, true)} />
          : entry.child.page === 'importMigration'
            ? <MigrateImportScreenCore db={null} params={entry.child.params} />
            : entry.child.page === 'fileList' ? <Files autoPull={entry.child.params?.autoPull} />
              : entry.child.page === 'fileQr' ? <FileTicketQrContent fileId={entry.child.params?.fileId} /> : null}
    </NativeDetailHost>}
    {entry?.fileQr && <NativeDetailHost binding={{
      close: () => {
        if (entryRef.current !== entry) return;
        const next = { ...entry, fileQr: undefined };
        entryRef.current = next;
        setEntry(next);
      },
      open: () => undefined, handoff: () => undefined, migrationScan: false,
    }}><FileTicketQrContent fileId={entry.fileQr} /></NativeDetailHost>}
    {entry?.fileScan && <NativeDetailHost binding={{
      close: () => {
        if (entryRef.current !== entry) return;
        const next = { ...entry, fileScan: undefined };
        entryRef.current = next;
        setEntry(next);
      },
      open: (page, params) => openChild(entry, page, params),
      handoff: (to) => {
        if (entryRef.current !== entry) return;
        const next = { ...entry, fileScan: undefined };
        entryRef.current = next;
        setEntry(next);
        if (typeof to === 'function') to();
        else if (to === '/(tabs)/discover') { setEntry(null); entryRef.current = null; selectNativeTab('discover'); }
        else router.push(to);
      },
      migrationScan: false,
    }}><Scan /></NativeDetailHost>}
    <RoomPassphraseCard nativeActionRef={roomAction} onNativeRevision={setRoomRevision} scanHref="/(tabs)/me/scan?source=me" />
    <NativeAccountEditor style={{ height: 1 }} model={JSON.stringify({
      palette: theme, visible: avatarOpen, key: activeIdentity?.identityId ?? 'avatar',
      title: 'Choose avatar', nickname: 'avatar', avatar, avatarOnly: true, busy,
    })} onAction={({ nativeEvent }) => {
      if (nativeEvent.action === 'cancel' && !busy) setAvatarOpen(false);
      else if (nativeEvent.action === 'save' && !busy) {
        setBusy(true);
        void setActiveAvatar(normalizeAvatarId(nativeEvent.avatar)).then(() => setAvatarOpen(false))
          .catch((e) => Alert.alert('Avatar update failed', e instanceof Error ? e.message : 'Unknown error'))
          .finally(() => setBusy(false));
      }
    }} />
  </>;
}

/** Route anchor for Android deep links. The Activity tab shell owns the visible root. */
export default function TabRoute() { return null; }
