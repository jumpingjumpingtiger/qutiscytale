package expo.modules.chatthread

import org.json.JSONArray
import org.json.JSONObject

/** Native presentation projection for the Groups activity-notice banner. */
internal object NativeActivityNoticeProjection {
  fun visibleNotices(notices: JSONArray, groupNames: JSONObject, collapseGroupJoinRequests: Boolean): JSONArray {
    if (!collapseGroupJoinRequests) return first(notices, MAX_VISIBLE)

    val joinByGroup = linkedMapOf<String, MutableList<JSONObject>>()
    val other = mutableListOf<JSONObject>()
    for (index in 0 until notices.length()) {
      val notice = notices.optJSONObject(index) ?: continue
      val groupId = notice.optString("groupId").ifBlank { notice.optString("group_id") }.trim()
      if (notice.optString("kind") == GROUP_JOIN_INCOMING && groupId.isNotBlank() && groupId != "null") {
        joinByGroup.getOrPut(groupId) { mutableListOf() }.add(notice)
      } else {
        other.add(notice)
      }
    }

    val projected = JSONArray()
    for ((groupId, rows) in joinByGroup) {
      if (rows.size == 1) {
        projected.put(rows.first())
        continue
      }
      val names = rows.map { it.optString("title").replace(JOIN_TITLE_SUFFIX, "").trim() }
      val head = names.take(2).joinToString(", ")
      val more = if (names.size > 2) " +${names.size - 2}" else ""
      val groupName = groupNames.optString(groupId).ifBlank { "group" }
      projected.put(JSONObject(rows.first().toString())
        .put("id", "agg-join:$groupId")
        .put("title", "$head$more want to join “$groupName”")
        .put("body", "${rows.size} requests · tap to approve"))
    }
    other.forEach(projected::put)
    return first(projected, MAX_VISIBLE)
  }

  private fun first(rows: JSONArray, limit: Int): JSONArray = JSONArray().also { result ->
    for (index in 0 until minOf(limit, rows.length())) result.put(rows.opt(index))
  }

  private const val MAX_VISIBLE = 3
  private const val GROUP_JOIN_INCOMING = "group_join_incoming"
  private val JOIN_TITLE_SUFFIX = Regex("\\s+wants to join.*$", RegexOption.IGNORE_CASE)
}
