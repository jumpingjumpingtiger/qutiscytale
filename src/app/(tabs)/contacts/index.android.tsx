import { useDirectoryDetail } from '@/components/directory-detail.android';
import { useCallback } from 'react';
import { NativeRootTab } from '@/components/native-root-tab';
import { nativeNotice } from '@/components/activity-notice-banner';
import { AppAlert as Alert } from '@/components/app-alert';
import { useApp } from '@/providers/app-provider';
import type { ActivityNotice } from '@/services/activity-notices';
import { createConversationId } from '@/utils/ids';
import { openP2pChatNative } from '@/utils/chat-open';
import { openProfile } from '@/utils/profile-transition';

export function ContactsTabScreen() {
  const { activeIdentity, dismissNotice, nativeNoticeDismissed } = useApp();
  const openNotice = useCallback(async (notice: ActivityNotice) => {
    if (notice.kind !== 'friend_accepted' || !notice.peerIdentityId || !activeIdentity) return;
    await dismissNotice(notice.id);
    const conversationId = await createConversationId(activeIdentity.identityId, notice.peerIdentityId);
    openP2pChatNative(conversationId, { from: 'contacts' });
  }, [activeIdentity, dismissNotice]);
  const detail = useDirectoryDetail();
  return <><NativeRootTab tab="contacts" session={{ selfIdentityId: activeIdentity?.identityId ?? '', selfAvatarId: activeIdentity?.avatarId ?? 1 }} onAction={(e) => {
    if (e.source === 'control' && e.action === 'scan') detail.open('scan');
    else if (e.source === 'row' && !e.nativeOpened) openProfile('peer', e.id, undefined, 'contacts');
    else if (e.source === 'notice') {
      const notice = nativeNotice(e);
      if (e.action === 'open' && notice) void openNotice(notice);
      else if (e.action === 'error') Alert.alert('Could not open notice', e.message ?? 'Please try again.');
    } else if (e.source === 'notice-dismissed') void nativeNoticeDismissed(e.snapshot);
  }} />{detail.surface}</>;
}

/** Route anchor for Android deep links. The Activity tab shell owns the visible root. */
export default function TabRoute() { return null; }
