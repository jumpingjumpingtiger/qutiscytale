import * as Application from 'expo-application';
import type { SQLiteDatabase } from 'expo-sqlite';
import { Platform } from 'react-native';

import { repo } from '@/db/repository';
import {
  deleteIdentityKeyMaterial,
  createNativeIdentityEncKeyMaterial,
  hasEncPrivateKey,
  saveEncPrivateKey,
  savePrivateKey,
} from '@/db/secure-keys';
import { DEFAULT_AVATAR_ID, normalizeAvatarId, type AvatarId } from '@/constants/avatars';
import type { AppInstance, Identity } from '@/types/models';
import { generateX25519KeyPair } from '@/utils/aead';
import { deriveIdentityId, generateKeyPair } from '@/utils/crypto';
import { createInstallationId } from '@/utils/ids';

const ACTIVE_IDENTITY_KEY = 'activeIdentityId';

export async function ensureAppInstance(db: SQLiteDatabase): Promise<AppInstance> {
  if (Platform.OS === 'android') {
    const native = await repo.ensureAppInstanceNative(Application.nativeApplicationVersion ?? '1.0.0');
    if (!native) throw new Error('Android native app-instance bootstrap did not return a committed instance.');
    return native;
  }
  const existing = await repo.getAppInstance(db);
  if (existing) {
    return existing;
  }

  const instance: AppInstance = {
    installationId: await createInstallationId(),
    instanceName: 'This device',
    currentLanSessionId: null,
    currentIp: null,
    appVersion: Application.nativeApplicationVersion ?? '1.0.0',
  };
  await repo.upsertAppInstance(db, instance);
  return instance;
}

/** Ensure identity has X25519 enc keys (agent.14); backfills older identities. */
export async function ensureIdentityEncKeys(
  db: SQLiteDatabase,
  identity: Identity
): Promise<Identity> {
  const existingPriv = await hasEncPrivateKey(identity.identityId);
  if (identity.encPublicKey && existingPriv) {
    return identity;
  }
  const nativeEnc = Platform.OS === 'android'
    ? await createNativeIdentityEncKeyMaterial(identity.identityId)
    : null;
  if (Platform.OS === 'android' && !nativeEnc) {
    throw new Error('Android native identity key vault did not create the encryption key.');
  }
  const enc = nativeEnc ? null : await generateX25519KeyPair();
  if (enc) await saveEncPrivateKey(identity.identityId, enc.privateKey);
  const next: Identity = { ...identity, encPublicKey: nativeEnc?.publicKey ?? enc!.publicKey };
  await repo.insertIdentity(db, next);
  return next;
}

export async function createIdentity(
  db: SQLiteDatabase,
  nickname: string,
  avatarId: AvatarId = DEFAULT_AVATAR_ID,
  migrationBootstrap = false,
  activate = true,
): Promise<Identity> {
  if (Platform.OS === 'android') {
    const createdAt = Date.now();
    if (!activate) {
      return repo.createInactiveIdentityNative(nickname.trim() || 'Anonymous', normalizeAvatarId(avatarId), createdAt);
    }
    const nativeBootstrap = migrationBootstrap
      ? await repo.createMigrationBootstrapIdentityNative(nickname.trim() || 'Anonymous', normalizeAvatarId(avatarId), createdAt)
      : null;
    const native = nativeBootstrap ?? await repo.createIdentityAndActivateNative(
      nickname.trim() || 'Anonymous', normalizeAvatarId(avatarId), createdAt,
    );
    if (!native) throw new Error('Android native identity creation did not return a committed identity.');
    if (native.previousIdentityId && native.previousIdentityId !== native.identity.identityId) {
      const { clearGroupPeerSessions } = await import('@/services/group-peer-session');
      clearGroupPeerSessions();
    }
    return native.identity;
  }
  const previousIdentityId = await repo.getSetting(db, ACTIVE_IDENTITY_KEY);
  const { publicKey, privateKey } = await generateKeyPair();
  const enc = await generateX25519KeyPair();
  const identityId = deriveIdentityId(publicKey);
  const identity: Identity = {
    identityId,
    publicKey,
    encPublicKey: enc.publicKey,
    nickname: nickname.trim() || 'Anonymous',
    avatarId: normalizeAvatarId(avatarId),
    createdAt: Date.now(),
    status: 'active',
  };
  await repo.insertIdentity(db, identity);
  await savePrivateKey(identityId, privateKey);
  await saveEncPrivateKey(identityId, enc.privateKey);
  if (activate) await repo.setSetting(db, ACTIVE_IDENTITY_KEY, identityId);
  if (activate && migrationBootstrap) await repo.setActiveIdentityAsMigrationBootstrap(db);
  if (activate && previousIdentityId && previousIdentityId !== identityId) {
    const { clearGroupPeerSessions } = await import('@/services/group-peer-session');
    clearGroupPeerSessions();
  }
  return identity;
}

