-- Additive migration: persistent TransID deduplication keys shared by Path A (Daraja C2B)
-- and Path B (Android M-Pesa SMS listener). Safe to re-run.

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
