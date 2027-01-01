# Scanford Zion Enterprise — Bingwa Auto

Till **1731432** · Shortcode **1260696**

- **Cloudflare Worker + D1**: `wrangler.toml`, `wrangler.jsonc`, `src/worker.js`, `src/offers-data.js`, `migrations/0011_d1_single_source_of_truth.sql` (historical `0001`–`0010` preserved in `migrations-archive/`)
- **Admin Dashboard**: `admin.html` (synced to `public/admin.html` on `npm run build`) with 5 screens — Home & Control, Orders & Ledger, Offers Catalog (31 Bingwa Sokoni offers), Stats & Clients, and Settings & Redmi 14C Keep-Alive checklist
- **Logo Asset**: `public/app-logo.png` (served at both `/app-logo.png` and `/logo.png`)
- **Android Hybrid App**: `android-app/` (`SMS_RECEIVED` offline parser, SQLite `TransID` deduplication, `TelephonyManager.sendUssdRequest()` single-shot dispatch, scoped Accessibility fallback, Foreground Service with short WakeLocks, disabled-by-default `fulfillWithAggregator()` Route B hook)
- **APK Pipeline**: `.github/workflows/android-apk.yml`

## Cloudflare D1 Safety & Deploy Commands

```bash
npm run cf:d1:audit   # Strictly read-only live audit against scanfordzion_db
npm run cf:d1:plan    # Dry-run additive reconciliation plan (zero writes)
npm run test:d1-safety
npm run cf:deploy     # Deploy Worker code only (never executes historical 0001-0010)
```

See `scripts/d1-additive-reconcile-strategy.md` and `migrations-archive/README.md` before any D1 operation.

## Local Preview

```bash
npm run build
npm run dev
```
