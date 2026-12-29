package expo.modules.chatthread

import android.database.sqlite.SQLiteDatabase

internal class NativeChatAccessException(message: String) : IllegalStateException(message)

/** Match the existing per-account group scope before reading any private history/roster. */
internal object NativeIdentityScope {
  fun isGroupMember(db: SQLiteDatabase, self: String, group: String): Boolean {
    if (self.isBlank() || group.isBlank()) return false
    return db.rawQuery("SELECT 1 FROM groups g JOIN group_members m ON m.group_id = g.group_id WHERE g.group_id = ? AND m.identity_id = ? LIMIT 1",
      arrayOf(group, self)).use { it.moveToFirst() }
  }
}
