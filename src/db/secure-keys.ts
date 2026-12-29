import * as SecureStore from 'expo-secure-store';
import { Platform } from 'react-native';
import { LanTransportNative } from 'lan-transport';
import { signMessage } from '@/utils/crypto';

const PRIVATE_KEY_PREFIX = 'identity.private.';
const ENC_PRIVATE_KEY_PREFIX = 'identity.enc.private.';
const GROUP_ROOT_PRIVATE_KEY_PREFIX = 'group.root.private.';
/** Per-member group grant keypair (agent.13) — independent of personal identity keys. */
const GROUP_GRANT_PRIVATE_KEY_PREFIX = 'group.grant.private.';
const GROUP_GRANT_PUBLIC_KEY_PREFIX = 'group.grant.public.';
const legacyCleanupComplete = new Set<string>();

async function cleanupLegacySecret(key: string): Promise<void> {
  if (legacyCleanupComplete.has(key)) return;
  try {
    await SecureStore.deleteItemAsync(key);
    legacyCleanupComplete.add(key);
  } catch {
    // The native vault remains authoritative even when legacy cleanup fails.
  }
}

async function saveSecret(key: string, value: string): Promise<void> {
  if (Platform.OS === 'android') {
    await LanTransportNative!.storeIdentitySecret(key, value);
    // Android's AES-GCM Keystore vault is authoritative; do not retain another
    // plaintext-exportable copy in Expo SecureStore after the native write.
    await cleanupLegacySecret(key);
    return;
  }
  await SecureStore.setItemAsync(key, value, { keychainAccessible: SecureStore.WHEN_UNLOCKED_THIS_DEVICE_ONLY });
}

async function loadSecret(key: string): Promise<string | null> {
  if (Platform.OS === 'android') {
    const native = await LanTransportNative!.loadIdentitySecret(key);
    if (native !== null) {
      await cleanupLegacySecret(key);
      return native;
    }
    const legacy = await SecureStore.getItemAsync(key);
    if (legacy !== null) {
      await LanTransportNative!.storeIdentitySecret(key, legacy);
      await cleanupLegacySecret(key);
    }
    return legacy;
  }
  return SecureStore.getItemAsync(key);
}

/** Read the migration's vault payload in one Android bridge call. Legacy Expo SecureStore entries are adopted only when missing from the vault. */
export async function loadSecretBatchForMigration(names: string[]): Promise<Record<string, string>> {
  const unique = [...new Set(names)].filter((name) => name.trim().length > 0);
  if (unique.length > 20_000) throw new Error('Too many migration secrets');
  if (Platform.OS !== 'android') {
    const pairs = await Promise.all(unique.map(async (name) => [name, await loadSecret(name)] as const));
    return Object.fromEntries(pairs.flatMap(([name, value]) => value === null ? [] : [[name, value]]));
  }

  const values = JSON.parse(await LanTransportNative!.loadIdentitySecrets(JSON.stringify(unique))) as Record<string, string>;
  // Preserve loadSecret's migration invariant: once the vault value is
  // authoritative, remove any duplicate Expo SecureStore copy as well.
  await Promise.all(Object.keys(values).map(cleanupLegacySecret));
  const missing = unique.filter((name) => typeof values[name] !== 'string');
  const legacyPairs = await Promise.all(missing.map(async (name) => [name, await SecureStore.getItemAsync(name)] as const));
  const legacyEntries = legacyPairs.flatMap(([name, value]) => value === null ? [] : [{ name, value }]);
  if (legacyEntries.length) {
    await LanTransportNative!.storeIdentitySecrets(JSON.stringify(legacyEntries));
    await Promise.all(legacyEntries.map(({ name }) => cleanupLegacySecret(name)));
    for (const { name, value } of legacyEntries) values[name] = value;
  }
  return values;
}

async function deleteSecret(key: string): Promise<void> {
  if (Platform.OS === 'android') await LanTransportNative!.deleteIdentitySecret(key);
  await SecureStore.deleteItemAsync(key);
}

