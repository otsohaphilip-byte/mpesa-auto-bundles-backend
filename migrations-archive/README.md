# Archived Historical D1 Migrations (`0001`–`0010`)

These historical SQL migration files were moved out of Wrangler's active `migrations/` directory **without deleting or modifying their contents** so that `wrangler d1 migrations list` no longer treats already-superseded or destructive scripts as pending against production `scanfordzion_db` (whose `d1_migrations` table is empty).

## Non-Negotiable Rules

1. **Do NOT move any file in this directory back into `migrations/`.**
2. **Do NOT execute `0001`, `0002`, `0008`, `0009`, or `0010` against production `scanfordzion_db`.**
3. **Do NOT falsely record `0008`, `0009`, or `0010` in `d1_migrations`.**
4. **All future production migrations** must be strictly additive, placed in `migrations/`, and numbered `0012_...` and higher.
5. **The 31 live production offers and their codes are verified and authoritative** — historical catalogue files here are kept strictly for audit/reference only, never as a deployment blocker or seed source.

## Archive Inventory

| File | Classification | Why Archived |
| --- | --- | --- |
| `0001_init.sql` | Baseline (superseded defaults/unique index) | Creates `idx_offers_active_price_window` and sets `active_sim_tunukiwa='2'` |
| `0002_seed_offers.sql` | Legacy seed (forbidden on prod) | Inserts legacy `BF_*` offers that do not match the 31 live offers |
| `0003_execution_lines.sql` | Historical schema alter | Uses bare `ALTER TABLE ADD COLUMN`; handled conditionally by `scripts/apply-d1-additive-reconcile.js` |
| `0004_dedup_keys.sql` | Historical additive table | Handled idempotently by `scripts/apply-d1-additive-reconcile.js` |
| `0005_dedup_transids.sql` | Historical additive table | Handled idempotently by `scripts/apply-d1-additive-reconcile.js` |
| `0006_single_sim_lock.sql` | Historical mutating lock | Uses `ON CONFLICT DO UPDATE` and `UPDATE offers` |
| `0007_ussd_response.sql` | Historical schema alter | Uses bare `ALTER TABLE ADD COLUMN`; handled conditionally by `scripts/apply-d1-additive-reconcile.js` |
| `0008_reset_history_and_replace_offers.sql` | **DESTRUCTIVE — NEVER RUN OR RECORD** | Deletes `orders`, `sync_logs`, `c2b_confirmations`, `dedup_keys`, and `offers` |
| `0009_clean_slate_and_exact_offers.sql` | **DESTRUCTIVE — NEVER RUN OR RECORD** | Deletes history, resets `sqlite_sequence`, deletes settings, replaces `offers` |
| `0010_replace_exact_31_offers.sql` | **DESTRUCTIVE — NEVER RUN OR RECORD** | Deletes `offers` and resets `sqlite_sequence` |

Active `migrations/` retains only `0011_d1_single_source_of_truth.sql` (documentation-only no-op `SELECT 1;`).
