package expo.modules.chatthread

internal data class PlazaCommentRank(
  val id: String,
  val publishedAt: Long,
  val likes: Int,
  val replies: Int,
)

internal object PlazaCommentRanking {
  private fun score(row: PlazaCommentRank): Long = row.likes.toLong() * 3 + row.replies.toLong() * 2

  fun order(top: Boolean): Comparator<PlazaCommentRank> = if (top) {
    // Stable conversation order for equally ranked comments.
    compareByDescending<PlazaCommentRank> { score(it) }.thenBy { it.publishedAt }.thenBy { it.id }
  } else {
    compareByDescending<PlazaCommentRank> { it.publishedAt }.thenByDescending { it.id }
  }
}
