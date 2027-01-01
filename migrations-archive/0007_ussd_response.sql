-- Additive migration: persist raw USSD response text on orders for SIM 1 / HyperOS dispatch diagnostics.
-- Does not modify existing offers or historical rows. Safe to apply once after 0006_single_sim_lock.sql.

ALTER TABLE orders ADD COLUMN ussd_response TEXT;
