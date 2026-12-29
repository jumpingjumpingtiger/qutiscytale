/**
 * agent.14 remaining stack — reject stubs, sessions, BD, view sync, fanout.
 * Phase 2 completes the design beyond Phase 1 AEAD bodies.
 */

export type RejectReasonCode =
  | 'expired'
  | 'not_friend'
  | 'blocked'
  | 'left_group'
  | 'not_member'
  | 'generation_mismatch'
  | 'decode_failed'
  | 'auth_failed'
  | 'duplicate'
  | 'busy_or_rate_limited';

export type DeliveryRecipientStatus =
  | 'pending'
  | 'sent'
  | 'descriptor_received'
  | 'received'
  | 'delivered'
  | 'rejected'
  | 'paused'
  | 'failed_give_up_for_now';

export type GroupMemberViewStatus = 'active' | 'left';

export interface RelationStub {
  stubHash: string;
  relationType: 'friend' | 'group';
  peerOrGroupId: string;
  createdAt: number;
}

export interface MessageDelivery {
  messageId: string;
  recipientIdentityId: string;
  status: DeliveryRecipientStatus;
  reasonCode: RejectReasonCode | null;
  attemptCount: number;
  lastAttemptAt: number | null;
  /** When the next flush may try this row (exponential backoff). */
  nextAttemptAt: number | null;
  /** Cross-generation optional resend; does not expand recipient list. */
  backfill: boolean;
  /** Stable per-recipient ratchet envelope; ordinary retries replay verbatim. */
  sealedCiphertext?: string | null;
  /** Opaque ACK lookup key derived from this recipient's sealed envelope. */
  receiptToken?: string | null;
  createdAt: number;
}

export interface GroupViewRecord {
  groupId: string;
  memberId: string;
  status: GroupMemberViewStatus;
  grantChainDigest: string;
  /** Serialized GrantChain (JSON) proving memberId's join path to the group root. */
  grantChainJson: string;
  leaveTombstoneFp: string | null;
  eventTime: number;
  signature: string;
  signerIdentity: string;
}

export interface GroupCryptoMeta {
  groupId: string;
  committedGenerationId: string;
  heldGenerationId: string | null;
  groupMergleRoot: string | null;
}
