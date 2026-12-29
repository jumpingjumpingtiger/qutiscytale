package expo.modules.chatthread

/** Pure opening-anchor policy so missing rows cannot leave a session waiting. */
internal data class NativeChatOpeningAnchor(val messageId: String?, val alignment: String)

internal fun nativeChatOpeningAnchor(
  requestedMessageId: String?,
  requestedMessageExists: Boolean,
  unreadCount: Int,
  unreadSeparatorExists: Boolean,
  unreadAnchorId: String? = null,
  unreadReadAnchorId: String? = null,
): NativeChatOpeningAnchor = when {
  !requestedMessageId.isNullOrBlank() && requestedMessageExists ->
    NativeChatOpeningAnchor(requestedMessageId, "quote")
  !requestedMessageId.isNullOrBlank() -> NativeChatOpeningAnchor(null, "end")
  // Keep the boundary visible above the composer while parking at the read history.
  unreadCount > 0 && unreadSeparatorExists && !unreadReadAnchorId.isNullOrBlank() ->
    NativeChatOpeningAnchor("sys-unread-separator", "bottom")
  unreadCount > 0 && !unreadReadAnchorId.isNullOrBlank() -> NativeChatOpeningAnchor(unreadReadAnchorId, "bottom")
  unreadCount > 0 && unreadSeparatorExists -> NativeChatOpeningAnchor("sys-unread-separator", "auto-unread")
  unreadCount > 0 && !unreadAnchorId.isNullOrBlank() -> NativeChatOpeningAnchor(unreadAnchorId, "auto-unread")
  else -> NativeChatOpeningAnchor(null, "end")
}
