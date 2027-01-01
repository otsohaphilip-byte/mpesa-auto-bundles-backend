-- Scanford Zion Enterprise (scanfordzion_db / b69f24a9-4379-46df-9499-b4cc8e02353a)
-- STRICTLY ADDITIVE, IDEMPOTENT baseline SQL reference.
--
-- IMPORTANT:
-- - This file NEVER modifies `d1_migrations`, `offers`, `orders`, `sync_logs`,
--   `c2b_confirmations`, `dedup_keys`, `dedup_transids`, or `history_reset_epoch`.
-- - NEVER execute migrations 0008, 0009, or 0010, and NEVER record them in `d1_migrations`.
-- - NEVER blindly execute migrations 0001-0007 against production:
--     * 0002_seed_offers.sql inserts legacy BF_* offers into `offers`.
--     * 0003_execution_lines.sql and 0007_ussd_response.sql use bare ALTER TABLE ADD COLUMN
--       (SQLite lacks IF NOT EXISTS for ADD COLUMN), so apply only when PRAGMA table_info
--       confirms a column is absent.
--     * 0006_single_sim_lock.sql runs ON CONFLICT DO UPDATE and UPDATE offers.
-- - Recommended workflow:
--     1. Capture a Time Travel bookmark & remote D1 export backup.
--     2. Run `node scripts/reconcile-d1-baseline.js` (strictly read-only audit + additive plan).
--     3. Run `node scripts/apply-d1-additive-reconcile.js --dry-run` to review the exact
--        minimal additive SQL statements computed for the live schema.
--     4. Only after human review and backup, run `node scripts/apply-d1-additive-reconcile.js
--        --apply --confirm-backup=<bookmark-or-export-ref>` (and optionally `--reconcile-history`
--        to record ONLY verified non-destructive migrations 0003-0007, never 0001/0002/0008-0010).
--
-- GUARANTEES:
-- - ZERO DELETE, DROP TABLE, DROP INDEX, TRUNCATE, UPDATE, REPLACE, or sqlite_sequence resets.
-- - NEVER writes, overwrites, or deletes `history_reset_epoch`.
-- - NEVER executes or marks migrations 0002, 0008, 0009, or 0010.
-- - Inserts only missing `admin_settings` keys via `INSERT OR IGNORE` (preserves all existing values).
--
-- Conditional additive columns (DO NOT run blindly; run ONLY via PRAGMA table_info check
-- in `scripts/apply-d1-additive-reconcile.js`):
--   ALTER TABLE orders ADD COLUMN execution_line TEXT;
--   ALTER TABLE sync_logs ADD COLUMN execution_line TEXT;
--   ALTER TABLE offers ADD COLUMN retry_limit INTEGER NOT NULL DEFAULT 2;
--   ALTER TABLE orders ADD COLUMN ussd_response TEXT;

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

-- Non-unique cross-category lookup index on offers (does NOT drop any existing index or alter rows).
-- NOTE: Confirm whether live `offers` uses column `price` (0001 schema) or `agent_price`
-- (Worker ensureCoreTables schema) before executing manually; `apply-d1-additive-reconcile.js`
-- detects the live column name automatically via PRAGMA table_info(offers).
-- CREATE INDEX IF NOT EXISTS idx_offers_price_window_lookup ON offers(price, time_window);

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

-- Preserve ALL existing admin_settings; insert only missing base + SIM 1 defaults (no DO UPDATE).
-- `active_sim_tunukiwa` defaults to '1' (SIM 1 lock), never '2'.
INSERT OR IGNORE INTO admin_settings (key, value) VALUES
  ('master_enabled', 'true'),
  ('enterprise_name', 'SCANFORDZION ENTERPRISE'),
  ('mpesa_till', '1731432'),
  ('mpesa_shortcode', '1260696'),
  ('accessibility_fallback_enabled', 'true'),
  ('aggregator_route_b_enabled', 'false'),
  ('sms_auto_parse_enabled', 'true'),
  ('wake_lock_seconds', '25'),
  ('max_retries', '2'),
  ('active_sim_data', '1'),
  ('active_sim_tunukiwa', '1'),
  ('ussd_execution_line_sim', '1'),
  ('ussd_execution_line_sub_id', 'sub-1'),
  ('ussd_execution_line_label', 'SIM 1 (0181678731)'),
  ('dialing_line_phone', '0181678731'),
  ('dialing_msisdn', '0181678731');
