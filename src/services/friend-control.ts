/**
 * SEC-01: canonical string signed for a `friend_delete` control message.
 *
 * The deleter signs this with their identity private key; the recipient
 * verifies the signature against the deleter's identity public key (and that
 * the key hashes to the claimed identityId) before acting on the delete.
 * Keeping the format in one place guarantees signer and verifier agree.
 */
export function canonicalFriendDelete(deleterIdentityId: string, deletedAt: number): string {
  return `friend_delete|${deleterIdentityId}|${deletedAt}`;
}
