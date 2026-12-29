/**
 * Shared group-layer wire helpers (local DB storage + LAN envelope ciphertext).
 */

export type StoredGroupCipher = {
  layer: string;
  generationId?: string;
  groupSeq?: number;
};

/** Pack generation metadata with the group-layer ciphertext for LAN / DB. */
export function packStoredGroupCipher(params: {
  groupLayerCiphertext: string;
  generationId: string;
  groupSeq: number;
}): string {
  return JSON.stringify({
    v: 2,
    generationId: params.generationId,
    groupSeq: params.groupSeq,
    c: params.groupLayerCiphertext,
  });
}

export function parseStoredGroupCipher(raw: string): StoredGroupCipher {
  if (raw.startsWith('{')) {
    try {
      const j = JSON.parse(raw) as {
        v?: number;
        c?: string;
        generationId?: string;
        groupSeq?: number;
      };
      if (j.v === 2 && typeof j.c === 'string') {
        return {
          layer: j.c,
          generationId: j.generationId,
          groupSeq: typeof j.groupSeq === 'number' ? j.groupSeq : undefined,
        };
      }
    } catch {
      // fall through
    }
  }
  return { layer: raw };
}
