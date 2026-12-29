import { requireNativeModule } from 'expo';
import type { PlazaMessage } from '@/services/plazas';

const warmed = new Set<string>();
/** Decode a small visible tail before the immutable whole-page push snapshot. */
export async function warmPlazaMessages(messages: PlazaMessage[]): Promise<void> {
  const uris = messages.filter((m) => m.uri && m.packet.file?.mime.startsWith('image/'))
    .slice(-4).map((m) => m.uri!).filter((uri) => !warmed.has(uri));
  if (!uris.length) return;
  try {
    await requireNativeModule<{ preloadImages(uris: string[], cacheIds: string[]): Promise<number> }>('ChatThread').preloadImages(uris, uris.map(() => ''));
    uris.forEach((uri) => warmed.add(uri));
    while (warmed.size > 128) warmed.delete(warmed.values().next().value!);
  } catch { /* Missing/corrupt local media must never trap the route. */ }
}
