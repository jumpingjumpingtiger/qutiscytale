package expo.modules.chatthread

/** The IME may be visible while typing. Only changes in its geometry block a batch. */
internal object TelegramMessageBatchMotion {
  fun allowed(movingIme: Boolean, navigating: Boolean, attached: Boolean, idle: Boolean, animations: Boolean) =
    !movingIme && !navigating && attached && idle && animations

  /** Projecting an album can reduce the row count while adding a photo. */
  fun reshapesTail(old: ChatThreadMessage?, next: ChatThreadMessage?): Boolean {
    if (old == null || next == null) return false
    if (old.albumMembers != null || next.albumMembers != null) {
      val before = old.albumMembers ?: listOf(old)
      val after = next.albumMembers ?: listOf(next)
      if (before.none { a -> after.any { b -> a.id == b.id } }) return false
      return old.verticalAlbum != next.verticalAlbum || before.map { it.id } != after.map { it.id }
    }
    return old.id == next.id && (old.mediaWidth != next.mediaWidth || old.mediaHeight != next.mediaHeight ||
      old.text != next.text || old.quotePreview != next.quotePreview)
  }

  fun includes(kind: String) = kind != "placeholder" && kind != "unread" && kind != "system"
}
