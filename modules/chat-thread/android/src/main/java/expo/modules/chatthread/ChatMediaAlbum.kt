package expo.modules.chatthread

import org.json.JSONObject

/** Optional authenticated file-descriptor metadata for an explicit multi-selection. */
internal data class ChatMediaAlbum(val id: String, val index: Int, val count: Int) {
  fun json() = JSONObject().put("id", id).put("index", index).put("count", count)
  fun pairsWith(next: ChatMediaAlbum): Boolean =
    id == next.id && count == next.count && index % 2 == 0 && next.index == index + 1 && next.index < count

  companion object {
    fun parse(value: JSONObject?): ChatMediaAlbum? {
      if (value == null) return null
      val id = value.optString("id")
      val index = value.optInt("index", -1)
      val count = value.optInt("count", 0)
      if (!id.matches(Regex("[a-f0-9]{32}")) || count !in 2..10 || index !in 0 until count) return null
      return ChatMediaAlbum(id, index, count)
    }
  }
}
