package expo.modules.chatthread

import java.net.URI

/** A local-only link card. Creating it never contacts the destination. */
internal data class LocalLinkPreview(val url: String, val host: String, val detail: String) {
  companion object {
    fun fromUrl(value: String?): LocalLinkPreview? {
      if (value.isNullOrBlank() || value.length > 8192) return null
      val uri = runCatching { URI(value) }.getOrNull() ?: return null
      if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.rawUserInfo != null) return null
      val host = uri.host?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
      val port = if (uri.port >= 0) ":${uri.port}" else ""
      val path = uri.rawPath.orEmpty().takeIf { it != "/" }.orEmpty()
      // Query strings and fragments often contain private tokens.
      return LocalLinkPreview(value, host + port, ("${uri.scheme.lowercase()}://" + host + port + path).take(240))
    }
  }
}
