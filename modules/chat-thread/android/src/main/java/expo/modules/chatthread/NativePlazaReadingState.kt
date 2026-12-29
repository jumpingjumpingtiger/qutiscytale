package expo.modules.chatthread

/** Process-local read target used by native Plaza packet commits to avoid unread increments. */
internal object NativePlazaReadingState {
  @Volatile private var ownerId: String? = null
  @Volatile private var plazaId: String? = null

  @Synchronized fun set(ownerIdRaw: String, plazaIdRaw: String?) {
    val owner = ownerIdRaw.trim().takeIf(String::isNotEmpty)
    val plaza = plazaIdRaw?.trim()?.takeIf(String::isNotEmpty)
    if (owner == null || plaza == null) {
      ownerId = owner
      plazaId = null
      return
    }
    ownerId = owner
    plazaId = plaza
  }

  /** Clear only the view that currently owns the read target; stale detach events are ignored. */
  @Synchronized fun clearIfCurrent(ownerIdRaw: String, plazaIdRaw: String) {
    val owner = ownerIdRaw.trim()
    val plaza = plazaIdRaw.trim()
    if (owner.isNotEmpty() && plaza.isNotEmpty() && ownerId == owner && plazaId == plaza) {
      plazaId = null
    }
  }

  @Synchronized fun current(ownerIdRaw: String): String? {
    val owner = ownerIdRaw.trim()
    return plazaId?.takeIf { owner.isNotEmpty() && ownerId == owner }
  }
}
