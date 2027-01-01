# Safe Additive D1 Reconciliation Strategy (`scanfordzion_db`)

Database: `scanfordzion_db` (`b69f24a9-4379-46df-9499-b4cc8e02353a`)

## Non-Negotiable Safety Rules

1. **Never delete, replace, rename, reseed, or modify** the 31 live offers or their codes.
2. **Preserve all existing rows** in `orders`, `sync_logs`, `c2b_confirmations`, `dedup_keys`, and `dedup_transids`.
3. **Never execute or falsely record** destructive migrations `0008_reset_history_and_replace_offers.sql`, `0009_clean_slate_and_exact_offers.sql`, or `0010_replace_exact_31_offers.sql`.
4. **Never blindly run `wrangler d1 migrations apply`** while any historical migration (`0001`–`0007`) is pending.
5. **Keep the deployment safety gate intact** — never weaken or bypass the `0008/0009/0010` abort check in `.github/workflows/cloudflare-worker.yml`.

## Migration Risk Matrix (`0001`–`0011`)

| Migration | Blind Execute Safe? | History Reconciliation Policy | Notes |
| --- | --- | --- | --- |
| `0001_init.sql` | **NO** (creates unique index `idx_offers_active_price_window` and sets `active_sim_tunukiwa='2'`) | **Do NOT auto-record** | Baseline tables/indexes/defaults are handled additively (`INSERT OR IGNORE`, with SIM 1 `'1'`). |
| `0002_seed_offers.sql` | **NO** (`INSERT OR IGNORE` legacy `BF_*` offers) | **NEVER execute or record** | Superseded by the 31 live offers. |
| `0003_execution_lines.sql` | **NO** (bare `ALTER TABLE ADD COLUMN` fails if present) | **Reconcile only after live verification** | `orders.execution_line`, `sync_logs.execution_line`, `offers.retry_limit`, and 3 `ussd_execution_line_*` keys. |
| `0004_dedup_keys.sql` | **Additive only** | **Reconcile only after live verification** | `dedup_keys` table (7 columns) + `idx_dedup_keys_first_seen`. |
| `0005_dedup_transids.sql` | **Additive only** | **Reconcile only after live verification** | `dedup_transids` table (3 columns) + `idx_dedup_transids_created_at` + `dialing_line_phone` + `ussd_execution_line_label`. |
| `0006_single_sim_lock.sql` | **NO** (`ON CONFLICT DO UPDATE` + `UPDATE offers`) | **Reconcile only if ALREADY verified** | Never runs `UPDATE offers`; only verified if all 6 SIM 1 settings match exactly and all offers already have `sim_slot`/`sim = 1`. |
| `0007_ussd_response.sql` | **NO** (bare `ALTER TABLE ADD COLUMN`) | **Reconcile only after live verification** | `orders.ussd_response`. |
| `0008_reset_history_and_replace_offers.sql` | **FORBIDDEN** | **NEVER execute or record** | Deletes `orders`, `sync_logs`, `c2b_confirmations`, `dedup_keys`, and `offers`. |
| `0009_clean_slate_and_exact_offers.sql` | **FORBIDDEN** | **NEVER execute or record** | Deletes history, resets `sqlite_sequence`, deletes `admin_settings` keys, replaces `offers`. |
| `0010_replace_exact_31_offers.sql` | **FORBIDDEN** | **NEVER execute or record** | Deletes `offers` and resets `sqlite_sequence`. |
| `0011_d1_single_source_of_truth.sql` | **No-op (`SELECT 1;`)** | Documentation marker only | Do not trigger blind `d1 migrations apply` while `0001`–`0010` remain unrecorded. |

## Production-Safe Repair Procedure

1. **Back up live D1 first (Time Travel + SQL export):**
   ```bash
   npx --yes wrangler@3.114.17 d1 time-travel info scanfordzion_db --config wrangler.jsonc
   npx --yes wrangler@3.114.17 d1 export scanfordzion_db --remote --config wrangler.jsonc --output=backup-scanfordzion.sql
   ```
2. **Run strictly read-only audit + additive plan:**
   ```bash
   node scripts/reconcile-d1-baseline.js
   node scripts/apply-d1-additive-reconcile.js --dry-run
   ```
   Review:
   - Exact row counts for all 6 business tables (`offers`, `orders`, `sync_logs`, `c2b_confirmations`, `dedup_keys`, `dedup_transids`).
   - Exact missing additive SQL statements (tables, non-unique indexes, conditional `ALTER TABLE ADD COLUMN`, `INSERT OR IGNORE` missing `admin_settings` defaults).
   - `manualReviewItems`: any conflicting existing setting values, any offers with `sim_slot != 1`, legacy `idx_offers_active_price_window`, or live offer catalogue diffs.
3. **Apply strictly additive changes (only after backup & human review):**
   ```bash
   node scripts/apply-d1-additive-reconcile.js --apply --confirm-backup=<time-travel-bookmark-or-backup-file>
   ```
   Guarantees enforced before and after execution:
   - Only allowlisted additive DDL and `INSERT OR IGNORE` for missing `admin_settings` defaults may run.
   - Zero `DELETE`, `DROP`, `TRUNCATE`, `UPDATE`, `REPLACE`, `sqlite_sequence`, `history_reset_epoch`, or `offers` row mutations.
   - Verifies identical row counts across all 6 business tables AND identical SHA-256 fingerprint across all live `offers` rows.
4. **Reconcile Wrangler migration history ONLY for verified non-destructive migrations (`0003`–`0007`):**
   ```bash
   node scripts/apply-d1-additive-reconcile.js --apply --reconcile-history --confirm-backup=<time-travel-bookmark-or-backup-file>
   ```
   - Never records `0001`, `0002`, `0008`, `0009`, `0010`, or `0011`.
   - Inserts into `d1_migrations` ONLY for migrations in `0003`–`0007` whose live effects are verified **100% present** and not already recorded.
   - Re-verifies zero row-count drift, identical offers SHA-256 fingerprint, unchanged `history_reset_epoch`, and zero destructive migrations in `d1_migrations`.
5. **Re-run read-only audit to confirm readiness:**
   ```bash
   node scripts/reconcile-d1-baseline.js --json
   ```
6. **Archive & Worker Deployment Policy:**
   - Historical migrations `0001`–`0010` are preserved byte-for-byte in `migrations-archive/` (see `migrations-archive/README.md`) so Wrangler no longer lists superseded or destructive files as pending against production `scanfordzion_db` (whose `d1_migrations` table is empty).
   - Active `migrations/` contains only `0011_d1_single_source_of_truth.sql` (documentation-only no-op `SELECT 1;`). All future migrations must be strictly additive and numbered `0012_...` or higher.
   - The `0008/0009/0010` and `0001`–`0007` abort gates remain fully intact in `.github/workflows/cloudflare-worker.yml`, and the workflow also fails closed if any archived file (`0001`–`0010`) is reintroduced into `migrations/`.
   - Live production offer codes are verified and authoritative — historical `0010` catalogue comparison is informational only and is **never** a deployment blocker.
   - After `scripts/reconcile-d1-baseline.js --json` confirms live schema, required SIM 1 settings, dedup tables, zero row-count drift, and zero destructive history entries (`safeToProceed === true`), the workflow deploys **Worker code only** without running `wrangler d1 migrations apply`.
