import * as ExpoCrypto from 'expo-crypto';

type RandomCrypto = {
  getRandomValues: <T extends ArrayBufferView>(array: T) => T;
};

/**
 * React Native / Hermes does not provide WebCrypto by default.
 * @noble/ed25519 reads globalThis.crypto.getRandomValues during keygen.
 */
export function installCryptoPolyfill() {
  const root = globalThis as typeof globalThis & { crypto?: RandomCrypto };
  const existing = (root as { crypto?: Partial<RandomCrypto> }).crypto;

  if (!existing || typeof existing.getRandomValues !== 'function') {
    (root as { crypto: RandomCrypto }).crypto = {
      getRandomValues: <T extends ArrayBufferView>(typedArray: T): T =>
        ExpoCrypto.getRandomValues(typedArray as never) as T,
    };
  }
}

installCryptoPolyfill();
