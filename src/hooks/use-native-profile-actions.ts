import { requireNativeModule } from 'expo';
import { useCallback } from 'react';
import { router } from 'expo-router';
import type { SQLiteDatabase } from 'expo-sqlite';
import { Platform } from 'react-native';
import { repo } from '@/db/repository';
import { useApp } from '@/providers/app-provider';
import { lanTransport } from '@/services/lan-transport';
import { leaveGroup, leaveGroupNative } from '@/services/groups';
import { finishNativeChatHostClose, getNativeChatHostState } from '@/utils/native-chat-host';
import { openGroupMembers } from '@/utils/profile-transition';

export type NativeProfileCommand = {
  requestId: string; action: string; targetId: string; group: boolean; nickname?: string; name?: string; peerIdentityId?: string; publicKey?: string; encPublicKey?: string; nativeCommitted?: boolean;
};

/** Compatibility protocol commands shared by every native Brief entry. Navigation never awaits these. */
function requireDb(db: SQLiteDatabase | null): SQLiteDatabase {
  if (!db) throw new Error('Native profile storage is unavailable.');
  return db;
}

export function useNativeProfileActions(db: SQLiteDatabase | null) {
  const { activeIdentity, contacts, discoveredPeers, discoveredGroups, instance, refresh } = useApp();
  return useCallback(async (command: NativeProfileCommand) => {
    const native = requireNativeModule<{
      resolveProfileAction(id: string, value: string | null, error: string | null): Promise<void>;
      closeNativeConversation(conversation: string): Promise<void>;
      renameOwnGroupMemberAndBroadcast?(groupId: string, nickname: string): Promise<void>;
      deleteContactAndNotifyNative?(peerIdentityId: string): Promise<boolean>;
      sendFriendRequestFromProfileNative?(raw: string): Promise<boolean>;
      sendFriendRequestFromLocalPeerNative?(peerIdentityId: string): Promise<boolean>;
      sendFriendRequestFromGroupMemberNative?(groupId: string, peerIdentityId: string): Promise<boolean>;
      updateFriendRelationshipFromProfileNative?(peerIdentityId: string, decision: 'accept' | 'reject'): Promise<boolean>;
      resolveGroupJoinRequestNative?(groupId: string, requesterIdentityId: string, decision: 'approved' | 'denied'): Promise<void>;
      requestGroupJoinFromDiscoveryNative?(groupId: string): Promise<boolean>;
    }>('ChatThread');
    try {
      if (Platform.OS === 'android' && command.action === 'addFriend' && native.sendFriendRequestFromLocalPeerNative) {
        const requested = await native.sendFriendRequestFromLocalPeerNative(command.targetId);
        if (!requested) throw new Error('Could not send friend request');
        await refresh();
        await native.resolveProfileAction(command.requestId, '', null);
        return;
      }
      if (Platform.OS === 'android' && command.action === 'addMemberContact' && native.sendFriendRequestFromGroupMemberNative) {
        if (!command.peerIdentityId) throw new Error('Missing member');
        const requested = await native.sendFriendRequestFromGroupMemberNative(command.targetId, command.peerIdentityId);
        if (!requested) throw new Error('Could not send friend request');
        await refresh();
        await native.resolveProfileAction(command.requestId, '', null);
        return;
      }
      if (!activeIdentity) throw new Error('No active identity');
      let value = '';
      if (command.action === 'share') {
        const { encodeSystemPayload, SYS } = await import('@/services/system-protocol');
        if (command.group) {
          const nativeGroup = await repo.getGroupNative(command.targetId);
          const group = nativeGroup !== undefined ? nativeGroup : db ? await repo.getGroup(db, command.targetId) : null;
          if (!group) throw new Error('Group is no longer available');
          const { createGroupDiscoverPayload } = await import('@/services/groups');
          value = encodeSystemPayload(SYS.groupInviteLink, await createGroupDiscoverPayload({
            group, hostIdentityId: activeIdentity.identityId,
          }));
        } else {
          const nativeContact = command.targetId === activeIdentity.identityId ? activeIdentity : await repo.getContactNative(command.targetId);
          const contact = command.targetId === activeIdentity.identityId ? activeIdentity
            : nativeContact !== undefined ? nativeContact : db ? await repo.getContact(db, command.targetId) : null;
          if (!contact) throw new Error('Contact is not available');
          value = encodeSystemPayload(SYS.profileShareLink, {
            kind: 'identity', identityId: command.targetId, publicKey: contact.publicKey,
            encPublicKey: contact.encPublicKey, nickname: contact.nickname,
          });
        }
      } else if (command.action.startsWith('groupProfile:')) {
        router.push({ pathname: '/group-profile', params: { groupId: command.action.slice('groupProfile:'.length) } } as never);
        await native.resolveProfileAction(command.requestId, '', null);
        return;
      } else if (command.action === 'block' || command.action === 'unblock') {
        const { blockChatTarget, unblockChatTarget } = await import('@/services/chat-blocks');
        await (command.action === 'block' ? blockChatTarget : unblockChatTarget)({
          db, ownerId: activeIdentity.identityId, type: command.group ? 'group' : 'peer', targetId: command.targetId,
        });
        await refresh();
      } else if (command.action === 'leave') {
        if (command.nativeCommitted) {
          // ChatWindow already committed the owner-fenced native leave, vault
          // cleanup and LAN fanout. Only clear process-local JS projections.
          const { clearMemoryGroupKey } = await import('@/services/group-crypto');
          const { clearChatSessionSnapshot, chatCacheKeyForGroup } = await import('@/utils/chat-session-cache');
          clearMemoryGroupKey(command.targetId);
          clearChatSessionSnapshot(chatCacheKeyForGroup(command.targetId));
        } else {
          if (db) await leaveGroup({ db, groupId: command.targetId, selfIdentityId: activeIdentity.identityId,
            selfInstallationId: instance?.installationId, discoveredPeers });
          else await leaveGroupNative({ groupId: command.targetId, selfIdentityId: activeIdentity.identityId });
        }
        await refresh();
        await native.resolveProfileAction(command.requestId, '', null);
        await native.closeNativeConversation(`group:${command.targetId}`);
        const host = getNativeChatHostState();
        if (host.target?.conversationId === `group:${command.targetId}`) {
          finishNativeChatHostClose(host.target.conversationId, host.target.sessionId);
        }
        return;
      } else if (command.action === 'deleteContact') {
        if (!command.nativeCommitted) {
          if (native.deleteContactAndNotifyNative) {
            const deleted = await native.deleteContactAndNotifyNative(command.targetId);
            if (!deleted) throw new Error('Contact is no longer available');
          } else {
            const { deleteContact } = await import('@/services/messaging');
            await deleteContact(requireDb(db), command.targetId, instance ? {
              selfInstallationId: instance.installationId, discoveredPeers,
              selfIdentityId: activeIdentity?.identityId,
            } : undefined);
          }
        }
        await refresh();
        const pair = [activeIdentity.identityId, command.targetId].sort();
        await native.closeNativeConversation(`p2p:${pair[0]}:${pair[1]}`);
      } else if (command.action === 'addFriend') {
        if (!instance) throw new Error('App identity is not initialized');
        if (native.sendFriendRequestFromProfileNative) {
          const requested = await native.sendFriendRequestFromProfileNative(JSON.stringify({
            selfIdentityId: activeIdentity.identityId,
            peerIdentityId: command.targetId,
            publicKey: command.publicKey ?? '',
            encPublicKey: command.encPublicKey ?? '',
            nickname: command.name ?? command.targetId.slice(0, 8),
            installationId: discoveredPeers.find((peer) => peer.identityId === command.targetId)?.installationId ?? '',
          }));
          if (!requested) throw new Error('Could not send friend request');
        } else {
          const { sendFriendRequest, upsertDiscoveredContact } = await import('@/services/messaging');
          if (!await repo.getContactNative(command.targetId) && command.publicKey) await upsertDiscoveredContact(requireDb(db), {
            identityId: command.targetId, publicKey: command.publicKey, encPublicKey: command.encPublicKey,
            nickname: command.name ?? command.targetId.slice(0, 8), installationId: '',
          });
          await sendFriendRequest(requireDb(db), { identityId: command.targetId, selfIdentityId: activeIdentity.identityId,
            selfPublicKey: activeIdentity.publicKey, selfEncPublicKey: activeIdentity.encPublicKey,
            selfNickname: activeIdentity.nickname, selfInstallationId: instance.installationId, discoveredPeers });
        }
        await refresh();
      } else if (command.action === 'acceptFriend' || command.action === 'rejectFriend') {
        if (native.updateFriendRelationshipFromProfileNative) {
          const changed = await native.updateFriendRelationshipFromProfileNative(
            command.targetId,
            command.action === 'acceptFriend' ? 'accept' : 'reject',
          );
          if (!changed) throw new Error('Friend request is no longer available');
        } else {
          if (!instance) throw new Error('App identity is not initialized');
          const { acceptFriend, rejectFriend } = await import('@/services/messaging');
          if (command.action === 'acceptFriend') await acceptFriend(requireDb(db), { identityId: command.targetId,
            selfIdentityId: activeIdentity.identityId, selfPublicKey: activeIdentity.publicKey,
            selfEncPublicKey: activeIdentity.encPublicKey, selfNickname: activeIdentity.nickname,
            selfInstallationId: instance.installationId, discoveredPeers });
          else await rejectFriend(requireDb(db), { identityId: command.targetId, selfIdentityId: activeIdentity.identityId,
            selfInstallationId: instance.installationId, discoveredPeers });
          const { dismissActivityNoticesByKindKey } = await import('@/services/activity-notices');
          await dismissActivityNoticesByKindKey(requireDb(db), 'friend_incoming', command.targetId);
        }
        await refresh();
      } else if (command.action === 'joinGroup') {
        if (native.requestGroupJoinFromDiscoveryNative) {
          const requested = await native.requestGroupJoinFromDiscoveryNative(command.targetId);
          if (!requested) throw new Error('Group join request could not be queued.');
        } else {
          if (!instance) throw new Error('App identity is not initialized');
          const group = discoveredGroups.find((group) => group.groupId === command.targetId);
          if (!group) throw new Error('This group is no longer visible on the LAN');
          const { pickRandomJoinMember, requestGroupJoin } = await import('@/services/groups');
          const { clearRelationStub } = await import('@/services/relation-stubs');
          await clearRelationStub({ db: requireDb(db), selfIdentityId: activeIdentity.identityId,
            peerOrGroupId: command.targetId, relationType: 'group' }).catch(() => undefined);
          const pendingAt = await repo.getPendingLanActionCreatedAt(requireDb(db), 'group_join_request', command.targetId, true);
          if (pendingAt && Date.now() - pendingAt > 300_000) await repo.expirePendingGroupJoinRequests(requireDb(db), command.targetId);
          const target = pickRandomJoinMember({ group, discoveredPeers });
          if (!target) throw new Error('No online group member is available. Keep Discover on and try again.');
          await lanTransport.connectPeer(target.identityId, target.host, target.port).catch(() => undefined);
          await requestGroupJoin({ db: requireDb(db), selfIdentityId: activeIdentity.identityId,
            selfInstallationId: instance.installationId, selfPublicKey: activeIdentity.publicKey,
            selfEncPublicKey: activeIdentity.encPublicKey, selfNickname: activeIdentity.nickname,
            memberIdentityId: target.identityId, groupId: command.targetId, host: target.host, port: target.port, discoveredPeers });
        }
        await refresh();
      } else if (command.action === 'approveJoin' || command.action === 'denyJoin') {
        if (!instance || !command.peerIdentityId) throw new Error('Missing join request');
        if (native.resolveGroupJoinRequestNative) {
          await native.resolveGroupJoinRequestNative(command.targetId, command.peerIdentityId,
            command.action === 'approveJoin' ? 'approved' : 'denied');
        } else {
          const { approveGroupJoinRequest, denyGroupJoinRequest } = await import('@/services/groups');
          if (command.action === 'approveJoin') await approveGroupJoinRequest({ db: requireDb(db), groupId: command.targetId,
            requesterIdentityId: command.peerIdentityId, selfIdentityId: activeIdentity.identityId,
            selfPublicKey: activeIdentity.publicKey, selfNickname: activeIdentity.nickname,
            selfInstallationId: instance.installationId, discoveredPeers });
          else await denyGroupJoinRequest({ db: requireDb(db), groupId: command.targetId, requesterIdentityId: command.peerIdentityId,
            selfIdentityId: activeIdentity.identityId, selfInstallationId: instance.installationId, discoveredPeers });
          const { dismissActivityNoticesByKindKey } = await import('@/services/activity-notices');
          await dismissActivityNoticesByKindKey(requireDb(db), 'group_join_incoming', `${command.targetId}:${command.peerIdentityId}`);
        }
        await refresh();
      } else if (command.action === 'addMemberContact') {
        if (!command.peerIdentityId) throw new Error('Missing member');
        if (!instance) throw new Error('App identity is not initialized');
        if (native.sendFriendRequestFromProfileNative) {
          const requested = await native.sendFriendRequestFromProfileNative(JSON.stringify({
            selfIdentityId: activeIdentity.identityId,
            peerIdentityId: command.peerIdentityId,
            publicKey: command.publicKey ?? '',
            encPublicKey: command.encPublicKey ?? '',
            nickname: command.nickname ?? command.name ?? command.peerIdentityId.slice(0, 8),
            installationId: discoveredPeers.find((peer) => peer.identityId === command.peerIdentityId)?.installationId ?? '',
          }));
          if (!requested) throw new Error('Could not send friend request');
        } else {
          const { upsertDiscoveredContact, sendFriendRequest } = await import('@/services/messaging');
          await upsertDiscoveredContact(requireDb(db), { identityId: command.peerIdentityId, publicKey: command.publicKey ?? '',
            encPublicKey: command.encPublicKey ?? '', nickname: command.nickname ?? command.peerIdentityId.slice(0, 8),
            installationId: discoveredPeers.find((peer) => peer.identityId === command.peerIdentityId)?.installationId ?? '' });
          await sendFriendRequest(requireDb(db), { identityId: command.peerIdentityId, selfIdentityId: activeIdentity.identityId,
            selfPublicKey: activeIdentity.publicKey, selfEncPublicKey: activeIdentity.encPublicKey,
            selfNickname: activeIdentity.nickname, selfInstallationId: instance.installationId, discoveredPeers });
        }
        await refresh();
      } else if (command.action === 'members') {
        openGroupMembers(command.targetId);
      } else if (command.action === 'rename') {
        const nickname = command.nickname?.trim().slice(0, 40);
        if (!nickname) throw new Error('Enter a nickname');
        if (native.renameOwnGroupMemberAndBroadcast) {
          await native.renameOwnGroupMemberAndBroadcast(command.targetId, nickname);
        } else {
          await repo.setGroupMemberNickname(requireDb(db), command.targetId, activeIdentity.identityId, nickname);
          const { sendSystemToPeer } = await import('@/services/lan-system');
          const { SYS } = await import('@/services/system-protocol');
          const roster = await repo.listGroupMembers(requireDb(db), command.targetId);
          await Promise.allSettled(roster.filter((member) => member.identityId !== activeIdentity.identityId).map(async (member) => {
            const key = member.encPublicKey || contacts.find((contact) => contact.identityId === member.identityId)?.encPublicKey;
            if (!key || !instance) return;
            await sendSystemToPeer({ db: requireDb(db), selfIdentityId: activeIdentity.identityId, selfInstallationId: instance.installationId,
              peerIdentityId: member.identityId, recipientEncPublicKey: key, requireEncrypted: true,
              prefix: SYS.groupMemberNicknameUpdate, body: { groupId: command.targetId, identityId: activeIdentity.identityId, nickname } });
          }));
        }
        await refresh();
      } else throw new Error('Unsupported profile action');
      await native.resolveProfileAction(command.requestId, value, null);
    } catch (error) {
      await native.resolveProfileAction(command.requestId, null, error instanceof Error ? error.message : String(error));
    }
  }, [activeIdentity, contacts, db, discoveredPeers, discoveredGroups, instance, refresh]);
}