export async function listIdentities(db: SQLiteDatabase): Promise<Identity[]> {
  return repo.listIdentities(db);
}

export async function getActiveIdentityId(db: SQLiteDatabase): Promise<string | null> {
  return repo.getSetting(db, ACTIVE_IDENTITY_KEY);
}

export async function setActiveIdentity(
  db: SQLiteDatabase,
  identityId: string
): Promise<void> {
  const nativeResult = Platform.OS === 'android' ? await repo.activateIdentityNative(db, identityId) : null;
  let previousIdentityId = nativeResult?.previousIdentityId ?? null;
  if (!nativeResult) {
    previousIdentityId = await repo.getSetting(db, ACTIVE_IDENTITY_KEY);
    const identity = await repo.getIdentity(db, identityId);
    if (!identity || identity.status !== 'active') {
      throw new Error('Identity is not available on this device');
    }
    await repo.setSetting(db, ACTIVE_IDENTITY_KEY, identityId);
  }
  if (previousIdentityId && previousIdentityId !== identityId) {
    // Pairwise group roots and pending DH ephemerals belong to an active
    // identity. Drop them when switching owners; they are never persisted.
    const { clearGroupPeerSessions } = await import('@/services/group-peer-session');
    clearGroupPeerSessions();
  }
}

export async function getActiveIdentity(db: SQLiteDatabase): Promise<Identity | null> {
  const native = await repo.getActiveIdentityWithEncKey();
  if (native !== undefined) return native;
  const id = await getActiveIdentityId(db);
  if (!id) return null;
  const identity = await repo.getIdentity(db, id);
  if (!identity || identity.status !== 'active') return null;
  return ensureIdentityEncKeys(db, identity);
}

export async function renameIdentity(
  db: SQLiteDatabase,
  identityId: string,
  nickname: string
): Promise<Identity> {
  const trimmed = nickname.trim();
  if (!trimmed) {
    throw new Error('Nickname cannot be empty');
  }
  if (Platform.OS === 'android') {
    const native = await repo.updateIdentityProfileNative(identityId, 'nickname', trimmed);
    if (!native) throw new Error('Identity not found');
    return native;
  }
  const existing = await repo.getIdentity(db, identityId);
  if (!existing || existing.status !== 'active') {
    throw new Error('Identity not found');
  }
  await repo.updateIdentityNickname(db, identityId, trimmed);
  return { ...existing, nickname: trimmed };
}

export async function setIdentityAvatar(
  db: SQLiteDatabase,
  identityId: string,
  avatarId: AvatarId | number
): Promise<Identity> {
  const next = normalizeAvatarId(avatarId);
  if (Platform.OS === 'android') {
    const native = await repo.updateIdentityProfileNative(identityId, 'avatar', String(next));
    if (!native) throw new Error('Identity not found');
    return native;
  }
  const existing = await repo.getIdentity(db, identityId);
  if (!existing || existing.status !== 'active') {
    throw new Error('Identity not found');
  }
  await repo.updateIdentityAvatar(db, identityId, next);
  return { ...existing, avatarId: next };
}

/** Soft-delete: archive row + wipe private key. Switches active identity if needed. */
export async function deleteIdentity(
  db: SQLiteDatabase,
  identityId: string
): Promise<void> {
  if (Platform.OS === 'android') {
    // Android archive now removes both native-vault keys and any legacy
    // SecureStore copies after its SQLite transaction commits.
    await repo.archiveIdentity(db, identityId);
    return;
  }

  const identities = await listIdentities(db);
  const target = identities.find((i) => i.identityId === identityId);
  if (!target) {
    throw new Error('Identity not found');
  }
  if (identities.length <= 1) {
    throw new Error('Keep at least one identity');
  }

  await repo.setIdentityStatus(db, identityId, 'archived');
  await deleteIdentityKeyMaterial(identityId).catch(() => undefined);

  const activeId = await getActiveIdentityId(db);
  if (activeId === identityId) {
    const next = identities.find((i) => i.identityId !== identityId);
    if (next) {
      await setActiveIdentity(db, next.identityId);
    }
  }
}
