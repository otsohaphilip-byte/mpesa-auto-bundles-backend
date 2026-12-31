-- Dual C2B + SMS TransID deduplication registry
-- Additive migration only: never drops, deletes, resets, or re-seeds existing offers.

CREATE TABLE IF NOT EXISTS dedup_transids (
  trans_id TEXT PRIMARY KEY,
  source TEXT NOT NULL DEFAULT 'unknown',
  created_at TEXT NOT NULL DEFAULT (datetime('now'))
);

CREATE INDEX IF NOT EXISTS idx_dedup_transids_created_at ON dedup_transids(created_at DESC);

INSERT OR IGNORE INTO admin_settings (key, value) VALUES
  ('dialing_line_phone', '0181678731'),
  ('ussd_execution_line_label', 'SIM 1 (0181678731)');
