-- Documentation / schema-safety migration:
-- Cloudflare D1 (`scanfordzion_db`) `offers` table is the single source of truth.
-- Never drop, recreate, truncate, or re-seed `offers` on deploy.
-- Worker dynamically detects existing column names (`agent_price`/`price`,
-- `safaricom_price`/`agent_kes`, `sim`/`sim_slot`) via PRAGMA table_info(offers).
SELECT 1;
