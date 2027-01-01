-- Scanford Zion Enterprise (Till 1731432, Shortcode 1260696)
-- Cloudflare D1 (SQLite) Schema with TransID Idempotency & Sync Audit

PRAGMA foreign_keys = ON;

CREATE TABLE IF NOT EXISTS admin_settings (
  key TEXT PRIMARY KEY,
  value TEXT NOT NULL,
  updated_at TEXT NOT NULL DEFAULT (datetime('now'))
);

CREATE TABLE IF NOT EXISTS resellers (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  name TEXT NOT NULL,
  phone TEXT NOT NULL UNIQUE,
  status TEXT NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'active', 'suspended')),
  created_at TEXT NOT NULL DEFAULT (datetime('now'))
);

CREATE TABLE IF NOT EXISTS reseller_credentials (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  reseller_id INTEGER NOT NULL UNIQUE REFERENCES resellers(id) ON DELETE CASCADE,
  password_hash TEXT NOT NULL,
  created_at TEXT NOT NULL DEFAULT (datetime('now'))
);

CREATE TABLE IF NOT EXISTS offers (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  code TEXT NOT NULL UNIQUE,
  name TEXT NOT NULL,
  category TEXT NOT NULL CHECK (category IN ('data', 'tunukiwa', 'sms', 'minutes')),
  price REAL NOT NULL CHECK (price > 0),
  agent_kes REAL NOT NULL CHECK (agent_kes >= 0),
  ussd_code TEXT NOT NULL,
  time_window TEXT NOT NULL DEFAULT 'all_day' CHECK (time_window IN ('12am-7pm', '7pm-11pm', 'all_day')),
  sim_slot INTEGER NOT NULL DEFAULT 1 CHECK (sim_slot IN (1, 2)),
  validity TEXT NOT NULL,
  active INTEGER NOT NULL DEFAULT 1,
  approval_status TEXT NOT NULL DEFAULT 'approved' CHECK (approval_status IN ('pending', 'approved', 'rejected')),
  reseller_id INTEGER REFERENCES resellers(id) ON DELETE SET NULL,
  created_at TEXT NOT NULL DEFAULT (datetime('now')),
  updated_at TEXT NOT NULL DEFAULT (datetime('now'))
);

CREATE UNIQUE INDEX IF NOT EXISTS idx_offers_active_price_window
  ON offers(price, time_window)
  WHERE active = 1 AND approval_status = 'approved';

CREATE TABLE IF NOT EXISTS c2b_confirmations (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  trans_id TEXT NOT NULL UNIQUE,
  transaction_type TEXT,
  trans_time TEXT,
  amount REAL NOT NULL,
  business_short_code TEXT,
  bill_ref_number TEXT,
  msisdn TEXT NOT NULL,
  first_name TEXT,
  middle_name TEXT,
  last_name TEXT,
  raw_payload TEXT NOT NULL,
  received_at TEXT NOT NULL DEFAULT (datetime('now'))
);

CREATE TABLE IF NOT EXISTS orders (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  order_reference TEXT NOT NULL UNIQUE,
  trans_id TEXT UNIQUE,
  offer_id INTEGER REFERENCES offers(id) ON DELETE SET NULL,
  offer_name TEXT NOT NULL,
  category TEXT NOT NULL DEFAULT 'data',
  customer_phone TEXT NOT NULL,
  customer_name TEXT,
  amount REAL NOT NULL CHECK (amount > 0),
  agent_kes REAL NOT NULL DEFAULT 0,
  sim_slot INTEGER NOT NULL DEFAULT 1 CHECK (sim_slot IN (1, 2)),
  ussd_code TEXT,
  status TEXT NOT NULL DEFAULT 'queued' CHECK (status IN ('queued', 'dialing', 'fulfilled', 'failed', 'manual_review')),
  channel TEXT NOT NULL DEFAULT 'ussd_single_shot' CHECK (channel IN ('ussd_single_shot', 'accessibility_fallback', 'aggregator_route_b', 'manual')),
  sync_state TEXT NOT NULL DEFAULT 'synced' CHECK (sync_state IN ('local_only', 'pending_sync', 'synced', 'conflict')),
  retry_count INTEGER NOT NULL DEFAULT 0,
  last_error TEXT,
  source_device TEXT,
  created_at TEXT NOT NULL DEFAULT (datetime('now')),
  updated_at TEXT NOT NULL DEFAULT (datetime('now'))
);

CREATE INDEX IF NOT EXISTS idx_orders_status ON orders(status);
CREATE INDEX IF NOT EXISTS idx_orders_msisdn ON orders(customer_phone);
CREATE INDEX IF NOT EXISTS idx_orders_created_at ON orders(created_at DESC);

CREATE TABLE IF NOT EXISTS sync_logs (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  trans_id TEXT,
  device_id TEXT NOT NULL,
  direction TEXT NOT NULL CHECK (direction IN ('device_to_d1', 'd1_to_device', 'daraja_c2b', 'admin_action')),
  sync_state TEXT NOT NULL CHECK (sync_state IN ('synced', 'duplicate_ignored', 'failed', 'pending_sync')),
  message TEXT,
  created_at TEXT NOT NULL DEFAULT (datetime('now'))
);

CREATE INDEX IF NOT EXISTS idx_sync_logs_trans_id ON sync_logs(trans_id);
CREATE INDEX IF NOT EXISTS idx_sync_logs_created_at ON sync_logs(created_at DESC);

-- Default enterprise settings
INSERT OR IGNORE INTO admin_settings (key, value) VALUES
  ('master_enabled', 'true'),
  ('enterprise_name', 'Scanford Zion Enterprise'),
  ('mpesa_till', '1731432'),
  ('mpesa_shortcode', '1260696'),
  ('active_sim_data', '1'),
  ('active_sim_tunukiwa', '2'),
  ('accessibility_fallback_enabled', 'true'),
  ('aggregator_route_b_enabled', 'false'),
  ('sms_auto_parse_enabled', 'true'),
  ('wake_lock_seconds', '25'),
  ('max_retries', '2');
