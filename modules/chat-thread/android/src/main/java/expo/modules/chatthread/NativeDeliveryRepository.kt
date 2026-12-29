package expo.modules.chatthread

import android.content.Context
import android.database.Cursor
import org.json.JSONArray
import org.json.JSONObject

/** Durable delivery rows consumed by the native Android outbox coordinator. */
internal object NativeDeliveryRepository {
  fun row(cursor: Cursor) = JSONObject()
    .put("message_id", cursor.getString(0))
    .put("recipient_identity_id", cursor.getString(1))
    .put("status", cursor.getString(2))
    .put("reason_code", if (cursor.isNull(3)) JSONObject.NULL else cursor.getString(3))
    .put("attempt_count", cursor.getInt(4))
    .put("last_attempt_at", if (cursor.isNull(5)) JSONObject.NULL else cursor.getLong(5))
    .put("next_attempt_at", if (cursor.isNull(6)) JSONObject.NULL else cursor.getLong(6))
    .put("backfill", cursor.getInt(7) != 0)
    .put("sealed_ciphertext", if (cursor.isNull(8)) JSONObject.NULL else cursor.getString(8))
    .put("receipt_token", if (cursor.isNull(9)) JSONObject.NULL else cursor.getString(9))
    .put("created_at", cursor.getLong(10))

  const val COLUMNS = "message_id, recipient_identity_id, status, reason_code, attempt_count, last_attempt_at, next_attempt_at, backfill, sealed_ciphertext, receipt_token, created_at"

  fun get(context: Context, messageId: String, recipient: String): String? {
    require(messageId.isNotBlank() && recipient.isNotBlank())
    return NativeChatSessionStore.readDatabase(context).rawQuery("SELECT $COLUMNS FROM message_deliveries WHERE message_id = ? AND recipient_identity_id = ? LIMIT 1", arrayOf(messageId, recipient)).use { if (it.moveToFirst()) row(it).toString() else null }
  }

  fun open(context: Context, messageId: String?): String {
    val args = if (messageId.isNullOrBlank()) null else arrayOf(messageId)
    val sql = "SELECT $COLUMNS FROM message_deliveries WHERE status IN ('pending','sent','descriptor_received','paused','failed_give_up_for_now')" +
      (if (args == null) "" else " AND message_id = ?") + " ORDER BY created_at ASC"
    val rows = JSONArray()
    NativeChatSessionStore.readDatabase(context).rawQuery(sql, args).use { cursor -> while (cursor.moveToNext()) rows.put(row(cursor)) }
    return rows.toString()
  }

  fun due(context: Context, recipient: String, now: Long): String = query(context,
    "SELECT $COLUMNS FROM message_deliveries WHERE recipient_identity_id = ? AND status IN ('pending','paused') AND (next_attempt_at IS NULL OR next_attempt_at <= ?) ORDER BY created_at ASC",
    arrayOf(recipient, now.toString()))

  fun sentAwaitingAck(context: Context, recipient: String, cutoff: Long): String = query(context,
    "SELECT $COLUMNS FROM message_deliveries WHERE recipient_identity_id = ? AND status = 'sent' AND (last_attempt_at IS NULL OR last_attempt_at <= ?) ORDER BY created_at ASC",
    arrayOf(recipient, cutoff.toString()))

  fun fileCompletions(context: Context, recipient: String, now: Long): String = query(context,
    "SELECT d.$COLUMNS FROM message_deliveries d INNER JOIN messages m ON m.message_id = d.message_id WHERE d.recipient_identity_id = ? AND d.status = 'descriptor_received' AND m.message_type = 'file' AND (d.next_attempt_at IS NULL OR d.next_attempt_at <= ?) ORDER BY d.created_at ASC",
    arrayOf(recipient, now.toString()), prefix = "d.")

  private fun query(context: Context, sql: String, args: Array<String>, prefix: String = ""): String {
    val columns = if (prefix.isEmpty()) COLUMNS else COLUMNS.split(", ").joinToString(", ") { prefix + it }
    val rows = JSONArray()
    NativeChatSessionStore.readDatabase(context).rawQuery(sql.replace("$prefix$COLUMNS", columns), args).use { cursor -> while (cursor.moveToNext()) rows.put(row(cursor)) }
    return rows.toString()
  }
}
