import type { SQLiteDatabase } from 'expo-sqlite';
import { diag } from '@/utils/diag';

const DATABASE_VERSION = 24;

/**
 * Keep the denormalized group receipt count transactionally in sync with its
 * source rows. SQLite executes each trigger in the same transaction as the
 * message_deliveries mutation that fired it.
 */
export const MESSAGE_RECEIVED_COUNT_TRIGGERS_SQL = `
  CREATE TRIGGER IF NOT EXISTS message_deliveries_count_insert
  AFTER INSERT ON message_deliveries
  WHEN NEW.status IN ('received', 'delivered')
  BEGIN
    UPDATE messages
       SET received_count = (
         SELECT COUNT(*) FROM message_deliveries
          WHERE message_id = NEW.message_id AND status IN ('received', 'delivered')
       )
     WHERE message_id = NEW.message_id AND group_id IS NOT NULL;
  END;

  CREATE TRIGGER IF NOT EXISTS message_deliveries_count_update
  AFTER UPDATE OF message_id, status ON message_deliveries
  WHEN OLD.message_id != NEW.message_id
    OR ((OLD.status IN ('received', 'delivered')) != (NEW.status IN ('received', 'delivered')))
  BEGIN
    UPDATE messages
       SET received_count = (
         SELECT COUNT(*) FROM message_deliveries
          WHERE message_id = OLD.message_id AND status IN ('received', 'delivered')
       )
     WHERE message_id = OLD.message_id AND group_id IS NOT NULL;
    UPDATE messages
       SET received_count = (
         SELECT COUNT(*) FROM message_deliveries
          WHERE message_id = NEW.message_id AND status IN ('received', 'delivered')
       )
     WHERE message_id = NEW.message_id AND group_id IS NOT NULL;
  END;

  CREATE TRIGGER IF NOT EXISTS message_deliveries_count_delete
  AFTER DELETE ON message_deliveries
  WHEN OLD.status IN ('received', 'delivered')
  BEGIN
    UPDATE messages
       SET received_count = (
         SELECT COUNT(*) FROM message_deliveries
          WHERE message_id = OLD.message_id AND status IN ('received', 'delivered')
       )
     WHERE message_id = OLD.message_id AND group_id IS NOT NULL;
  END;

  CREATE TRIGGER IF NOT EXISTS messages_count_existing_deliveries
  AFTER INSERT ON messages
  WHEN NEW.group_id IS NOT NULL
  BEGIN
    UPDATE messages
       SET received_count = (
         SELECT COUNT(*) FROM message_deliveries
          WHERE message_id = NEW.message_id AND status IN ('received', 'delivered')
       )
     WHERE message_id = NEW.message_id;
  END;

  UPDATE messages
     SET received_count = (
       SELECT COUNT(*) FROM message_deliveries d
        WHERE d.message_id = messages.message_id AND d.status IN ('received', 'delivered')
     )
   WHERE group_id IS NOT NULL;
`;

/** Idempotent — safe after hot reload when onInit already ran on an older bundle. */
export async function ensureActivityNoticesTable(db: SQLiteDatabase): Promise<void> {
  await db.execAsync(`
    CREATE TABLE IF NOT EXISTS activity_notices (
      id TEXT PRIMARY KEY NOT NULL,
      kind TEXT NOT NULL,
      tab TEXT NOT NULL,
      title TEXT NOT NULL,
      body TEXT NOT NULL,
      peer_identity_id TEXT,
      group_id TEXT,
      created_at INTEGER NOT NULL,
      dismissed_at INTEGER
    );
    CREATE INDEX IF NOT EXISTS idx_activity_notices_open
      ON activity_notices(tab, dismissed_at, created_at DESC);
  `);
}

