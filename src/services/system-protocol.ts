/** In-band LAN system payloads carried in messageType=system ciphertext. */

export const SYS = {
  friendRequest: 'qc:friend_request:',
  friendAccept: 'qc:friend_accept:',
  friendReject: 'qc:friend_reject:',
  friendAcceptAck: 'qc:friend_accept_ack:',
  friendDelete: 'qc:friend_delete:',
  groupInvite: 'qc:group_invite:',
  /** User-visible invite link in 1:1 / group chat (body = GroupDiscoverPayload JSON). */
  groupInviteLink: 'qc:group_invite_link:',
  /** User-visible shared profile / plaza card carried as ordinary chat text. */
  profileShareLink: 'qc:profile_share_link:',
  groupAnnounce: 'qc:group_announce:',
  groupJoinRequest: 'qc:group_join_request:',
  groupJoinPending: 'qc:group_join_pending:',
  groupJoinResolved: 'qc:group_join_resolved:',
  groupSyncRequest: 'qc:group_sync_request:',
  groupLeave: 'qc:group_leave:',
  groupGrantRequest: 'qc:group_grant_request:',
  groupGrantResponse: 'qc:group_grant_response:',
  nicknameUpdate: 'qc:nickname_update:',
  groupMemberNicknameUpdate: 'qc:group_member_nickname_update:',
  reject: 'qc:reject:',
  ackRequest: 'qc:ack_request:',
  bdRound1: 'qc:bd_round1:',
  bdRound2: 'qc:bd_round2:',
  bdCommit: 'qc:bd_commit:',
  keyRestoreRequest: 'qc:key_restore_request:',
  keyRestoreResponse: 'qc:key_restore_response:',
  // agent.14 §7.4 step 1: hold-key / identity challenge gating key_restore_response.
  holdKeyChallenge: 'qc:hold_key_challenge:',
  holdKeyResponse: 'qc:hold_key_response:',
  viewSyncRoot: 'qc:view_sync_root:',
  viewSyncBuckets: 'qc:view_sync_buckets:',
  viewSyncPull: 'qc:view_sync_pull:',
  viewSyncPush: 'qc:view_sync_push:',
  /** Encrypted device migration (DH + AES-GCM). */
  migHello: 'qc:mig_hello:',
  migHelloAck: 'qc:mig_hello_ack:',
  migConfirmReq: 'qc:mig_confirm_req:',
  migConfirmAck: 'qc:mig_confirm_ack:',
  migReady: 'qc:mig_ready:',
  migImported: 'qc:mig_imported:',
  migRetired: 'qc:mig_retired:',
  migAbort: 'qc:mig_abort:',
} as const;

export function encodeSystemPayload(prefix: string, body: unknown): string {
  return `${prefix}${JSON.stringify(body)}`;
}

export function parseSystemPayload<T>(ciphertext: string, prefix: string): T | null {
  if (!ciphertext.startsWith(prefix)) return null;
  try {
    return JSON.parse(ciphertext.slice(prefix.length)) as T;
  } catch {
    return null;
  }
}
