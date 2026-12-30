-- Add USSD Execution Line identity & per-offer retry limit support
-- Keeps customer MSISDN and admin login phone strictly separate from execution line metadata.

ALTER TABLE orders ADD COLUMN execution_line TEXT;
ALTER TABLE sync_logs ADD COLUMN execution_line TEXT;
ALTER TABLE offers ADD COLUMN retry_limit INTEGER NOT NULL DEFAULT 2;

INSERT OR IGNORE INTO admin_settings (key, value) VALUES
  ('ussd_execution_line_sim', '1'),
  ('ussd_execution_line_sub_id', 'sub-1'),
  ('ussd_execution_line_label', 'Safaricom KE · Agent Line 1');