export async function migrateDbIfNeeded(db: SQLiteDatabase) {
  const migrationStartedAt = Date.now();
  diag('db/migrate', 'start', { targetVersion: DATABASE_VERSION });
  await db.execAsync('PRAGMA journal_mode = WAL;');
  await db.execAsync('PRAGMA foreign_keys = ON;');

  const row = await db.getFirstAsync<{ user_version: number }>('PRAGMA user_version');
  let current = row?.user_version ?? 0;
  diag('db/migrate', 'version', { current, target: DATABASE_VERSION });

  // Hot reload keeps an already-opened DB; always make sure late tables exist.
  await ensureActivityNoticesTable(db);
  if (current >= DATABASE_VERSION) {
    diag('db/migrate', 'ready', { version: current, ms: Date.now() - migrationStartedAt });
    return;
  }

  if (current === 0) {
    await db.execAsync(`
      CREATE TABLE IF NOT EXISTS identities (
        identity_id TEXT PRIMARY KEY NOT NULL,
        public_key TEXT NOT NULL,
        nickname TEXT NOT NULL,
        created_at INTEGER NOT NULL,
        status TEXT NOT NULL
      );

      CREATE TABLE IF NOT EXISTS app_instance (
        installation_id TEXT PRIMARY KEY NOT NULL,
        instance_name TEXT NOT NULL,
        current_lan_session_id TEXT,
        current_ip TEXT,
        app_version TEXT NOT NULL
      );

      CREATE TABLE IF NOT EXISTS contacts (
        identity_id TEXT PRIMARY KEY NOT NULL,
        public_key TEXT NOT NULL,
        nickname TEXT NOT NULL,
        remark TEXT,
        status TEXT NOT NULL,
        installation_id TEXT,
        last_seen_at INTEGER,
        created_at INTEGER NOT NULL,
        updated_at INTEGER NOT NULL
      );

      CREATE TABLE IF NOT EXISTS groups (
        group_id TEXT PRIMARY KEY NOT NULL,
        group_name TEXT NOT NULL,
        group_type TEXT NOT NULL,
        group_epoch INTEGER NOT NULL,
        group_key TEXT NOT NULL, -- unused; retained for SQLite compat (keys in SecureStore)
        bound_lan_hint TEXT,
        created_at INTEGER NOT NULL,
        joined_at INTEGER NOT NULL
      );

      CREATE TABLE IF NOT EXISTS group_members (
        group_id TEXT NOT NULL,
        identity_id TEXT NOT NULL,
        public_key TEXT NOT NULL,
        nickname TEXT NOT NULL,
        nickname_is_custom INTEGER NOT NULL DEFAULT 0,
        joined_at INTEGER NOT NULL,
        PRIMARY KEY (group_id, identity_id)
      );

      CREATE TABLE IF NOT EXISTS conversations (
        conversation_id TEXT PRIMARY KEY NOT NULL,
        peer_identity_id TEXT,
        group_id TEXT,
        kind TEXT NOT NULL DEFAULT 'p2p',
        updated_at INTEGER NOT NULL,
        last_message_preview TEXT,
        unread_count INTEGER NOT NULL DEFAULT 0
      );

      CREATE TABLE IF NOT EXISTS messages (
        message_id TEXT PRIMARY KEY NOT NULL,
        conversation_id TEXT,
        group_id TEXT,
        group_epoch INTEGER,
        order_id TEXT NOT NULL,
        message_type TEXT NOT NULL,
        message_from TEXT NOT NULL,
        message_to TEXT,
        sender_identity_id TEXT NOT NULL,
        sender_installation_id TEXT NOT NULL,
        plaintext TEXT,
        ciphertext TEXT,
        created_at INTEGER NOT NULL,
        delivery_status TEXT NOT NULL,
        is_outgoing INTEGER NOT NULL
      );

      CREATE TABLE IF NOT EXISTS message_acks (
        ack_id TEXT PRIMARY KEY NOT NULL,
        target_message_id TEXT NOT NULL,
        ack_type TEXT NOT NULL,
        ack_from TEXT NOT NULL,
        ack_to TEXT NOT NULL,
        created_at INTEGER NOT NULL
      );

      CREATE TABLE IF NOT EXISTS file_announcements (
        file_id TEXT PRIMARY KEY NOT NULL,
        file_name TEXT NOT NULL,
        file_size INTEGER NOT NULL,
        file_hash TEXT NOT NULL,
        expired_at INTEGER NOT NULL,
        sender_identity_id TEXT NOT NULL,
        file_ticket TEXT NOT NULL,
        local_uri TEXT,
        conversation_id TEXT,
        group_id TEXT,
        status TEXT NOT NULL,
        created_at INTEGER NOT NULL
      );

      CREATE TABLE IF NOT EXISTS drafts (
        draft_key TEXT PRIMARY KEY NOT NULL,
        body TEXT NOT NULL,
        updated_at INTEGER NOT NULL
      );

      CREATE TABLE IF NOT EXISTS settings (
        key TEXT PRIMARY KEY NOT NULL,
        value TEXT NOT NULL
      );

      CREATE INDEX IF NOT EXISTS idx_messages_conversation
        ON messages(conversation_id, order_id DESC);
      CREATE INDEX IF NOT EXISTS idx_messages_group
        ON messages(group_id, order_id DESC);
      CREATE INDEX IF NOT EXISTS idx_contacts_status
        ON contacts(status);
      CREATE INDEX IF NOT EXISTS idx_messages_delivery
        ON messages(delivery_status, is_outgoing);
    `);
    current = 2;
  }

  if (current === 1) {
    await db.execAsync(`
      CREATE TABLE IF NOT EXISTS conversations_v2 (
        conversation_id TEXT PRIMARY KEY NOT NULL,
        peer_identity_id TEXT,
        group_id TEXT,
        kind TEXT NOT NULL DEFAULT 'p2p',
        updated_at INTEGER NOT NULL,
        last_message_preview TEXT,
        unread_count INTEGER NOT NULL DEFAULT 0
      );

      INSERT INTO conversations_v2 (conversation_id, peer_identity_id, group_id, kind, updated_at, last_message_preview, unread_count)
      SELECT conversation_id, peer_identity_id, NULL, 'p2p', updated_at, last_message_preview, unread_count
      FROM conversations;

      DROP TABLE conversations;
      ALTER TABLE conversations_v2 RENAME TO conversations;

      CREATE INDEX IF NOT EXISTS idx_messages_delivery
        ON messages(delivery_status, is_outgoing);
      CREATE INDEX IF NOT EXISTS idx_messages_plaintext
        ON messages(plaintext);
    `);
    current = 2;
  }

  if (current < 3) {
    await db.execAsync(`
      CREATE TABLE IF NOT EXISTS pending_lan_actions (
        id TEXT PRIMARY KEY NOT NULL,
        kind TEXT NOT NULL,
        peer_identity_id TEXT NOT NULL,
        group_id TEXT,
        payload_json TEXT NOT NULL,
        created_at INTEGER NOT NULL,
        last_attempt_at INTEGER,
        acked_at INTEGER
      );

      CREATE TABLE IF NOT EXISTS group_join_requests (
        group_id TEXT NOT NULL,
        requester_identity_id TEXT NOT NULL,
        public_key TEXT NOT NULL,
        nickname TEXT NOT NULL,
        installation_id TEXT NOT NULL,
        created_at INTEGER NOT NULL,
        PRIMARY KEY (group_id, requester_identity_id)
      );

      CREATE INDEX IF NOT EXISTS idx_pending_lan_peer
        ON pending_lan_actions(peer_identity_id, acked_at);
    `);
    current = 3;
  }

  if (current < 4) {
    const idCols = await db.getAllAsync<{ name: string }>(`PRAGMA table_info(identities)`);
    if (!idCols.some((c) => c.name === 'enc_public_key')) {
      await db.execAsync(
        `ALTER TABLE identities ADD COLUMN enc_public_key TEXT NOT NULL DEFAULT ''`
      );
    }
    const contactCols = await db.getAllAsync<{ name: string }>(`PRAGMA table_info(contacts)`);
    if (!contactCols.some((c) => c.name === 'enc_public_key')) {
      await db.execAsync(
        `ALTER TABLE contacts ADD COLUMN enc_public_key TEXT NOT NULL DEFAULT ''`
      );
    }
    current = 4;
  }

  if (current < 5) {
    await db.execAsync(`
      CREATE TABLE IF NOT EXISTS relation_stubs (
        stub_hash TEXT PRIMARY KEY NOT NULL,
        relation_type TEXT NOT NULL,
        peer_or_group_id TEXT NOT NULL,
        created_at INTEGER NOT NULL
      );

      CREATE TABLE IF NOT EXISTS message_deliveries (
        message_id TEXT NOT NULL,
        recipient_identity_id TEXT NOT NULL,
        status TEXT NOT NULL,
        reason_code TEXT,
        attempt_count INTEGER NOT NULL DEFAULT 0,
        last_attempt_at INTEGER,
        sealed_ciphertext TEXT,
        receipt_token TEXT,
        created_at INTEGER NOT NULL,
        PRIMARY KEY (message_id, recipient_identity_id)
      );

      CREATE INDEX IF NOT EXISTS idx_deliveries_status
        ON message_deliveries(status, last_attempt_at);
      CREATE INDEX IF NOT EXISTS idx_deliveries_message_status
        ON message_deliveries(message_id, status);

      CREATE TABLE IF NOT EXISTS group_crypto_meta (
        group_id TEXT PRIMARY KEY NOT NULL,
        committed_generation_id TEXT NOT NULL DEFAULT '0',
        held_generation_id TEXT,
        group_mergle_root TEXT
      );

      CREATE TABLE IF NOT EXISTS group_view_records (
        group_id TEXT NOT NULL,
        member_id TEXT NOT NULL,
        status TEXT NOT NULL,
        grant_chain_digest TEXT NOT NULL DEFAULT '',
        leave_tombstone_fp TEXT,
        event_time INTEGER NOT NULL,
        signature TEXT NOT NULL DEFAULT '',
        signer_identity TEXT NOT NULL DEFAULT '',
        PRIMARY KEY (group_id, member_id)
      );

      CREATE TABLE IF NOT EXISTS p2p_session_meta (
        peer_identity_id TEXT PRIMARY KEY NOT NULL,
        send_n INTEGER NOT NULL DEFAULT 0,
        recv_n INTEGER NOT NULL DEFAULT 0,
        their_dh_pub TEXT,
        our_dh_pub TEXT,
        updated_at INTEGER NOT NULL
      );
    `);
    current = 5;
  }

  if (current < 6) {
    const addCol = async (sql: string) => {
      try {
        await db.execAsync(sql);
      } catch {
        // column may already exist
      }
    };
    await addCol(`ALTER TABLE message_deliveries ADD COLUMN next_attempt_at INTEGER`);
    await addCol(
      `ALTER TABLE message_deliveries ADD COLUMN backfill INTEGER NOT NULL DEFAULT 0`
    );
    await addCol(
      `CREATE INDEX IF NOT EXISTS idx_deliveries_next ON message_deliveries(status, next_attempt_at)`
    );
    await addCol(
      `ALTER TABLE groups ADD COLUMN group_root_public_key TEXT NOT NULL DEFAULT ''`
    );
    await addCol(
      `ALTER TABLE group_view_records ADD COLUMN grant_chain_json TEXT NOT NULL DEFAULT ''`
    );
    current = 6;
  }

  if (current < 7) {
    const addCol = async (sql: string) => {
      try {
        await db.execAsync(sql);
      } catch {
        // column may already exist
      }
    };
    // Reply endpoint so owner can send invite/deny without NSD on the applicant.
    await addCol(`ALTER TABLE group_join_requests ADD COLUMN reply_host TEXT`);
    await addCol(`ALTER TABLE group_join_requests ADD COLUMN reply_port INTEGER`);
    current = 7;
  }

  if (current < 8) {
    await db.execAsync(`
      CREATE TABLE IF NOT EXISTS activity_notices (
        id TEXT PRIMARY KEY NOT NULL,
        kind TEXT NOT NULL,
        tab TEXT NOT NULL,
        title TEXT NOT NULL,
        body TEXT NOT NULL,
        peer_identity_id TEXT,
        group_id TEXT,
        created_at INTEGER NOT NULL,
        dismissed_at INTEGER
      );
      CREATE INDEX IF NOT EXISTS idx_activity_notices_open
        ON activity_notices(tab, dismissed_at, created_at DESC);
    `);
    current = 8;
  }

  if (current < 9) {
    const addCol = async (sql: string) => {
      try {
        await db.execAsync(sql);
      } catch {
        // column may already exist
      }
    };
    // Per-member group grant pubkey (agent.13) — distinct from identity public_key.
    await addCol(
      `ALTER TABLE group_members ADD COLUMN grant_public_key TEXT NOT NULL DEFAULT ''`
    );
    await addCol(
      `ALTER TABLE group_join_requests ADD COLUMN grant_public_key TEXT NOT NULL DEFAULT ''`
    );
    current = 9;
  }

  if (current < 10) {
    await db.execAsync(`
      CREATE TABLE IF NOT EXISTS file_transfers (
        file_id TEXT PRIMARY KEY NOT NULL,
        message_id TEXT NOT NULL,
        file_name TEXT NOT NULL,
        file_size INTEGER NOT NULL,
        file_hash TEXT NOT NULL,
        mime TEXT NOT NULL DEFAULT 'application/octet-stream',
        local_uri TEXT,
        bytes_transferred INTEGER NOT NULL DEFAULT 0,
        status TEXT NOT NULL,
        direction TEXT NOT NULL,
        peer_identity_id TEXT,
        group_id TEXT,
        created_at INTEGER NOT NULL,
        updated_at INTEGER NOT NULL
      );
      CREATE INDEX IF NOT EXISTS idx_file_transfers_message
        ON file_transfers(message_id);
      CREATE INDEX IF NOT EXISTS idx_file_transfers_status
        ON file_transfers(status, updated_at DESC);
    `);
    current = 10;
  }

  if (current < 11) {
    try {
      await db.execAsync(
        `ALTER TABLE identities ADD COLUMN avatar_id INTEGER NOT NULL DEFAULT 1`
      );
    } catch {
      // column may already exist
    }
    current = 11;
  }

  if (current < 12) {
    const addCol = async (sql: string) => {
      try {
        await db.execAsync(sql);
      } catch {
        // column may already exist
      }
    };
    await addCol(`ALTER TABLE file_announcements ADD COLUMN pull_host TEXT`);
    await addCol(`ALTER TABLE file_announcements ADD COLUMN pull_port INTEGER`);
    await addCol(`ALTER TABLE file_announcements ADD COLUMN pull_quic_port INTEGER`);
    await addCol(`ALTER TABLE file_announcements ADD COLUMN pull_quic_cert_fp TEXT`);
    current = 12;
  }

  if (current < 13) {
    const addCol = async (sql: string) => {
      try {
        await db.execAsync(sql);
      } catch {
        // column may already exist
      }
    };
    await addCol(
      `ALTER TABLE group_members ADD COLUMN enc_public_key TEXT NOT NULL DEFAULT ''`
    );
    await addCol(
      `ALTER TABLE group_join_requests ADD COLUMN enc_public_key TEXT NOT NULL DEFAULT ''`
    );
    current = 13;
  }

  if (current < 14) {
    // Chat open path: recent-window ORDER BY order_id DESC LIMIT N.
    // Drop plaintext index (indexes every body — huge, unused by open queries).
    // Rebuild (conversation|group, order_id DESC) for LIMIT-recent scans.
    // Deliveries: (message_id, status) for group received-count join.
    await db.execAsync(`
      DROP INDEX IF EXISTS idx_messages_plaintext;
      DROP INDEX IF EXISTS idx_messages_conversation;
      DROP INDEX IF EXISTS idx_messages_group;
      CREATE INDEX IF NOT EXISTS idx_messages_conversation
        ON messages(conversation_id, order_id DESC);
      CREATE INDEX IF NOT EXISTS idx_messages_group
        ON messages(group_id, order_id DESC);
      CREATE INDEX IF NOT EXISTS idx_deliveries_message_status
        ON message_deliveries(message_id, status);
      ANALYZE messages;
      ANALYZE message_deliveries;
    `);
    current = 14;
  }

  if (current < 15) {
    // Single JSON layout field: measured row h + image w/ih for warm opens.
    try {
      await db.execAsync(`ALTER TABLE messages ADD COLUMN layout_meta TEXT`);
    } catch {
      // column may already exist after a partial migrate
    }
    current = 15;
  }

  if (current < 16) {
    // One sealed copy per (message × recipient). Ordinary outbox retries must
    // replay this exact ratchet envelope instead of consuming another key.
    try {
      await db.execAsync(`ALTER TABLE message_deliveries ADD COLUMN sealed_ciphertext TEXT`);
    } catch {
      // column may already exist after a partial migrate
    }
    current = 16;
  }

  if (current < 17) {
    // Group-wide truth is local `delivering`; per-recipient terminal truth is
    // `received`. P2P keeps `delivered` and is changed only by its final ACK.
    await db.execAsync(`
      UPDATE message_deliveries
         SET status = 'received'
       WHERE status = 'delivered'
         AND message_id IN (
           SELECT message_id FROM messages WHERE group_id IS NOT NULL
         );
      UPDATE messages
         SET delivery_status = 'delivering'
       WHERE group_id IS NOT NULL
         AND is_outgoing = 1
         AND delivery_status IN ('sent', 'delivered');
    `);
    current = 17;
  }

  if (current < 18) {
    try {
      await db.execAsync(`ALTER TABLE message_deliveries ADD COLUMN receipt_token TEXT`);
    } catch {
      // column may already exist after a partial migrate
    }
    await db.execAsync(
      `CREATE UNIQUE INDEX IF NOT EXISTS idx_deliveries_receipt_token
         ON message_deliveries(receipt_token) WHERE receipt_token IS NOT NULL`
    );
    current = 18;
  }

  if (current < 19) {
    const columns = await db.getAllAsync<{ name: string }>(`PRAGMA table_info(messages)`);
    if (!columns.some((column) => column.name === 'received_count')) {
      await db.execAsync(
        `ALTER TABLE messages ADD COLUMN received_count INTEGER NOT NULL DEFAULT 0`
      );
    }
    await db.execAsync(MESSAGE_RECEIVED_COUNT_TRIGGERS_SQL);
    current = 19;
  }

  if (current < 20) {
    // Public plazas never enter ordinary group crypto/outbox/ACK tables.
    await db.execAsync(`
      CREATE TABLE IF NOT EXISTS plaza_subscriptions (
        owner_id TEXT NOT NULL, plaza_id TEXT NOT NULL, name TEXT NOT NULL,
        nickname TEXT NOT NULL, joined_at INTEGER NOT NULL, joined INTEGER NOT NULL DEFAULT 1,
        unread INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL,
        PRIMARY KEY(owner_id, plaza_id)
      );
      CREATE TABLE IF NOT EXISTS plaza_messages (
        owner_id TEXT NOT NULL, plaza_id TEXT NOT NULL, message_id TEXT NOT NULL,
        envelope TEXT NOT NULL, local_uri TEXT, mine INTEGER NOT NULL,
        status TEXT NOT NULL, received_at INTEGER NOT NULL,
        PRIMARY KEY(owner_id, plaza_id, message_id)
      );
      CREATE INDEX IF NOT EXISTS idx_plaza_messages_tail
        ON plaza_messages(owner_id, plaza_id, received_at DESC, message_id DESC);
    `);
  }
  if (current < 21) {
    const columns = await db.getAllAsync<{ name: string }>('PRAGMA table_info(plaza_messages)');
    if (!columns.some((column) => column.name === 'reply_to_message_id')) {
      await db.execAsync('ALTER TABLE plaza_messages ADD COLUMN reply_to_message_id TEXT');
    }
    if (!columns.some((column) => column.name === 'reply_count')) {
      await db.execAsync('ALTER TABLE plaza_messages ADD COLUMN reply_count INTEGER NOT NULL DEFAULT 0');
    }
    await db.execAsync(`
      CREATE INDEX IF NOT EXISTS idx_plaza_messages_reply_parent
        ON plaza_messages(owner_id, plaza_id, reply_to_message_id, received_at, message_id);
      CREATE TABLE IF NOT EXISTS plaza_likes (
        owner_id TEXT NOT NULL, plaza_id TEXT NOT NULL, target_message_id TEXT NOT NULL,
        like_id TEXT NOT NULL, nickname TEXT NOT NULL, created_at INTEGER NOT NULL,
        mine INTEGER NOT NULL DEFAULT 0,
        PRIMARY KEY(owner_id, plaza_id, like_id)
      );
      CREATE INDEX IF NOT EXISTS idx_plaza_likes_target
        ON plaza_likes(owner_id, plaza_id, target_message_id, like_id);
      CREATE UNIQUE INDEX IF NOT EXISTS idx_plaza_likes_one_local_per_post
        ON plaza_likes(owner_id, plaza_id, target_message_id) WHERE mine = 1;
    `);
    await db.execAsync(`
      UPDATE plaza_messages SET reply_to_message_id = json_extract(envelope, '$.quote.messageId')
        WHERE reply_to_message_id IS NULL AND json_extract(envelope, '$.quote.messageId') IS NOT NULL;
      UPDATE plaza_messages SET reply_count = (
        SELECT COUNT(*) FROM plaza_messages AS reply
        WHERE reply.owner_id = plaza_messages.owner_id AND reply.plaza_id = plaza_messages.plaza_id
          AND reply.reply_to_message_id = plaza_messages.message_id
      );
    `);
  }
  if (current < 22) {
    const columns = await db.getAllAsync<{ name: string }>('PRAGMA table_info(group_members)');
    if (!columns.some((column) => column.name === 'nickname_is_custom')) {
      await db.execAsync('ALTER TABLE group_members ADD COLUMN nickname_is_custom INTEGER NOT NULL DEFAULT 0');
    }
  }
  if (current < 23) {
    await db.execAsync(`
      CREATE TABLE IF NOT EXISTS blocked_chats (
        owner_id TEXT NOT NULL,
        target_type TEXT NOT NULL CHECK (target_type IN ('peer', 'group', 'plaza')),
        target_id TEXT NOT NULL,
        created_at INTEGER NOT NULL,
        PRIMARY KEY (owner_id, target_type, target_id)
      );
      CREATE INDEX IF NOT EXISTS idx_blocked_chats_owner ON blocked_chats(owner_id, target_type);
    `);
  }
  if (current < 24) {
    const columns = await db.getAllAsync<{ name: string }>('PRAGMA table_info(messages)');
    if (!columns.some((column) => column.name === 'retry_until')) {
      try {
        await db.execAsync('ALTER TABLE messages ADD COLUMN retry_until INTEGER');
      } catch (error) {
        const updated = await db.getAllAsync<{ name: string }>('PRAGMA table_info(messages)');
        if (!updated.some((column) => column.name === 'retry_until')) throw error;
      }
    }
  }
  await db.execAsync(`PRAGMA user_version = ${DATABASE_VERSION}`);
  diag('db/migrate', 'ready', { version: DATABASE_VERSION, ms: Date.now() - migrationStartedAt });
}
