package tech.kwik.core.util

import tech.kwik.core.log.Logger

/**
 * Android stub replacing Kwik's desktop [MemoryWatcher], which calls
 * `java.lang.management.ManagementFactory` (unavailable on Android and
 * crashes ServerConnector.build()).
 *
 * The upstream class is stripped from the patched kwik jar (see module
 * build.gradle); this no-op keeps the same constructor signature.
 */
class MemoryWatcher(
  @Suppress("UNUSED_PARAMETER") notificationThreshold: Int,
  @Suppress("UNUSED_PARAMETER") log: Logger,
)
