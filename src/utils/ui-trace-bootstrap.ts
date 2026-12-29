/**
 * Side-effect entry: import once at app root (before UI mounts).
 * Patch temporarily disabled — jsx createElement hook caused Reload white screens.
 * Session begin/end APIs remain available as no-ops until re-enabled safely.
 */
import { installUiTrace } from '@/utils/ui-trace';

// Keep install callable for future, but do not patch React on boot.
if (typeof __DEV__ !== 'undefined' && __DEV__) {
  // installUiTrace({ includeHosts: true, autoSession: false });
  void installUiTrace;
}
