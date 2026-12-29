package expo.modules.chatthread

internal object NativePlazaAttachmentCategory {
  fun includes(category: String, mime: String): Boolean = when (category) {
    "photos" -> mime.startsWith("image/")
    "media" -> mime.startsWith("image/") || mime.startsWith("video/")
    "files" -> !mime.startsWith("image/") && !mime.startsWith("video/")
    else -> false
  }
}
