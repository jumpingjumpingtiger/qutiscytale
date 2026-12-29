/*
 * Adapted from Telegram Android ChatActivity.ChatActivityAdapter's pinnedTop /
 * pinnedBottom checks for a chronological local message window.
 * GPL v2. See third_party/telegram-ui/NOTICE.md and COPYING.
 */
package org.telegram.ui

import expo.modules.chatthread.ChatThreadMessage

internal object ChatMessageGrouping {
  private fun ChatThreadMessage.isBubble() = kind != "system" && kind != "unread"

  private fun joins(a: ChatThreadMessage, b: ChatThreadMessage): Boolean {
    if (!a.isBubble() || !b.isBubble() || a.mine != b.mine) return false
    if (a.senderIdentityId != b.senderIdentityId || (!a.mine && a.senderIdentityId.isNullOrBlank())) return false
    // Delivery order can differ from the clocks on the sending devices.
    return a.createdAtMs > 0 && b.createdAtMs > 0 &&
      kotlin.math.abs(b.createdAtMs - a.createdAtMs) <= 300_000L
  }

  // Called on display copies only, after inserting date/unread boundaries.
  fun bind(rows: List<ChatThreadMessage>) {
    var pinnedTop = false
    rows.forEachIndexed { index, row ->
      val pinnedBottom = index < rows.lastIndex && joins(row, rows[index + 1])
      row.continuesPreviousSenderRun = pinnedTop
      row.continuesNextSenderRun = pinnedBottom
      row.senderHeaderVisible = row.isBubble() && !row.mine && !pinnedTop
      row.showAvatar = row.isBubble() && !row.mine && !pinnedBottom
      // A join changes corners, never the time or receipt of an older message.
      row.messageMetaVisible = row.isBubble()
      pinnedTop = pinnedBottom
    }
  }
}
