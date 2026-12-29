package expo.modules.chatthread

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File

/** Android owner of the shared SQLite schema. Keep versions and data transforms aligned with src/db/schema.ts. */
internal object NativeDatabaseSchema {
  const val CURRENT_VERSION = 23

  /** Upgrade targets after handling the special empty/legacy v0/v1 bootstrap. */
  internal fun migrationTargets(version: Int): List<Int> = when {
    version < 0 || version > CURRENT_VERSION -> throw IllegalArgumentException("Unsupported SQLite schema version: $version")
    version < 2 -> listOf(2) + (3..CURRENT_VERSION)
    version == CURRENT_VERSION -> emptyList()
    else -> ((version + 1)..CURRENT_VERSION).toList()
  }

  fun migrate(context: Context): Int {
    val directory = File(context.filesDir, "SQLite")
    check(directory.exists() || directory.mkdirs()) { "Could not create SQLite database directory" }
    val file = File(directory, "qutiscytale.db")
    val db = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.CREATE_IF_NECESSARY)
    try {
      db.rawQuery("PRAGMA journal_mode = WAL", null).use { it.moveToFirst() }
      db.execSQL("PRAGMA foreign_keys = ON")
      var version = db.rawQuery("PRAGMA user_version", null).use { if (it.moveToFirst()) it.getInt(0) else 0 }
      require(version in 0..CURRENT_VERSION) { "Unsupported SQLite schema version: $version" }

      // Match Expo's hot-reload guarantee: the activity table is always ensured,
      // including databases whose user_version is already current.
      if (version == CURRENT_VERSION) {
        createActivityNotices(db)
        return version
      }

      db.beginTransaction()
      try {
        createActivityNotices(db)
        if (version == 0) {
          createVersion2Base(db)
          version = 2
        } else if (version == 1) {
          migrateVersion1Conversations(db)
          version = 2
        }
        for (target in migrationTargets(version)) {
          applyMigration(db, target)
          version = target
        }
        db.execSQL("PRAGMA user_version = $CURRENT_VERSION")
        db.setTransactionSuccessful()
      } finally {
        db.endTransaction()
      }
      return CURRENT_VERSION
    } finally {
      db.close()
    }
  }

  private fun exec(db: SQLiteDatabase, sql: String) = db.execSQL(sql.trimIndent().trim())

  private fun hasColumn(db: SQLiteDatabase, table: String, column: String): Boolean =
    db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
      val nameIndex = cursor.getColumnIndex("name")
      while (cursor.moveToNext()) if (cursor.getString(nameIndex) == column) return@use true
      false
    }

  private fun addColumn(db: SQLiteDatabase, table: String, column: String, definition: String) {
    if (!hasColumn(db, table, column)) exec(db, "ALTER TABLE $table ADD COLUMN $column $definition")
  }

  private fun createActivityNotices(db: SQLiteDatabase) {
    exec(db, """
      CREATE TABLE IF NOT EXISTS activity_notices (
        id TEXT PRIMARY KEY NOT NULL, kind TEXT NOT NULL, tab TEXT NOT NULL,
        title TEXT NOT NULL, body TEXT NOT NULL, peer_identity_id TEXT, group_id TEXT,
        created_at INTEGER NOT NULL, dismissed_at INTEGER
      )
    """)
    exec(db, "CREATE INDEX IF NOT EXISTS idx_activity_notices_open ON activity_notices(tab, dismissed_at, created_at DESC)")
  }

  private fun createVersion2Base(db: SQLiteDatabase) {
    exec(db, """
      CREATE TABLE IF NOT EXISTS identities (
        identity_id TEXT PRIMARY KEY NOT NULL, public_key TEXT NOT NULL, nickname TEXT NOT NULL,
        created_at INTEGER NOT NULL, status TEXT NOT NULL
      )
    """)
    exec(db, """
      CREATE TABLE IF NOT EXISTS app_instance (
        installation_id TEXT PRIMARY KEY NOT NULL, instance_name TEXT NOT NULL,
        current_lan_session_id TEXT, current_ip TEXT, app_version TEXT NOT NULL
      )
    """)
    exec(db, """
      CREATE TABLE IF NOT EXISTS contacts (
        identity_id TEXT PRIMARY KEY NOT NULL, public_key TEXT NOT NULL, nickname TEXT NOT NULL,
        remark TEXT, status TEXT NOT NULL, installation_id TEXT, last_seen_at INTEGER,
        created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL
      )
    """)
    exec(db, """
      CREATE TABLE IF NOT EXISTS groups (
        group_id TEXT PRIMARY KEY NOT NULL, group_name TEXT NOT NULL, group_type TEXT NOT NULL,
        group_epoch INTEGER NOT NULL, group_key TEXT NOT NULL, bound_lan_hint TEXT,
        created_at INTEGER NOT NULL, joined_at INTEGER NOT NULL
      )
    """)
    exec(db, """
      CREATE TABLE IF NOT EXISTS group_members (
        group_id TEXT NOT NULL, identity_id TEXT NOT NULL, public_key TEXT NOT NULL,
        nickname TEXT NOT NULL, nickname_is_custom INTEGER NOT NULL DEFAULT 0,
        joined_at INTEGER NOT NULL, PRIMARY KEY (group_id, identity_id)
      )
    """)
    exec(db, """
      CREATE TABLE IF NOT EXISTS conversations (
        conversation_id TEXT PRIMARY KEY NOT NULL, peer_identity_id TEXT, group_id TEXT,
        kind TEXT NOT NULL DEFAULT 'p2p', updated_at INTEGER NOT NULL,
        last_message_preview TEXT, unread_count INTEGER NOT NULL DEFAULT 0
      )
    """)
    exec(db, """
      CREATE TABLE IF NOT EXISTS messages (
        message_id TEXT PRIMARY KEY NOT NULL, conversation_id TEXT, group_id TEXT,
        group_epoch INTEGER, order_id TEXT NOT NULL, message_type TEXT NOT NULL,
        message_from TEXT NOT NULL, message_to TEXT, sender_identity_id TEXT NOT NULL,
        sender_installation_id TEXT NOT NULL, plaintext TEXT, ciphertext TEXT,
        created_at INTEGER NOT NULL, delivery_status TEXT NOT NULL, is_outgoing INTEGER NOT NULL
      )
    """)
    exec(db, """
      CREATE TABLE IF NOT EXISTS message_acks (
        ack_id TEXT PRIMARY KEY NOT NULL, target_message_id TEXT NOT NULL, ack_type TEXT NOT NULL,
        ack_from TEXT NOT NULL, ack_to TEXT NOT NULL, created_at INTEGER NOT NULL
      )
    """)
    exec(db, """
      CREATE TABLE IF NOT EXISTS file_announcements (
        file_id TEXT PRIMARY KEY NOT NULL, file_name TEXT NOT NULL, file_size INTEGER NOT NULL,
        file_hash TEXT NOT NULL, expired_at INTEGER NOT NULL, sender_identity_id TEXT NOT NULL,
        file_ticket TEXT NOT NULL, local_uri TEXT, conversation_id TEXT, group_id TEXT,
        status TEXT NOT NULL, created_at INTEGER NOT NULL
      )
    """)
    exec(db, "CREATE TABLE IF NOT EXISTS drafts (draft_key TEXT PRIMARY KEY NOT NULL, body TEXT NOT NULL, updated_at INTEGER NOT NULL)")
    exec(db, "CREATE TABLE IF NOT EXISTS settings (key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)")
    exec(db, "CREATE INDEX IF NOT EXISTS idx_messages_conversation ON messages(conversation_id, order_id DESC)")
    exec(db, "CREATE INDEX IF NOT EXISTS idx_messages_group ON messages(group_id, order_id DESC)")
    exec(db, "CREATE INDEX IF NOT EXISTS idx_contacts_status ON contacts(status)")
    exec(db, "CREATE INDEX IF NOT EXISTS idx_messages_delivery ON messages(delivery_status, is_outgoing)")
  }

  private fun migrateVersion1Conversations(db: SQLiteDatabase) {
    exec(db, """
      CREATE TABLE IF NOT EXISTS conversations_v2 (
        conversation_id TEXT PRIMARY KEY NOT NULL, peer_identity_id TEXT, group_id TEXT,
        kind TEXT NOT NULL DEFAULT 'p2p', updated_at INTEGER NOT NULL,
        last_message_preview TEXT, unread_count INTEGER NOT NULL DEFAULT 0
      )
    """)
    exec(db, """
      INSERT INTO conversations_v2 (conversation_id, peer_identity_id, group_id, kind, updated_at, last_message_preview, unread_count)
      SELECT conversation_id, peer_identity_id, NULL, 'p2p', updated_at, last_message_preview, unread_count FROM conversations
    """)
    exec(db, "DROP TABLE conversations")
    exec(db, "ALTER TABLE conversations_v2 RENAME TO conversations")
    exec(db, "CREATE INDEX IF NOT EXISTS idx_messages_delivery ON messages(delivery_status, is_outgoing)")
    exec(db, "CREATE INDEX IF NOT EXISTS idx_messages_plaintext ON messages(plaintext)")
  }

  private fun applyMigration(db: SQLiteDatabase, version: Int) {
    when (version) {
      3 -> {
        exec(db, """
          CREATE TABLE IF NOT EXISTS pending_lan_actions (
            id TEXT PRIMARY KEY NOT NULL, kind TEXT NOT NULL, peer_identity_id TEXT NOT NULL,
            group_id TEXT, payload_json TEXT NOT NULL, created_at INTEGER NOT NULL,
            last_attempt_at INTEGER, acked_at INTEGER
          )
        """)
        exec(db, """
          CREATE TABLE IF NOT EXISTS group_join_requests (
            group_id TEXT NOT NULL, requester_identity_id TEXT NOT NULL, public_key TEXT NOT NULL,
            nickname TEXT NOT NULL, installation_id TEXT NOT NULL, created_at INTEGER NOT NULL,
            PRIMARY KEY (group_id, requester_identity_id)
          )
        """)
        exec(db, "CREATE INDEX IF NOT EXISTS idx_pending_lan_peer ON pending_lan_actions(peer_identity_id, acked_at)")
      }
      4 -> {
        addColumn(db, "identities", "enc_public_key", "TEXT NOT NULL DEFAULT ''")
        addColumn(db, "contacts", "enc_public_key", "TEXT NOT NULL DEFAULT ''")
      }
      5 -> {
        exec(db, "CREATE TABLE IF NOT EXISTS relation_stubs (stub_hash TEXT PRIMARY KEY NOT NULL, relation_type TEXT NOT NULL, peer_or_group_id TEXT NOT NULL, created_at INTEGER NOT NULL)")
        exec(db, """
          CREATE TABLE IF NOT EXISTS message_deliveries (
            message_id TEXT NOT NULL, recipient_identity_id TEXT NOT NULL, status TEXT NOT NULL,
            reason_code TEXT, attempt_count INTEGER NOT NULL DEFAULT 0, last_attempt_at INTEGER,
            sealed_ciphertext TEXT, receipt_token TEXT, created_at INTEGER NOT NULL,
            PRIMARY KEY (message_id, recipient_identity_id)
          )
        """)
        exec(db, "CREATE INDEX IF NOT EXISTS idx_deliveries_status ON message_deliveries(status, last_attempt_at)")
        exec(db, "CREATE INDEX IF NOT EXISTS idx_deliveries_message_status ON message_deliveries(message_id, status)")
        exec(db, "CREATE TABLE IF NOT EXISTS group_crypto_meta (group_id TEXT PRIMARY KEY NOT NULL, committed_generation_id TEXT NOT NULL DEFAULT '0', held_generation_id TEXT, group_mergle_root TEXT)")
        exec(db, """
          CREATE TABLE IF NOT EXISTS group_view_records (
            group_id TEXT NOT NULL, member_id TEXT NOT NULL, status TEXT NOT NULL,
            grant_chain_digest TEXT NOT NULL DEFAULT '', leave_tombstone_fp TEXT,
            event_time INTEGER NOT NULL, signature TEXT NOT NULL DEFAULT '', signer_identity TEXT NOT NULL DEFAULT '',
            PRIMARY KEY (group_id, member_id)
          )
        """)
        exec(db, "CREATE TABLE IF NOT EXISTS p2p_session_meta (peer_identity_id TEXT PRIMARY KEY NOT NULL, send_n INTEGER NOT NULL DEFAULT 0, recv_n INTEGER NOT NULL DEFAULT 0, their_dh_pub TEXT, our_dh_pub TEXT, updated_at INTEGER NOT NULL)")
      }
      6 -> {
        addColumn(db, "message_deliveries", "next_attempt_at", "INTEGER")
        addColumn(db, "message_deliveries", "backfill", "INTEGER NOT NULL DEFAULT 0")
        exec(db, "CREATE INDEX IF NOT EXISTS idx_deliveries_next ON message_deliveries(status, next_attempt_at)")
        addColumn(db, "groups", "group_root_public_key", "TEXT NOT NULL DEFAULT ''")
        addColumn(db, "group_view_records", "grant_chain_json", "TEXT NOT NULL DEFAULT ''")
      }
      7 -> {
        addColumn(db, "group_join_requests", "reply_host", "TEXT")
        addColumn(db, "group_join_requests", "reply_port", "INTEGER")
      }
      8 -> createActivityNotices(db)
      9 -> {
        addColumn(db, "group_members", "grant_public_key", "TEXT NOT NULL DEFAULT ''")
        addColumn(db, "group_join_requests", "grant_public_key", "TEXT NOT NULL DEFAULT ''")
      }
      10 -> {
        exec(db, """
          CREATE TABLE IF NOT EXISTS file_transfers (
            file_id TEXT PRIMARY KEY NOT NULL, message_id TEXT NOT NULL, file_name TEXT NOT NULL,
            file_size INTEGER NOT NULL, file_hash TEXT NOT NULL, mime TEXT NOT NULL DEFAULT 'application/octet-stream',
            local_uri TEXT, bytes_transferred INTEGER NOT NULL DEFAULT 0, status TEXT NOT NULL,
            direction TEXT NOT NULL, peer_identity_id TEXT, group_id TEXT,
            created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL
          )
        """)
        exec(db, "CREATE INDEX IF NOT EXISTS idx_file_transfers_message ON file_transfers(message_id)")
        exec(db, "CREATE INDEX IF NOT EXISTS idx_file_transfers_status ON file_transfers(status, updated_at DESC)")
      }
      11 -> addColumn(db, "identities", "avatar_id", "INTEGER NOT NULL DEFAULT 1")
      12 -> {
        addColumn(db, "file_announcements", "pull_host", "TEXT")
        addColumn(db, "file_announcements", "pull_port", "INTEGER")
        addColumn(db, "file_announcements", "pull_quic_port", "INTEGER")
        addColumn(db, "file_announcements", "pull_quic_cert_fp", "TEXT")
      }
      13 -> {
        addColumn(db, "group_members", "enc_public_key", "TEXT NOT NULL DEFAULT ''")
        addColumn(db, "group_join_requests", "enc_public_key", "TEXT NOT NULL DEFAULT ''")
      }
      14 -> {
        exec(db, "DROP INDEX IF EXISTS idx_messages_plaintext")
        exec(db, "DROP INDEX IF EXISTS idx_messages_conversation")
        exec(db, "DROP INDEX IF EXISTS idx_messages_group")
        exec(db, "CREATE INDEX IF NOT EXISTS idx_messages_conversation ON messages(conversation_id, order_id DESC)")
        exec(db, "CREATE INDEX IF NOT EXISTS idx_messages_group ON messages(group_id, order_id DESC)")
        exec(db, "CREATE INDEX IF NOT EXISTS idx_deliveries_message_status ON message_deliveries(message_id, status)")
        exec(db, "ANALYZE messages")
        exec(db, "ANALYZE message_deliveries")
      }
      15 -> addColumn(db, "messages", "layout_meta", "TEXT")
      16 -> addColumn(db, "message_deliveries", "sealed_ciphertext", "TEXT")
      17 -> {
        exec(db, """
          UPDATE message_deliveries SET status = 'received'
          WHERE status = 'delivered' AND message_id IN (SELECT message_id FROM messages WHERE group_id IS NOT NULL)
        """)
        exec(db, """
          UPDATE messages SET delivery_status = 'delivering'
          WHERE group_id IS NOT NULL AND is_outgoing = 1 AND delivery_status IN ('sent', 'delivered')
        """)
      }
      18 -> {
        addColumn(db, "message_deliveries", "receipt_token", "TEXT")
        exec(db, "CREATE UNIQUE INDEX IF NOT EXISTS idx_deliveries_receipt_token ON message_deliveries(receipt_token) WHERE receipt_token IS NOT NULL")
      }
      19 -> {
        addColumn(db, "messages", "received_count", "INTEGER NOT NULL DEFAULT 0")
        createReceivedCountTriggers(db)
      }
      20 -> {
        exec(db, """
          CREATE TABLE IF NOT EXISTS plaza_subscriptions (
            owner_id TEXT NOT NULL, plaza_id TEXT NOT NULL, name TEXT NOT NULL, nickname TEXT NOT NULL,
            joined_at INTEGER NOT NULL, joined INTEGER NOT NULL DEFAULT 1, unread INTEGER NOT NULL DEFAULT 0,
            updated_at INTEGER NOT NULL, PRIMARY KEY(owner_id, plaza_id)
          )
        """)
        exec(db, """
          CREATE TABLE IF NOT EXISTS plaza_messages (
            owner_id TEXT NOT NULL, plaza_id TEXT NOT NULL, message_id TEXT NOT NULL,
            envelope TEXT NOT NULL, local_uri TEXT, mine INTEGER NOT NULL, status TEXT NOT NULL,
            received_at INTEGER NOT NULL, PRIMARY KEY(owner_id, plaza_id, message_id)
          )
        """)
        exec(db, "CREATE INDEX IF NOT EXISTS idx_plaza_messages_tail ON plaza_messages(owner_id, plaza_id, received_at DESC, message_id DESC)")
      }
      21 -> {
        addColumn(db, "plaza_messages", "reply_to_message_id", "TEXT")
        addColumn(db, "plaza_messages", "reply_count", "INTEGER NOT NULL DEFAULT 0")
        exec(db, "CREATE INDEX IF NOT EXISTS idx_plaza_messages_reply_parent ON plaza_messages(owner_id, plaza_id, reply_to_message_id, received_at, message_id)")
        exec(db, """
          CREATE TABLE IF NOT EXISTS plaza_likes (
            owner_id TEXT NOT NULL, plaza_id TEXT NOT NULL, target_message_id TEXT NOT NULL,
            like_id TEXT NOT NULL, nickname TEXT NOT NULL, created_at INTEGER NOT NULL,
            mine INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(owner_id, plaza_id, like_id)
          )
        """)
        exec(db, "CREATE INDEX IF NOT EXISTS idx_plaza_likes_target ON plaza_likes(owner_id, plaza_id, target_message_id, like_id)")
        exec(db, "CREATE UNIQUE INDEX IF NOT EXISTS idx_plaza_likes_one_local_per_post ON plaza_likes(owner_id, plaza_id, target_message_id) WHERE mine = 1")
        NativeJsonText.backfillPlazaReplies(db)
        exec(db, """
          UPDATE plaza_messages SET reply_count = (
            SELECT COUNT(*) FROM plaza_messages AS reply
            WHERE reply.owner_id = plaza_messages.owner_id AND reply.plaza_id = plaza_messages.plaza_id
              AND reply.reply_to_message_id = plaza_messages.message_id
          )
        """)
      }
      22 -> addColumn(db, "group_members", "nickname_is_custom", "INTEGER NOT NULL DEFAULT 0")
      23 -> {
        exec(db, """
          CREATE TABLE IF NOT EXISTS blocked_chats (
            owner_id TEXT NOT NULL, target_type TEXT NOT NULL CHECK (target_type IN ('peer', 'group', 'plaza')),
            target_id TEXT NOT NULL, created_at INTEGER NOT NULL,
            PRIMARY KEY (owner_id, target_type, target_id)
          )
        """)
        exec(db, "CREATE INDEX IF NOT EXISTS idx_blocked_chats_owner ON blocked_chats(owner_id, target_type)")
      }
      else -> error("No SQLite migration for version $version")
    }
  }

  private fun createReceivedCountTriggers(db: SQLiteDatabase) {
    listOf("message_deliveries_count_insert", "message_deliveries_count_update", "message_deliveries_count_delete", "messages_count_existing_deliveries")
      .forEach { exec(db, "DROP TRIGGER IF EXISTS $it") }
    exec(db, """
      CREATE TRIGGER message_deliveries_count_insert AFTER INSERT ON message_deliveries
      WHEN NEW.status IN ('received', 'delivered') BEGIN
        UPDATE messages SET received_count = (SELECT COUNT(*) FROM message_deliveries
          WHERE message_id = NEW.message_id AND status IN ('received', 'delivered'))
          WHERE message_id = NEW.message_id AND group_id IS NOT NULL;
      END
    """)
    exec(db, """
      CREATE TRIGGER message_deliveries_count_update AFTER UPDATE OF message_id, status ON message_deliveries
      WHEN OLD.message_id != NEW.message_id OR ((OLD.status IN ('received', 'delivered')) != (NEW.status IN ('received', 'delivered')))
      BEGIN
        UPDATE messages SET received_count = (SELECT COUNT(*) FROM message_deliveries
          WHERE message_id = OLD.message_id AND status IN ('received', 'delivered'))
          WHERE message_id = OLD.message_id AND group_id IS NOT NULL;
        UPDATE messages SET received_count = (SELECT COUNT(*) FROM message_deliveries
          WHERE message_id = NEW.message_id AND status IN ('received', 'delivered'))
          WHERE message_id = NEW.message_id AND group_id IS NOT NULL;
      END
    """)
    exec(db, """
      CREATE TRIGGER message_deliveries_count_delete AFTER DELETE ON message_deliveries
      WHEN OLD.status IN ('received', 'delivered') BEGIN
        UPDATE messages SET received_count = (SELECT COUNT(*) FROM message_deliveries
          WHERE message_id = OLD.message_id AND status IN ('received', 'delivered'))
          WHERE message_id = OLD.message_id AND group_id IS NOT NULL;
      END
    """)
    exec(db, """
      CREATE TRIGGER messages_count_existing_deliveries AFTER INSERT ON messages
      WHEN NEW.group_id IS NOT NULL BEGIN
        UPDATE messages SET received_count = (SELECT COUNT(*) FROM message_deliveries
          WHERE message_id = NEW.message_id AND status IN ('received', 'delivered'))
          WHERE message_id = NEW.message_id;
      END
    """)
    exec(db, """
      UPDATE messages SET received_count = (
        SELECT COUNT(*) FROM message_deliveries d
        WHERE d.message_id = messages.message_id AND d.status IN ('received', 'delivered')
      ) WHERE group_id IS NOT NULL
    """)
  }
}
