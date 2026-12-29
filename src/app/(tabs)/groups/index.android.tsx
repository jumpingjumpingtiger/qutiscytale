import { useDirectoryDetail } from '@/components/directory-detail.android';
import { usePlazaInfoDetail } from '@/components/plaza-info-detail.android';
import { useCallback } from 'react';
import { NativeRootTab } from '@/components/native-root-tab';
import { nativeNotice } from '@/components/activity-notice-banner';
import { AppAlert as Alert } from '@/components/app-alert';
import { useApp } from '@/providers/app-provider';
import type { ActivityNotice } from '@/services/activity-notices';
import { openGroupMembers, openProfile } from '@/utils/profile-transition';
import { openGroupChatNative } from '@/utils/chat-open';

export function GroupsTabScreen() {
  const { activeIdentity, dismissNotice, nativeNoticeDismissed } = useApp();
  const openNotice = useCallback((notice: ActivityNotice) => {
    if (notice.kind === 'group_joined' && notice.groupId) {
      openGroupChatNative(notice.groupId, { from: 'groups' });
      void dismissNotice(notice.id);
    } else if (notice.kind === 'group_join_incoming' && notice.groupId) {
      openGroupMembers(notice.groupId, 'groups');
    }
  }, [dismissNotice]);
  const detail = useDirectoryDetail();
  const plazaDetail = usePlazaInfoDetail();
  return <><NativeRootTab tab="groups" session={{ selfIdentityId: activeIdentity?.identityId ?? '' }} onAction={(e) => {
    if (e.source === 'control') {
      if (e.action === 'scan') detail.open('scan');
      else if (e.action === 'create-group') detail.open('create-group');
    } else if (e.source === 'row' && !e.nativeOpened) {
      if (e.kind === 'plaza') plazaDetail.open({ plazaId: e.id, name: e.title, source: 'groups' });
      else openProfile('group', e.id, undefined, 'groups');
    } else if (e.source === 'notice') {
      const notice = nativeNotice(e);
      if (e.action === 'open' && notice) openNotice(notice);
      else if (e.action === 'unavailable') Alert.alert('Group unavailable', 'You are no longer a member of this group.');
      else if (e.action === 'error') Alert.alert('Could not open notice', e.message ?? 'Please try again.');
    } else if (e.source === 'notice-dismissed') void nativeNoticeDismissed(e.snapshot);
  }} />{detail.surface}{plazaDetail.surface}</>;
}

/** Route anchor for Android deep links. The Activity tab shell owns the visible root. */
export default function TabRoute() { return null; }
