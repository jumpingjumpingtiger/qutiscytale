export type ProfileForwardAsset = {
  uri: string;
  name: string;
  mime: string;
  size?: number;
  width?: number;
  height?: number;
};

const batches = new Map<string, ProfileForwardAsset[]>();

export function stageProfileForwardBatch(items: ProfileForwardAsset[]): string {
  const token = `${Date.now().toString(36)}-${Math.random().toString(36).slice(2)}`;
  batches.set(token, items);
  return token;
}

export function getProfileForwardBatch(token: string): ProfileForwardAsset[] | null {
  return batches.get(token) ?? null;
}

export function clearProfileForwardBatch(token: string): void {
  batches.delete(token);
}
