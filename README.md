# Scanford Zion Enterprise — Bingwa Auto

Till **1731432** · Shortcode **1260696**

- **Cloudflare Worker + D1**: `wrangler.toml`, `src/worker.js`, `src/offers-data.js`, `migrations/0001_init.sql`, `migrations/0002_seed_offers.sql`
- **Admin Dashboard**: `admin.html` (synced to `public/admin.html` on `npm run build`) with 5 screens — Home & Control, Orders & Ledger, Offers Catalog (31 Bingwa Sokoni offers), Stats & Clients, and Settings & Redmi 14C Keep-Alive checklist
- **Logo Asset**: `public/app-logo.png` (served at both `/app-logo.png` and `/logo.png`)
- **Android Hybrid App**: `android-app/` (`SMS_RECEIVED` offline parser, SQLite `TransID` deduplication, `TelephonyManager.sendUssdRequest()` single-shot dispatch, scoped Accessibility fallback, Foreground Service with short WakeLocks, disabled-by-default `fulfillWithAggregator()` Route B hook)
- **APK Pipeline**: `.github/workflows/android-apk.yml`

## Cloudflare Deploy Commands

```bash
wrangler d1 create scanford_zion_bingwa_db
# Put the returned database_id into wrangler.toml
npm run cf:d1:migrate
wrangler d1 execute scanford_zion_bingwa_db --remote --file=migrations/0002_seed_offers.sql
wrangler secret put JWT_SECRET
wrangler secret put ADMIN_PHONE
wrangler secret put ADMIN_PASSWORD
wrangler secret put DARAJA_CONSUMER_KEY
wrangler secret put DARAJA_CONSUMER_SECRET
wrangler secret put DEVICE_SYNC_TOKEN
npm run cf:deploy
```

## Local Preview

```bash
npm run build
npm run dev
```
