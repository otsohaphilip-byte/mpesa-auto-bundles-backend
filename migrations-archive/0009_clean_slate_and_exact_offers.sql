-- Scanford Zion Enterprise (Till 1731432, Shortcode 1260696, SIM 1 / sub-1 / 0181678731)
-- Sequential migration after 0008_reset_history_and_replace_offers.sql:
-- 1. Hard-wipes all stale orders, queue/dispatch rows, sync logs, confirmations, and dedup keys.
-- 2. Resets auto-increment sequences & records a fresh history_reset_epoch so Android wipes local cache.
-- 3. Drops cross-category UNIQUE(price, time_window) index so 1.5GB_3hrs (52) & 50mins_Midnyut (52) coexist.
-- 4. Deletes ALL existing rows from offers and inserts ONLY the exact 31 verbatim offers
--    (decimal points '.' in names, '*' and '#' and 'BF' preserved verbatim in every USSD template).

DELETE FROM orders;
DELETE FROM sync_logs;
DELETE FROM c2b_confirmations;
DELETE FROM dedup_keys;

DELETE FROM sqlite_sequence WHERE name IN ('orders', 'sync_logs', 'c2b_confirmations', 'offers');

INSERT INTO admin_settings (key, value, updated_at)
VALUES ('history_reset_epoch', '2027-01-v9-' || strftime('%Y-%m-%dT%H:%M:%fZ', 'now'), datetime('now'))
ON CONFLICT(key) DO UPDATE SET
  value = excluded.value,
  updated_at = datetime('now');

DELETE FROM admin_settings WHERE key IN ('airtime_used_today_kes', 'daily_orders_count');

DROP INDEX IF EXISTS idx_offers_active_price_window;
CREATE INDEX IF NOT EXISTS idx_offers_price_window_lookup ON offers(price, time_window);

DELETE FROM offers;

-- DATA (13 offers, default sim_slot: 1 / sub-1)
INSERT INTO offers (code, name, category, price, agent_kes, ussd_code, time_window, sim_slot, validity, active, approval_status, updated_at) VALUES
  ('DATA_1_5GB_3HRS', '1.5GB_3hrs', 'data', 52, 50, '*180*5*2*BF*7*1#', 'all_day', 1, '3 Hours', 1, 'approved', datetime('now')),
  ('DATA_8GB_400MINS_30D', '8GB + 400 mins 30 days', 'data', 1004, 1000, '*180*5*2*BF*0*6*1#', 'all_day', 1, '30 Days', 1, 'approved', datetime('now')),
  ('DATA_7GB_30D', '7GB 30 days', 'data', 509, 500, '*180*5*2*BF*0*3*1#', 'all_day', 1, '30 Days', 1, 'approved', datetime('now')),
  ('DATA_750MBS_50SMS_24H', '750MBs_50SMS - 24Hrs', 'data', 50, 50, '*180*5*2*BF*3*1#', 'all_day', 1, '24 Hours', 1, 'approved', datetime('now')),
  ('DATA_400MB_7D', '400MB - 7Days', 'data', 49, 50, '*180*5*2*BF*4*1#', 'all_day', 1, '7 Days', 1, 'approved', datetime('now')),
  ('DATA_250MB_24H', '250MB - 24Hrs', 'data', 20, 20, '*180*5*2*BF*2*1#', 'all_day', 1, '24 Hours', 1, 'approved', datetime('now')),
  ('DATA_21GB_3D', '21 GB 3days', 'data', 1005, 1000, '*180*5*2*BF*0*5*1#', 'all_day', 1, '3 Days', 1, 'approved', datetime('now')),
  ('DATA_2_5GB_30D', '2.5 GB 30days', 'data', 254, 255, '*180*5*2*BF*0*1*1#', 'all_day', 1, '30 Days', 1, 'approved', datetime('now')),
  ('DATA_1GB_MIDNIGHT', '1GB - Till Midnight', 'data', 55, 55, '*180*5*2*BF*6*1#', 'all_day', 1, 'Midnight', 1, 'approved', datetime('now')),
  ('DATA_1GB_1HR', '1GB - 1Hr', 'data', 19, 20, '*180*5*2*BF*1*1#', 'all_day', 1, '1 Hour', 1, 'approved', datetime('now')),
  ('DATA_1GB_1HR_TUNUKIWA', '1GB - 1Hr Tunukiwa', 'data', 21, 20, '*544*12*1*BF*1#', 'all_day', 1, '1 Hour', 1, 'approved', datetime('now')),
  ('DATA_2GB_24HR_TUNUKIWA', '2GB - 24Hr Tunukiwa', 'data', 104, 100, '*544*12*0*BF*1*1#', 'all_day', 1, '24 Hours', 1, 'approved', datetime('now')),
  ('DATA_1_5GB_24HRS', '1.5GB - 24Hrs', 'data', 99, 99, '*180*5*2*BF*5*1#', 'all_day', 1, '24 Hours', 1, 'approved', datetime('now'));