/** Import migration-owned secrets through one native bridge call on Android. */
export async function saveImportedSecrets(params: {
  identities: Array<{ identityId: string; privateKey?: string; encPrivateKey?: string }>;
  groups: Array<{
    groupId: string;
    rootPrivateKey?: string | null;
    grantPrivateKey?: string | null;
    grantPublicKey?: string | null;
    initKey?: { generationId: string; initKeyHex: string } | null;
  }>;
  fileContentKeys: Array<{ fileId: string; contentKey: string }>;
}): Promise<void> {
  const entries: Array<{ name: string; value: string }> = [];
  for (const identity of params.identities) {
    if (identity.privateKey) entries.push({ name: `${PRIVATE_KEY_PREFIX}${identity.identityId}`, value: identity.privateKey });
    if (identity.encPrivateKey) entries.push({ name: `${ENC_PRIVATE_KEY_PREFIX}${identity.identityId}`, value: identity.encPrivateKey });
  }
  for (const group of params.groups) {
    if (group.rootPrivateKey) entries.push({ name: `${GROUP_ROOT_PRIVATE_KEY_PREFIX}${group.groupId}`, value: group.rootPrivateKey });
    if (group.grantPrivateKey && group.grantPublicKey) {
      entries.push({ name: `${GROUP_GRANT_PRIVATE_KEY_PREFIX}${group.groupId}`, value: group.grantPrivateKey });
      entries.push({ name: `${GROUP_GRANT_PUBLIC_KEY_PREFIX}${group.groupId}`, value: group.grantPublicKey });
    }
    if (group.initKey) entries.push({ name: `group.init.${group.groupId}`, value: JSON.stringify(group.initKey) });
  }
  for (const key of params.fileContentKeys) entries.push({ name: `file.content.${key.fileId}`, value: key.contentKey });
  if (!entries.length) return;

  if (Platform.OS === 'android') {
    await LanTransportNative!.storeIdentitySecrets(JSON.stringify(entries));
    await Promise.all(entries.map((entry) => cleanupLegacySecret(entry.name)));
    return;
  }
  for (const entry of entries) await saveSecret(entry.name, entry.value);
}

/** Migrate a legacy Expo SecureStore secret into the Android Keystore vault without returning it. */
export async function ensureIdentitySecretAvailable(key: string): Promise<boolean> {
  if (Platform.OS === 'android') {
    const available = await LanTransportNative!.hasIdentitySecret(key);
    if (available) {
      await cleanupLegacySecret(key);
      return true;
    }
    const legacy = await SecureStore.getItemAsync(key);
    if (legacy === null) return false;
    await LanTransportNative!.storeIdentitySecret(key, legacy);
    await cleanupLegacySecret(key);
    return true;
  }
  return (await SecureStore.getItemAsync(key)) !== null;
}

export function hasEncPrivateKey(identityId: string): Promise<boolean> {
  return ensureIdentitySecretAvailable(`${ENC_PRIVATE_KEY_PREFIX}${identityId}`);
}

export function ensureIdentitySigningKeyAvailable(identityId: string): Promise<boolean> {
  return ensureIdentitySecretAvailable(`${PRIVATE_KEY_PREFIX}${identityId}`);
}

export async function savePrivateKey(identityId: string, privateKey: string): Promise<void> {
  await saveSecret(`${PRIVATE_KEY_PREFIX}${identityId}`, privateKey);
}

export async function loadPrivateKey(identityId: string): Promise<string | null> {
  return loadSecret(`${PRIVATE_KEY_PREFIX}${identityId}`);
}

export async function deletePrivateKey(identityId: string): Promise<void> {
  await deleteSecret(`${PRIVATE_KEY_PREFIX}${identityId}`);
}

export async function saveEncPrivateKey(identityId: string, privateKey: string): Promise<void> {
  await saveSecret(`${ENC_PRIVATE_KEY_PREFIX}${identityId}`, privateKey);
}

export async function loadEncPrivateKey(identityId: string): Promise<string | null> {
  return loadSecret(`${ENC_PRIVATE_KEY_PREFIX}${identityId}`);
}

export async function deleteEncPrivateKey(identityId: string): Promise<void> {
  await deleteSecret(`${ENC_PRIVATE_KEY_PREFIX}${identityId}`);
}

