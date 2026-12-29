/** Public, anonymous application payload. No identity/public key/device ID on wire. */
export type PlazaInfo = { plazaId: string; name: string };
export type PlazaFile = {
  name: string; mime: string; size: number; hash: string;
  width?: number; height?: number;
};
export type PlazaQuote = { messageId: string; nickname: string; preview: string };
type PlazaPacketBase = {
  v: 1; plazaId: string; name: string; nickname: string; timestamp: number;
};
export type PlazaPacket = PlazaPacketBase & {
  type: 'advert' | 'message';
  messageId: string;
  text: string; file?: PlazaFile; quote?: PlazaQuote;
};
export type PlazaLikePacket = PlazaPacketBase & {
  type: 'like'; likeId: string; targetMessageId: string;
};
export type PlazaInboundPacket = PlazaPacket | PlazaLikePacket;
export const PLAZA_MAX_FILE_BYTES = 16 * 1024 * 1024;
const ID = /^[a-f0-9]{32}$/;
export function validPlazaInfo(value: unknown): value is PlazaInfo {
  const p = value as PlazaInfo | null;
  return !!p && typeof p.plazaId === 'string' && ID.test(p.plazaId) &&
    typeof p.name === 'string' && p.name.trim().length > 0 && p.name.length <= 80;
}
export function parsePlazaPacket(json: string, allowHistorical = false): PlazaInboundPacket | null {
  try {
    if (json.length > 32 * 1024) return null;
    const p = JSON.parse(json) as Record<string, unknown>;
    const baseAllowed = new Set(['v', 'type', 'plazaId', 'name', 'nickname', 'timestamp']);
    if (!p || p.v !== 1 || typeof p.nickname !== 'string' || !p.nickname.trim() || p.nickname.length > 40 ||
        !Number.isSafeInteger(p.timestamp) || (p.timestamp as number) <= 0 || (!allowHistorical && Math.abs(Date.now() - (p.timestamp as number)) > 180_000) ||
        !validPlazaInfo({ plazaId: p.plazaId, name: p.name })) return null;
    if (p.type === 'like') {
      const allowed = new Set([...baseAllowed, 'likeId', 'targetMessageId']);
      if (Object.keys(p).some((key) => !allowed.has(key)) || typeof p.likeId !== 'string' || !ID.test(p.likeId) ||
          typeof p.targetMessageId !== 'string' || !ID.test(p.targetMessageId)) return null;
      return p as PlazaLikePacket;
    }
    const allowed = new Set([...baseAllowed, 'messageId', 'text', 'file', 'quote']);
    if (Object.keys(p).some((key) => !allowed.has(key)) || !['advert', 'message'].includes(String(p.type)) ||
        typeof p.messageId !== 'string' || !ID.test(p.messageId) || typeof p.text !== 'string' || p.text.length > 8000) return null;
    const packet = p as unknown as PlazaPacket;
    if (packet.type === 'advert' && (packet.file || packet.quote || packet.text)) return null;
    if (packet.type === 'message' && !packet.text.trim() && !packet.file) return null;
    if (packet.file) {
      const f = packet.file;
      if (Object.keys(f).some((key) => !['name', 'mime', 'size', 'hash', 'width', 'height'].includes(key)) ||
          typeof f.name !== 'string' || !f.name || f.name.length > 180 ||
          typeof f.mime !== 'string' || f.mime.length > 100 ||
          !Number.isSafeInteger(f.size) || f.size < 0 || f.size > PLAZA_MAX_FILE_BYTES ||
          typeof f.hash !== 'string' || !/^[a-f0-9]{64}$/.test(f.hash) ||
          [f.width, f.height].some((n) => n !== undefined && (!Number.isFinite(n) || n <= 0 || n > 100_000))) return null;
    }
    if (packet.quote && (Object.keys(packet.quote).some((key) => !['messageId', 'nickname', 'preview'].includes(key)) ||
        typeof packet.quote.messageId !== 'string' || !ID.test(packet.quote.messageId) || typeof packet.quote.nickname !== 'string' || packet.quote.nickname.length > 40 ||
        typeof packet.quote.preview !== 'string' || packet.quote.preview.length > 240)) return null;
    return packet;
  } catch { return null; }
}
export function plazaInvite(info: PlazaInfo): string {
  return JSON.stringify({ kind: 'plaza', v: 1, plazaId: info.plazaId, name: info.name });
}
