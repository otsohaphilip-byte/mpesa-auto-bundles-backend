-- Scanford Zion Enterprise (scanfordzion_db / b69f24a9-4379-46df-9499-b4cc8e02353a)
-- NON-DESTRUCTIVE baseline reconciliation script for an existing production D1 database
-- whose `d1_migrations` table is empty while 31 offers, orders, and sync history exist.
--
-- GUARANTEES:
-- - ZERO DELETE, DROP TABLE, TRUNCATE, UPDATE offers, or sqlite_sequence resets.
-- - NEVER writes or modifies `history_reset_epoch` (so Android keeps local SQLite history).
-- - NEVER executes migrations 0002, 0008, 0009, or 0010.
-- - Leaves 0011_d1_single_source_of_truth.sql (`SELECT 1;`) pending so CI auto-deploy
--   passes the intact 0008/0009/0010 safety gate and verifies the pipeline end-to-end.
--
-- BEFORE RUNNING:
-- 1. Save a Time Travel bookmark:
--    npx --yes wrangler@3.114.17 d1 time-travel info scanfordzion_db --remote --config wrangler.jsonc
-- 2. Export full remote SQL backup:
--    npx --yes wrangler@3.114.17 d1 export scanfordzion_db --remote --config wrangler.jsonc --output backups/scanfordzion_db_pre_reconcile.sql
-- 3. Check live columns (`PRAGMA table_info(offers|orders|sync_logs); PRAGMA index_list(offers);`)
--    and run any missing conditional ALTER TABLE statements from the bottom comments FIRST.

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

-- Baseline-mark 0001-0010 in d1_migrations WITHOUT executing destructive SQL.
-- Intentionally leaves 0011_d1_single_source_of_truth.sql (`SELECT 1;`) pending.
INSERT OR IGNORE INTO d1_migrations (name) VALUES
  ('0001_init.sql'),
  ('0002_seed_offers.sql'),
  ('0003_execution_lines.sql'),
  ('0004_dedup_keys.sql'),
  ('0005_dedup_transids.sql'),
  ('0006_single_sim_lock.sql'),
  ('0007_ussd_response.sql'),
  ('0008_reset_history_and_replace_offers.sql'),
  ('0009_clean_slate_and_exact_offers.sql'),
  ('0010_replace_exact_31_offers.sql');

-- CONDITIONAL (run separately ONLY for objects confirmed missing by PRAGMA table_info / index_list):
-- ALTER TABLE orders ADD COLUMN execution_line TEXT;        -- if missing on orders (0003)
-- ALTER TABLE sync_logs ADD COLUMN execution_line TEXT;     -- if missing on sync_logs (0003)
-- ALTER TABLE offers ADD COLUMN retry_limit INTEGER NOT NULL DEFAULT 2; -- if missing on offers (0003)
-- ALTER TABLE orders ADD COLUMN ussd_response TEXT;         -- if missing on orders (0007)
-- DROP INDEX IF EXISTS idx_offers_active_price_window;      -- if legacy unique index exists on offers
-- CREATE INDEX IF NOT EXISTS idx_offers_price_window_lookup ON offers(price, time_window);       -- if offers has `price`
-- CREATE INDEX IF NOT EXISTS idx_offers_price_window_lookup ON offers(agent_price, time_window); -- if offers has `agent_price`