/** Batch-remove both Android vault keys for an archived identity; keep legacy SecureStore cleanup. */
export async function deleteIdentityKeyMaterial(identityId: string): Promise<void> {
  if (Platform.OS === 'android') {
    await LanTransportNative!.deleteIdentityKeyMaterial(identityId);
    await deleteLegacyIdentityKeyMaterial(identityId);
    return;
  }
  await Promise.allSettled([deletePrivateKey(identityId), deleteEncPrivateKey(identityId)]);
}

/** Remove only legacy Expo SecureStore copies after native identity archival already wiped the vault keys. */
export async function deleteLegacyIdentityKeyMaterial(identityId: string): Promise<void> {
  await Promise.allSettled([
    SecureStore.deleteItemAsync(`${PRIVATE_KEY_PREFIX}${identityId}`),
    SecureStore.deleteItemAsync(`${ENC_PRIVATE_KEY_PREFIX}${identityId}`),
  ]);
}

/** Sign with the native Android vault key after one-time SecureStore import. */
export async function signWithIdentityKey(identityId: string, message: string): Promise<string> {
  if (Platform.OS === 'android') {
    const available = await ensureIdentitySigningKeyAvailable(identityId);
    if (!available) throw new Error('Missing private key for active identity');
    return LanTransportNative!.signStoredIdentityMessage(identityId, message);
  }
  const privateKey = await loadPrivateKey(identityId);
  if (!privateKey) throw new Error('Missing private key for active identity');
  return signMessage(message, privateKey);
}

/** Generate both identity keypairs inside the Android native keystore boundary. */
export async function createNativeIdentityKeyMaterial(): Promise<{
  identityId: string;
  publicKey: string;
  encPublicKey: string;
} | null> {
  if (Platform.OS !== 'android') return null;
  return LanTransportNative!.createIdentityKeyMaterial();
}

export async function createNativeIdentityEncKeyMaterial(identityId: string): Promise<{ publicKey: string } | null> {
  if (Platform.OS !== 'android') return null;
  return LanTransportNative!.createIdentityEncKeyMaterial(identityId);
}

/** Open one-shot identity envelopes without returning the Android X25519 key to JS. */
export async function openIdentityPrekey(identityId: string, ephemeral: string, sealed: string, aad = ''): Promise<string> {
  if (Platform.OS === 'android') {
    const available = await hasEncPrivateKey(identityId);
    if (!available) throw new Error('Missing encryption private key for active identity');
    return LanTransportNative!.openStoredIdentityPrekey(identityId, ephemeral, sealed, aad);
  }
  const privateKey = await loadEncPrivateKey(identityId);
  if (!privateKey) throw new Error('Missing encryption private key for active identity');
  const { openFromEncPrivateKey } = await import('@/utils/aead');
  return openFromEncPrivateKey({ recipientEncPrivateKey: privateKey, ephPublicKey: ephemeral, sealed, aad });
}

export async function signWithStoredSecret(name: string, message: string): Promise<string> {
  if (Platform.OS === 'android') {
    const available = await ensureIdentitySecretAvailable(name);
    if (!available) throw new Error('Stored signing key unavailable');
    return LanTransportNative!.signStoredIdentitySecret(name, message);
  }
  const privateKey = await loadSecret(name);
  if (!privateKey) throw new Error('Stored signing key unavailable');
  return signMessage(message, privateKey);
}

export function signWithGroupRootKey(groupId: string, message: string): Promise<string> {
  return signWithStoredSecret(`${GROUP_ROOT_PRIVATE_KEY_PREFIX}${groupId}`, message);
}

export function signWithGroupGrantKey(groupId: string, message: string): Promise<string> {
  return signWithStoredSecret(`${GROUP_GRANT_PRIVATE_KEY_PREFIX}${groupId}`, message);
}

export async function createGroupRootMaterial(payload: string): Promise<{
  keyHandle: string;
  publicKey: string;
  signature: string;
} | null> {
  if (Platform.OS !== 'android') return null;
  return LanTransportNative!.createGroupRootMaterial(payload);
}

export async function adoptGroupRootKey(keyHandle: string, groupId: string): Promise<boolean> {
  if (Platform.OS !== 'android') return false;
  await LanTransportNative!.adoptGroupRootKey(keyHandle, groupId);
  return true;
}

export async function createNativeGroupGrantKeyPair(groupId: string): Promise<{ publicKey: string } | null> {
  if (Platform.OS !== 'android') return null;
  return LanTransportNative!.createGroupGrantKeyPair(groupId);
}

