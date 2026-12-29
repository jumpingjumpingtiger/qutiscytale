package expo.modules.chatthread

internal data class DialogRow(
    val id: String, val kind: String, val groupId: String?, val title: String,
    val preview: String, val time: String, val unread: Int, val online: Boolean,
    val avatar: Int, val addFriend: Boolean, val selfNickname: String, val queryPreview: Boolean,
    val previewUri: String?, val video: Boolean, val previewVisual: Boolean = false,
    val previewMessageId: String? = null,
    val conversationId: String = id, val targetMessageId: String? = null,
    val sortAt: Long = 0L, val presence: DialogPresence? = null,
    val account: String = "",
  )

/** DialogCell.update mask categories, mapped to the local conversation snapshot. */
internal object DialogRowUpdate {
  const val IDENTITY = 1
  const val PRESENCE = 2
  const val TIME = 4
  const val TEXT = 8
  const val MEDIA = 16
  const val UNREAD = 32
  const val ACTION = 64
  const val ALL = 127

  fun merge(base: List<DialogRow>, changes: Map<String, DialogRow?>): List<DialogRow> {
    val byId = base.associateByTo(linkedMapOf()) { it.id }
    changes.forEach { (id, row) ->
      if (row == null) byId.remove(id) else byId[id] = row
    }
    return byId.values.sortedWith(compareBy<DialogRow> { if (it.kind == "plaza") 0 else 1 }
      .thenByDescending { if (it.kind == "plaza") 0L else it.sortAt })
  }

  fun animatePreview(old: DialogRow, next: DialogRow): Boolean =
    old.account == next.account && old.id == next.id && old.conversationId == next.conversationId &&
      old.targetMessageId == null && next.targetMessageId == null && old.preview != next.preview

  fun mask(old: DialogRow?, next: DialogRow): Int {
    if (old == null || old.account != next.account || old.id != next.id || old.conversationId != next.conversationId) return ALL
    var result = 0
    if (old.title != next.title || old.avatar != next.avatar || old.kind != next.kind) result = result or IDENTITY
    if (old.online != next.online) result = result or PRESENCE
    if (old.time != next.time) result = result or TIME
    if (old.preview != next.preview) result = result or TEXT
    if (old.previewUri != next.previewUri || old.previewVisual != next.previewVisual ||
      old.video != next.video || old.previewMessageId != next.previewMessageId) result = result or MEDIA
    if (old.unread != next.unread) result = result or UNREAD
    if (old.addFriend != next.addFriend) result = result or ACTION
    return result
  }
}

/** The URI may change during a transfer, or be reused by a different message. */
internal class DialogThumbnail<T : Any> {
  private val receiver = org.telegram.messenger.ImageReceiver<T>()
  private var account: String? = null
  private var owner: String? = null
  private var message: String? = null
  private var source: String? = null
  val frame get() = receiver.frame
  val underlay get() = receiver.underlay
  fun drawAlpha(now: Long, animated: Boolean) = receiver.drawAlpha(now, animated)
  fun freeze(value: Boolean) = receiver.setTransitioning(value)
  fun detach() = receiver.detach()
  data class Request(val key: String, val guid: Long)

  fun bind(row: DialogRow): Request? {
    if (!row.previewVisual) { clear(); return null }
    val uri = row.previewUri
    val key = uri?.let { (if (row.video) "video:" else "image:") + it }
    val sameOwner = account == row.account && owner == row.conversationId && message == row.previewMessageId
    if (sameOwner && source == key) return null
    val keep = receiver.frame.takeIf { sameOwner && message != null }
    receiver.clear()
    account = row.account
    owner = row.conversationId
    message = row.previewMessageId
    source = key
    if (key != null) receiver.bind(message ?: row.id, key)
    receiver.seed(keep)
    return key?.let { Request(it, receiver.guid) }
  }

  fun canRetry(request: Request) = source == null && receiver.accepts(request.key, request.guid)

  fun receive(request: Request, value: T?, final: Boolean): Boolean {
    if (!receiver.accepts(request.key, request.guid)) return false
    if (value == null) {
      if (final) source = null
      return false
    }
    return receiver.setImageBitmapByKey(request.key, request.guid, value, final)
  }

  fun clear() {
    receiver.clear()
    account = null
    owner = null
    message = null
    source = null
  }
}
