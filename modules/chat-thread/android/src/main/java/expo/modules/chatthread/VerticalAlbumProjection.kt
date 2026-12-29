package expo.modules.chatthread

/** Projects albums into one list row while keeping their media cells independent. */
internal object VerticalAlbumProjection {
  fun project(messages: List<ChatThreadMessage>): List<ChatThreadMessage> {
    if (messages.none { it.mediaAlbum != null }) return messages
    val result = ArrayList<ChatThreadMessage>(messages.size)
    fun matches(first: ChatThreadMessage, member: ChatThreadMessage, index: Int): Boolean {
      val a = first.mediaAlbum ?: return false
      val b = member.mediaAlbum ?: return false
      return a.id == b.id && a.count == b.count && b.index == index &&
        first.senderIdentityId == member.senderIdentityId && first.mine == member.mine &&
        member.quoteMessageId == null && member.quoteSender.isNullOrBlank() &&
        member.quotePreview.isNullOrBlank() && member.text.isBlank() &&
        (member.mediaKind == "image" || member.mediaKind == "video")
    }
    fun projectMembers(members: List<ChatThreadMessage>): ChatThreadMessage {
      val first = members.first()
      val last = members.last()
      val failure = members.firstOrNull { it.status?.contains("Failed", true) == true }
      val ratios = members.map {
        if (it.mediaWidth > 0 && it.mediaHeight > 0) it.mediaWidth.toFloat() / it.mediaHeight else 1f
      }
      val layout = AlbumMosaic.vertical(ratios) ?: AlbumMosaic.horizontal(ratios)
      return ChatThreadMessage().apply {
        id = last.id
        sourceMessageId = last.sourceMessageId
        kind = "album"
        mine = last.mine
        sender = first.sender
        senderIdentityId = first.senderIdentityId
        createdAtMs = first.createdAtMs
        senderHeaderVisible = first.senderHeaderVisible
        messageMetaVisible = failure != null || last.messageMetaVisible
        showAvatar = last.showAvatar
        status = failure?.status ?: last.status
        time = last.time
        albumMembers = members.toList()
        verticalAlbum = layout
      }
    }
    var i = 0
    while (i < messages.size) {
      val first = messages[i]
      val album = first.mediaAlbum
      val count = album?.count ?: 0
      val complete = album != null && album.index == 0 && count in 2..10 && i + count <= messages.size &&
        (0 until count).all { matches(first, messages[i + it], it) }
      if (complete) {
        result += projectMembers(messages.subList(i, i + count))
        i += count
      } else if (album != null && i + 1 < messages.size && album.index % 2 == 0 &&
        matches(first, messages[i + 1], album.index + 1) && matches(first, first, album.index)) {
        result += projectMembers(messages.subList(i, i + 2))
        i += 2
      } else {
        result += first
        i++
      }
    }
    return result
  }
}