/**
 * group_root_private_key (agent.14 §4.1–4.2): only the creator ever holds this.
 * It signs the chain-root grant link and is destroyed on leave, same as other
 * group secrets (non-exportable Keystore/Keychain entry deletion).
 */
export async function saveGroupRootPrivateKey(groupId: string, privateKey: string): Promise<void> {
  await saveSecret(`${GROUP_ROOT_PRIVATE_KEY_PREFIX}${groupId}`, privateKey);
}

export async function loadGroupRootPrivateKey(groupId: string): Promise<string | null> {
  return loadSecret(`${GROUP_ROOT_PRIVATE_KEY_PREFIX}${groupId}`);
}

export async function deleteGroupRootPrivateKey(groupId: string): Promise<void> {
  await deleteSecret(`${GROUP_ROOT_PRIVATE_KEY_PREFIX}${groupId}`);
}

/**
 * Member grant keypair for one group. Used only to Sign/Verify grant-chain links
 * and leave notices — never personal identity keys. Destroyed on leave.
 */
export async function saveGroupGrantKeyPair(
  groupId: string,
  pair: { privateKey: string; publicKey: string }
): Promise<void> {
  await saveSecret(`${GROUP_GRANT_PRIVATE_KEY_PREFIX}${groupId}`, pair.privateKey);
  await saveSecret(`${GROUP_GRANT_PUBLIC_KEY_PREFIX}${groupId}`, pair.publicKey);
}

export async function loadGroupGrantPrivateKey(groupId: string): Promise<string | null> {
  return loadSecret(`${GROUP_GRANT_PRIVATE_KEY_PREFIX}${groupId}`);
}

export function hasGroupGrantPrivateKey(groupId: string): Promise<boolean> {
  return ensureIdentitySecretAvailable(`${GROUP_GRANT_PRIVATE_KEY_PREFIX}${groupId}`);
}

export async function loadGroupGrantPublicKey(groupId: string): Promise<string | null> {
  return loadSecret(`${GROUP_GRANT_PUBLIC_KEY_PREFIX}${groupId}`);
}

export async function deleteGroupGrantKeyPair(groupId: string): Promise<void> {
  await deleteSecret(`${GROUP_GRANT_PRIVATE_KEY_PREFIX}${groupId}`);
  await deleteSecret(`${GROUP_GRANT_PUBLIC_KEY_PREFIX}${groupId}`);
}

/** BD-committed group_init_key (one active generation per group). */
const GROUP_INIT_KEY_PREFIX = 'group.init.';

export async function saveGroupInitKey(
  groupId: string,
  generationId: string,
  initKeyHex: string
): Promise<void> {
  await saveSecret(`${GROUP_INIT_KEY_PREFIX}${groupId}`, JSON.stringify({ generationId, initKeyHex }));
}

export async function loadGroupInitKey(
  groupId: string
): Promise<{ generationId: string; initKeyHex: string } | null> {
  const raw = await loadSecret(`${GROUP_INIT_KEY_PREFIX}${groupId}`);
  if (!raw) return null;
  try {
    const j = JSON.parse(raw) as { generationId?: string; initKeyHex?: string };
    if (j.generationId && j.initKeyHex) return { generationId: j.generationId, initKeyHex: j.initKeyHex };
  } catch {
    // ignore
  }
  return null;
}

export async function deleteGroupInitKey(groupId: string): Promise<void> {
  await deleteSecret(`${GROUP_INIT_KEY_PREFIX}${groupId}`);
}

/** Per-file content AES key (QR / announce); never put on LAN file_request. */
const FILE_CONTENT_KEY_PREFIX = 'file.content.';

export async function saveFileContentKey(fileId: string, contentKeyHex: string): Promise<void> {
  await saveSecret(`${FILE_CONTENT_KEY_PREFIX}${fileId}`, contentKeyHex);
}

export async function loadFileContentKey(fileId: string): Promise<string | null> {
  return loadSecret(`${FILE_CONTENT_KEY_PREFIX}${fileId}`);
}

export async function deleteFileContentKey(fileId: string): Promise<void> {
  await deleteSecret(`${FILE_CONTENT_KEY_PREFIX}${fileId}`);
}
