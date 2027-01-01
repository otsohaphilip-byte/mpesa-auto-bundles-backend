-- Scanford Zion Enterprise (scanfordzion_db / b69f24a9-4379-46df-9499-b4cc8e02353a)
-- STRICTLY ADDITIVE baseline SQL (does NOT mark d1_migrations unconditionally!).
--
-- IMPORTANT:
-- - Do NOT mark migrations 0001-0010 in d1_migrations until all required non-destructive
--   effects for 0001-0007 are verified present in live D1.
-- - Run `node scripts/reconcile-d1-baseline.js` (read-only audit by default), then
--   `node scripts/reconcile-d1-baseline.js --apply` to:
--     1. Capture Time Travel bookmark & full SQL export backup
--     2. Inspect live PRAGMA table_info / index_list / row counts
--     3. Apply ONLY genuinely missing additive columns, tables, indexes, and SIM 1 defaults
--     4. Re-verify EVERY 0001-0007 requirement live (fail closed if anything is missing)
--     5. Record 0001-0010 in d1_migrations ONLY after verification passes (leaving 0011 pending)
--     6. Re-verify row counts match pre-run counts identically & history_reset_epoch is untouched
--
-- GUARANTEES:
-- - ZERO DELETE, DROP TABLE, TRUNCATE, UPDATE offers, or sqlite_sequence resets.
-- - NEVER writes or modifies `history_reset_epoch`.
-- - NEVER executes migrations 0002, 0008, 0009, or 0010.

CREATE TABLE IF NOT EXISTS d1_migrations (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  name TEXT UNIQUE,
  applied_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL
);

-- Missing non-unique lookup indexes from 0001_init.sql
CREATE INDEX IF NOT EXISTS idx_orders_status ON orders(status);
CREATE INDEX IF NOT EXISTS idx_orders_msisdn ON orders(customer_phone);
CREATE INDEX IF NOT EXISTS idx_orders_created_at ON orders(created_at DESC);
CREATE INDEX IF NOT EXISTS idx_sync_logs_trans_id ON sync_logs(trans_id);
CREATE INDEX IF NOT EXISTS idx_sync_logs_created_at ON sync_logs(created_at DESC);

-- Ensure dedup_keys + missing index from 0004_dedup_keys.sql
CREATE TABLE IF NOT EXISTS dedup_keys (
  trans_id TEXT PRIMARY KEY,
  source TEXT NOT NULL DEFAULT 'unknown',
  amount REAL,
  customer_phone TEXT,
  first_seen_at TEXT NOT NULL DEFAULT (datetime('now')),
  last_seen_at TEXT NOT NULL DEFAULT (datetime('now')),
  hit_count INTEGER NOT NULL DEFAULT 1
);
CREATE INDEX IF NOT EXISTS idx_dedup_keys_first_seen ON dedup_keys(first_seen_at DESC);

-- Missing additive table + index from 0005_dedup_transids.sql
CREATE TABLE IF NOT EXISTS dedup_transids (
  trans_id TEXT PRIMARY KEY,
  source TEXT NOT NULL DEFAULT 'unknown',
  created_at TEXT NOT NULL DEFAULT (datetime('now'))
);
CREATE INDEX IF NOT EXISTS idx_dedup_transids_created_at ON dedup_transids(created_at DESC);

-- Preserve ALL existing admin_settings; insert only missing SIM 1 defaults (no DO UPDATE).
INSERT OR IGNORE INTO admin_settings (key, value) VALUES
  ('active_sim_data', '1'),
  ('active_sim_tunukiwa', '1'),
  ('ussd_execution_line_sim', '1'),
  ('ussd_execution_line_sub_id', 'sub-1'),
  ('ussd_execution_line_label', 'SIM 1 (0181678731)'),
  ('dialing_line_phone', '0181678731'),
  ('dialing_msisdn', '0181678731');
