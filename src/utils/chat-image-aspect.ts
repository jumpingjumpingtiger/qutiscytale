/**
 * Process-wide image aspect cache for chat image bubbles.
 *
 * Shared by the bubble (render) and the row-height cache (layout signature) so
 * a row whose image aspect is known lays out at its final height on first
 * paint, and a row whose aspect later becomes known invalidates its cached
 * height instead of silently mismatching.
 */

const aspectByKey = new Map<string, number>();

export function getCachedImageAspect(fileId: string, uri?: string | null): number | null {
  return aspectByKey.get(fileId) ?? (uri ? aspectByKey.get(uri) : undefined) ?? null;
}

export function rememberImageAspect(fileId: string, uri: string | null, aspect: number): void {
  if (!(aspect > 0)) return;
  aspectByKey.set(fileId, aspect);
  if (uri) aspectByKey.set(uri, aspect);
}