-- SMS (8 offers, default sim_slot: 1 / sub-1)
INSERT INTO offers (code, name, category, price, agent_kes, ussd_code, time_window, sim_slot, validity, active, approval_status, updated_at) VALUES
  ('SMS_UNLIMITED_DAILY', 'Unlimited SMS daily', 'sms', 25, 20, '*188*8*1*3*BF*1*2#', 'all_day', 1, '24 Hours', 1, 'approved', datetime('now')),
  ('SMS_UNLIMITED_7D', 'Unlimited SMS 7days', 'sms', 54, 50, '*188*8*2*3*BF*1*2#', 'all_day', 1, '7 Days', 1, 'approved', datetime('now')),
  ('SMS_3500_1MONTH', '3500 SMS 1 MONTH', 'sms', 205, 200, '*188*8*3*2*BF*1*2#', 'all_day', 1, '30 Days', 1, 'approved', datetime('now')),
  ('SMS_200_24HRS', '200SMS - 24Hrs', 'sms', 10, 10, '*188*8*1*2*BF*1*2#', 'all_day', 1, '24 Hours', 1, 'approved', datetime('now')),
  ('SMS_1500_1MONTH', '1500SMS - 1Month', 'sms', 101, 100, '*188*8*3*1*BF*1*2#', 'all_day', 1, '30 Days', 1, 'approved', datetime('now')),
  ('SMS_1000_7DAYS', '1000SMS - 7Days', 'sms', 30, 30, '*188*8*2*2*BF*1*2#', 'all_day', 1, '7 Days', 1, 'approved', datetime('now')),
  ('SMS_100_7DAYS', '100 SMS 7days', 'sms', 24, 20, '*188*8*2*1*BF*1*2#', 'all_day', 1, '7 Days', 1, 'approved', datetime('now')),
  ('SMS_20_24HRS', '20SMS - 24Hrs', 'sms', 5, 5, '*188*8*1*1*BF*1*2#', 'all_day', 1, '24 Hours', 1, 'approved', datetime('now'));

-- MINUTES (10 offers, default sim_slot: 1 / sub-1)
INSERT INTO offers (code, name, category, price, agent_kes, ussd_code, time_window, sim_slot, validity, active, approval_status, updated_at) VALUES
  ('MIN_50_MIDNYUT', '50mins_Midnyut', 'minutes', 52, 50, '*444*7*9*9*BF*6*2*1#', 'all_day', 1, 'Midnight', 1, 'approved', datetime('now')),
  ('MIN_45_3HRS', '45mins_3hrs', 'minutes', 23, 20, '*444*#*3*1*BF*1*2*1#', 'all_day', 1, '3 Hours', 1, 'approved', datetime('now')),
  ('MIN_9000_30D', '9000 mins 30 days', 'minutes', 1010, 1000, '*444*5*9*8*7*3*BF*2*1#', 'all_day', 1, '30 Days', 1, 'approved', datetime('now')),
  ('MIN_500_2HRS_SMS', '500 mins - 2hrs ( mins + SMS)', 'minutes', 33, 30, '*444*5*2*3*BF*2*1#', 'all_day', 1, '2 Hours', 1, 'approved', datetime('now')),
  ('MIN_350_2HRS_SMS', '350mins - 2 hrs (mins + SMS)', 'minutes', 22, 20, '*444*5*1*3*BF*2*1#', 'all_day', 1, '2 Hours', 1, 'approved', datetime('now')),
  ('MIN_3500_7D', '3500 mins 7days', 'minutes', 505, 500, '*444*5*9*8*6*3*BF*2*1#', 'all_day', 1, '7 Days', 1, 'approved', datetime('now')),
  ('MIN_350_MIDNYUT', '350 mins Midnyut', 'minutes', 53, 50, '*444*5*3*3*BF*2*1#', 'all_day', 1, 'Midnight', 1, 'approved', datetime('now')),
  ('MIN_20000_30D', '20000 min 30days', 'minutes', 2020, 2000, '*444*5*1*98*8*3*BF*2*1#', 'all_day', 1, '30 Days', 1, 'approved', datetime('now')),
  ('MIN_1000_MIDNYUT', '1000 mins Midnyut', 'minutes', 105, 100, '*444*5*4*3*BF*2*1#', 'all_day', 1, 'Midnight', 1, 'approved', datetime('now')),
  ('MIN_1500_7D', '1500 mins 7days', 'minutes', 255, 250, '*444*5*5*3*BF*2*1#', 'all_day', 1, '7 Days', 1, 'approved', datetime('now'));
