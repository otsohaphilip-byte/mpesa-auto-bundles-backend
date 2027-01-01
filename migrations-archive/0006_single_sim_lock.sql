-- Single-SIM lock migration (SIM 1 only: sub-1, 0181678731)
-- Preserves all offers, custom USSD templates, prices, orders, and sync history.

INSERT INTO admin_settings (key, value, updated_at) VALUES
  ('active_sim_data', '1', datetime('now')),
  ('active_sim_tunukiwa', '1', datetime('now')),
  ('ussd_execution_line_sim', '1', datetime('now')),
  ('ussd_execution_line_sub_id', 'sub-1', datetime('now')),
  ('ussd_execution_line_label', 'SIM 1 (0181678731)', datetime('now')),
  ('dialing_line_phone', '0181678731', datetime('now'))
ON CONFLICT(key) DO UPDATE SET
  value = excluded.value,
  updated_at = datetime('now');

UPDATE offers
SET sim_slot = 1, updated_at = datetime('now')
WHERE sim_slot != 1;
