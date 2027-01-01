#!/usr/bin/env node
/**
 * Fail-closed, non-destructive D1 baseline reconciliation runner for `scanfordzion_db`.
 *
 * Usage:
 *   node scripts/reconcile-d1-baseline.js          # Read-only verification & plan (default)
 *   node scripts/reconcile-d1-baseline.js --apply  # Backup -> apply missing additive DDL -> re-verify -> record 0001-0010 (leave 0011 pending)
 *
 * Safety guarantees:
 * - Never executes migrations 0002, 0008, 0009, or 0010.
 * - Never executes DELETE, DROP TABLE, TRUNCATE, UPDATE, REPLACE INTO, or sqlite_sequence resets.
 * - Never writes or alters `history_reset_epoch`.
 * - Never silently skips or mutates `offers.sim_slot` / `offers.sim` or overwrites existing `admin_settings`.
 * - Records 0001-0010 in `d1_migrations` ONLY AFTER live verification confirms EVERY required
 *   non-destructive baseline effect for 0001-0010 (including 0006 SIM 1 lock) is already satisfied.
 * - Verifies pre-run and post-run row counts match identically across all business tables,
 *   including `dedup_transids`.
 */

const { spawnSync } = require("child_process");
const crypto = require("crypto");
const fs = require("fs");
const path = require("path");

const WRANGLER_VERSION = "3.114.17";
const DB_NAME = "scanfordzion_db";
const EXPECTED_DB_ID = "b69f24a9-4379-46df-9499-b4cc8e02353a";
const APPLY = process.argv.includes("--apply");

const FORBIDDEN_SQL = /\b(DELETE|DROP\s+TABLE|TRUNCATE|UPDATE|sqlite_sequence|history_reset_epoch|REPLACE\s+INTO)\b/i;

const BUSINESS_TABLES = [
  "offers",
  "orders",
  "sync_logs",
  "c2b_confirmations",
  "dedup_keys",
  "dedup_transids"
];

const CORE_TABLES = [
  "d1_migrations",
  "admin_settings",
  "resellers",
  "reseller_credentials",
  ...BUSINESS_TABLES
];

// Required exact values from 0006_single_sim_lock.sql (SIM 1 / sub-1 / 0181678731).
const SIM_0006_REQUIRED_SETTINGS = [
  ["active_sim_data", "1"],
  ["active_sim_tunukiwa", "1"],
  ["ussd_execution_line_sim", "1"],
  ["ussd_execution_line_sub_id", "sub-1"],
  ["ussd_execution_line_label", "SIM 1 (0181678731)"],
  ["dialing_line_phone", "0181678731"]
];

// Safe INSERT OR IGNORE defaults (never overwrites existing values).
const SIM_SETTINGS_DEFAULTS = [
  ...SIM_0006_REQUIRED_SETTINGS,
  ["dialing_msisdn", "0181678731"]
];

const DEDUP_KEYS_COLUMNS = [
  "trans_id",
  "source",
  "amount",
  "customer_phone",
  "first_seen_at",
  "last_seen_at",
  "hit_count"
];

const DEDUP_TRANSIDS_COLUMNS = [
  "trans_id",
  "source",
  "created_at"
];

const BASELINE_MIGRATIONS_TO_RECORD = [
  "0001_init.sql",
  "0002_seed_offers.sql",
  "0003_execution_lines.sql",
  "0004_dedup_keys.sql",
  "0005_dedup_transids.sql",
  "0006_single_sim_lock.sql",
  "0007_ussd_response.sql",
  "0008_reset_history_and_replace_offers.sql",
  "0009_clean_slate_and_exact_offers.sql",
  "0010_replace_exact_31_offers.sql"
];

function redact(text) {
  return String(text || "")
    .replace(/(Bearer\s+)[^\s"']+/gi, "$1[REDACTED]")
    .replace(/("authorization"\s*:\s*")[^"]+"/gi, '$1[REDACTED]"')
    .replace(/(CLOUDFLARE_API_TOKEN=)[^\s]+/g, "$1[REDACTED]");
}

function assertConfigAndEnv() {
  if (!process.env.CLOUDFLARE_API_TOKEN || !process.env.CLOUDFLARE_ACCOUNT_ID) {
    throw new Error("Missing CLOUDFLARE_API_TOKEN or CLOUDFLARE_ACCOUNT_ID environment variable.");
  }
  const cfg = JSON.parse(fs.readFileSync("wrangler.jsonc", "utf8"));
  const db = (cfg.d1_databases || [])[0];
  if (!db || db.database_name !== DB_NAME || db.database_id !== EXPECTED_DB_ID) {
    throw new Error("wrangler.jsonc does not match expected scanfordzion_db / database_id.");
  }
}

function runWrangler(args, allowFail = false) {
  const res = spawnSync(
    "npx",
    ["--yes", `wrangler@${WRANGLER_VERSION}`, ...args],
    { encoding: "utf8", env: process.env }
  );
  if (res.status !== 0 && !allowFail) {
    throw new Error(`wrangler ${args.join(" ")} failed (exit ${res.status}):\n${redact(res.stderr || res.stdout)}`);
  }
  return res;
}

function queryD1(sql) {
  const res = runWrangler(["d1", "execute", DB_NAME, "--remote", "--config", "wrangler.jsonc", "--json", "--command", sql]);
  const parsed = JSON.parse(res.stdout);
  const first = Array.isArray(parsed) ? parsed[0] : parsed;
  return (first && Array.isArray(first.results)) ? first.results : [];
}

function execSafeSql(sql) {
  if (FORBIDDEN_SQL.test(sql)) {
    throw new Error(`ABORTED: Refusing forbidden SQL statement: ${sql}`);
  }
  return queryD1(sql);
}

function inspectState() {
  const tableRows = queryD1("SELECT name FROM sqlite_master WHERE type = 'table';");
  const tables = new Set(tableRows.map((r) => String(r.name || "").toLowerCase()));

  const getCols = (tbl) => tables.has(tbl)
    ? new Set(queryD1(`PRAGMA table_info(${tbl});`).map((r) => String(r.name || "").toLowerCase()))
    : new Set();
  const getIdxs = (tbl) => tables.has(tbl)
    ? new Set(queryD1(`PRAGMA index_list(${tbl});`).map((r) => String(r.name || "").toLowerCase()))
    : new Set();

  const offersCols = getCols("offers");
  const ordersCols = getCols("orders");
  const syncLogsCols = getCols("sync_logs");
  const dedupKeysCols = getCols("dedup_keys");
  const dedupTransCols = getCols("dedup_transids");
  const offersIdxs = getIdxs("offers");
  const ordersIdxs = getIdxs("orders");
  const syncLogsIdxs = getIdxs("sync_logs");
  const dedupKeysIdxs = getIdxs("dedup_keys");
  const dedupTransIdxs = getIdxs("dedup_transids");

  const counts = {};
  for (const tbl of BUSINESS_TABLES) {
    if (tables.has(tbl)) {
      const r = queryD1(`SELECT COUNT(*) AS cnt FROM ${tbl};`);
      counts[tbl] = Number(r[0]?.cnt ?? 0);
    } else {
      counts[tbl] = null;
    }
  }

  const offersSimCol = offersCols.has("sim_slot")
    ? "sim_slot"
    : (offersCols.has("sim") ? "sim" : null);
  let offersNonSim1Count = null;
  if (tables.has("offers") && offersSimCol) {
    const r = queryD1(`SELECT COUNT(*) AS cnt FROM offers WHERE ${offersSimCol} != 1 OR ${offersSimCol} IS NULL;`);
    offersNonSim1Count = Number(r[0]?.cnt ?? 0);
  }

  const settingsMap = new Map();
  if (tables.has("admin_settings")) {
    for (const r of queryD1("SELECT key, value FROM admin_settings;")) {
      settingsMap.set(String(r.key || ""), String(r.value ?? ""));
    }
  }
  const resetEpoch = settingsMap.has("history_reset_epoch")
    ? settingsMap.get("history_reset_epoch")
    : null;
  const settingKeys = new Set(settingsMap.keys());

  const appliedMigrations = tables.has("d1_migrations")
    ? queryD1("SELECT name FROM d1_migrations ORDER BY id;").map((r) => String(r.name || ""))
    : [];

  return {
    tables,
    offersCols,
    ordersCols,
    syncLogsCols,
    dedupKeysCols,
    dedupTransCols,
    offersIdxs,
    ordersIdxs,
    syncLogsIdxs,
    dedupKeysIdxs,
    dedupTransIdxs,
    offersSimCol,
    offersNonSim1Count,
    counts,
    resetEpoch,
    settingsMap,
    settingKeys,
    appliedMigrations
  };
}

function buildPlan(s) {
  const statements = [];
  const missingChecks = [];

  if (!s.tables.has("d1_migrations")) {
    missingChecks.push("table:d1_migrations");
    statements.push(
      "CREATE TABLE IF NOT EXISTS d1_migrations (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT UNIQUE, applied_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL);"
    );
  }

  if (!s.tables.has("dedup_keys")) {
    missingChecks.push("table:dedup_keys");
    statements.push(
      "CREATE TABLE IF NOT EXISTS dedup_keys (trans_id TEXT PRIMARY KEY, source TEXT NOT NULL DEFAULT 'unknown', amount REAL, customer_phone TEXT, first_seen_at TEXT NOT NULL DEFAULT (datetime('now')), last_seen_at TEXT NOT NULL DEFAULT (datetime('now')), hit_count INTEGER NOT NULL DEFAULT 1);"
    );
  }
  if (!s.tables.has("dedup_transids")) {
    missingChecks.push("table:dedup_transids");
    statements.push(
      "CREATE TABLE IF NOT EXISTS dedup_transids (trans_id TEXT PRIMARY KEY, source TEXT NOT NULL DEFAULT 'unknown', created_at TEXT NOT NULL DEFAULT (datetime('now')));"
    );
  }

  if (s.tables.has("orders") && !s.ordersCols.has("execution_line")) {
    missingChecks.push("orders.execution_line");
    statements.push("ALTER TABLE orders ADD COLUMN execution_line TEXT;");
  }
  if (s.tables.has("sync_logs") && !s.syncLogsCols.has("execution_line")) {
    missingChecks.push("sync_logs.execution_line");
    statements.push("ALTER TABLE sync_logs ADD COLUMN execution_line TEXT;");
  }
  if (s.tables.has("offers") && !s.offersCols.has("retry_limit")) {
    missingChecks.push("offers.retry_limit");
    statements.push("ALTER TABLE offers ADD COLUMN retry_limit INTEGER NOT NULL DEFAULT 2;");
  }
  if (s.tables.has("orders") && !s.ordersCols.has("ussd_response")) {
    missingChecks.push("orders.ussd_response");
    statements.push("ALTER TABLE orders ADD COLUMN ussd_response TEXT;");
  }

  const indexChecks = [
    [s.tables.has("orders") && !s.ordersIdxs.has("idx_orders_status"), "idx_orders_status", "CREATE INDEX IF NOT EXISTS idx_orders_status ON orders(status);"],
    [s.tables.has("orders") && !s.ordersIdxs.has("idx_orders_msisdn"), "idx_orders_msisdn", "CREATE INDEX IF NOT EXISTS idx_orders_msisdn ON orders(customer_phone);"],
    [s.tables.has("orders") && !s.ordersIdxs.has("idx_orders_created_at"), "idx_orders_created_at", "CREATE INDEX IF NOT EXISTS idx_orders_created_at ON orders(created_at DESC);"],
    [s.tables.has("sync_logs") && !s.syncLogsIdxs.has("idx_sync_logs_trans_id"), "idx_sync_logs_trans_id", "CREATE INDEX IF NOT EXISTS idx_sync_logs_trans_id ON sync_logs(trans_id);"],
    [s.tables.has("sync_logs") && !s.syncLogsIdxs.has("idx_sync_logs_created_at"), "idx_sync_logs_created_at", "CREATE INDEX IF NOT EXISTS idx_sync_logs_created_at ON sync_logs(created_at DESC);"],
    [!s.dedupKeysIdxs.has("idx_dedup_keys_first_seen"), "idx_dedup_keys_first_seen", "CREATE INDEX IF NOT EXISTS idx_dedup_keys_first_seen ON dedup_keys(first_seen_at DESC);"],
    [!s.dedupTransIdxs.has("idx_dedup_transids_created_at"), "idx_dedup_transids_created_at", "CREATE INDEX IF NOT EXISTS idx_dedup_transids_created_at ON dedup_transids(created_at DESC);"]
  ];
  for (const [needed, label, sql] of indexChecks) {
    if (needed) {
      missingChecks.push(`index:${label}`);
      statements.push(sql);
    }
  }

  if (s.offersIdxs.has("idx_offers_active_price_window")) {
    missingChecks.push("drop:idx_offers_active_price_window");
    statements.push("DROP INDEX IF EXISTS idx_offers_active_price_window;");
  }
  const priceCol = s.offersCols.has("agent_price") ? "agent_price" : (s.offersCols.has("price") ? "price" : null);
  if (priceCol && !s.offersIdxs.has("idx_offers_price_window_lookup")) {
    missingChecks.push(`index:idx_offers_price_window_lookup(${priceCol})`);
    statements.push(`CREATE INDEX IF NOT EXISTS idx_offers_price_window_lookup ON offers(${priceCol}, time_window);`);
  }

  const missingSettings = SIM_SETTINGS_DEFAULTS.filter(([k]) => !s.settingKeys.has(k));
  if (missingSettings.length > 0) {
    missingChecks.push(`admin_settings:${missingSettings.map(([k]) => k).join(",")}`);
    const values = missingSettings.map(([k, v]) => `('${k}', '${v}')`).join(", ");
    statements.push(`INSERT OR IGNORE INTO admin_settings (key, value) VALUES ${values};`);
  }

  return { statements, missingChecks };
}

function findPreWrite0006Blockers(s) {
  const blockers = [];
  if (!s.tables.has("offers")) {
    blockers.push("missing table offers (cannot verify 0006 SIM 1 lock)");
  } else if (!s.offersSimCol) {
    blockers.push("offers table has neither sim_slot nor sim column (cannot verify 0006 SIM 1 lock)");
  } else if (s.offersNonSim1Count === null) {
    blockers.push("unable to verify offers SIM 1 lock count");
  } else if (s.offersNonSim1Count > 0) {
    blockers.push(
      `0006 SIM 1 lock NOT satisfied: ${s.offersNonSim1Count} offer row(s) have ${s.offersSimCol} != 1 or NULL (refusing to silently update offers or mark 0006 applied)`
    );
  }

  // Never overwrite existing admin_settings values silently — fail safely if any existing value differs.
  for (const [k, expectedVal] of SIM_0006_REQUIRED_SETTINGS) {
    if (s.settingsMap && s.settingsMap.has(k) && s.settingsMap.get(k) !== expectedVal) {
      blockers.push(
        `0006 SIM 1 setting mismatch: admin_settings.${k} is "${s.settingsMap.get(k)}", expected "${expectedVal}" (refusing to overwrite existing setting or mark 0006 applied)`
      );
    }
  }
  return blockers;
}

function verifyAllRequiredEffects(s) {
  const failures = [];
  for (const tbl of CORE_TABLES) {
    if (!s.tables.has(tbl)) failures.push(`missing table ${tbl}`);
  }
  if ((s.counts.offers ?? 0) <= 0) {
    failures.push("offers table has 0 rows (expected existing production offers; refusing to mark 0002/0008/0009/0010 applied)");
  }
  if (!s.offersCols.has("retry_limit")) failures.push("missing offers.retry_limit (0003)");
  if (!s.ordersCols.has("execution_line")) failures.push("missing orders.execution_line (0003)");
  if (!s.syncLogsCols.has("execution_line")) failures.push("missing sync_logs.execution_line (0003)");
  if (!s.ordersCols.has("ussd_response")) failures.push("missing orders.ussd_response (0007)");

  for (const col of DEDUP_KEYS_COLUMNS) {
    if (s.dedupKeysCols && !s.dedupKeysCols.has(col)) failures.push(`missing dedup_keys.${col} (0004)`);
  }
  for (const col of DEDUP_TRANSIDS_COLUMNS) {
    if (s.dedupTransCols && !s.dedupTransCols.has(col)) failures.push(`missing dedup_transids.${col} (0005)`);
  }

  if (!s.ordersIdxs.has("idx_orders_status")) failures.push("missing idx_orders_status (0001)");
  if (!s.ordersIdxs.has("idx_orders_msisdn")) failures.push("missing idx_orders_msisdn (0001)");
  if (!s.ordersIdxs.has("idx_orders_created_at")) failures.push("missing idx_orders_created_at (0001)");
  if (!s.syncLogsIdxs.has("idx_sync_logs_trans_id")) failures.push("missing idx_sync_logs_trans_id (0001)");
  if (!s.syncLogsIdxs.has("idx_sync_logs_created_at")) failures.push("missing idx_sync_logs_created_at (0001)");
  if (!s.dedupKeysIdxs.has("idx_dedup_keys_first_seen")) failures.push("missing idx_dedup_keys_first_seen (0004)");
  if (!s.dedupTransIdxs.has("idx_dedup_transids_created_at")) failures.push("missing idx_dedup_transids_created_at (0005)");
  if (s.offersIdxs.has("idx_offers_active_price_window")) failures.push("legacy unique index idx_offers_active_price_window still present (0008-0010)");
  if (!s.offersIdxs.has("idx_offers_price_window_lookup")) failures.push("missing idx_offers_price_window_lookup (0008-0010)");

  // Strict 0006 verification: exact values on all 6 SIM 1 admin_settings + all offers locked to SIM 1.
  for (const [k, expectedVal] of SIM_0006_REQUIRED_SETTINGS) {
    if (!s.settingsMap || !s.settingsMap.has(k)) {
      failures.push(`missing admin_settings.${k} (0006)`);
    } else if (s.settingsMap.get(k) !== expectedVal) {
      failures.push(`admin_settings.${k} is "${s.settingsMap.get(k)}", expected "${expectedVal}" (0006)`);
    }
  }
  if (!s.settingKeys.has("dialing_msisdn")) {
    failures.push("missing admin_settings.dialing_msisdn");
  }
  if (!s.offersSimCol) {
    failures.push("offers table missing sim_slot/sim column (0006)");
  } else if (s.offersNonSim1Count === null || s.offersNonSim1Count > 0) {
    failures.push(`offers has ${s.offersNonSim1Count} row(s) with ${s.offersSimCol} != 1 or NULL (0006)`);
  }

  return failures;
}

function verifyRowCounts(beforeCounts, afterCounts) {
  const mismatches = [];
  for (const tbl of BUSINESS_TABLES) {
    const beforeVal = beforeCounts[tbl];
    const afterVal = afterCounts[tbl];
    // If dedup_transids did not exist before, it must be created empty (0 rows).
    const expected = (tbl === "dedup_transids" && beforeVal === null) ? 0 : beforeVal;
    if (afterVal !== expected) {
      mismatches.push(`${tbl}: before=${beforeVal}, expected=${expected}, after=${afterVal}`);
    }
  }
  return mismatches;
}

function takeBackup() {
  const tt = runWrangler(["d1", "time-travel", "info", DB_NAME, "--remote", "--config", "wrangler.jsonc"]);
  console.log("=== Time Travel Bookmark ===\n" + redact(tt.stdout || tt.stderr).trim());

  const stamp = new Date().toISOString().replace(/[:.]/g, "-");
  const outDir = path.join("backups");
  fs.mkdirSync(outDir, { recursive: true });
  const backupFile = path.join(outDir, `${DB_NAME}_pre_reconcile_${stamp}.sql`);
  runWrangler(["d1", "export", DB_NAME, "--remote", "--config", "wrangler.jsonc", "--output", backupFile]);

  const stat = fs.statSync(backupFile);
  if (stat.size < 100) {
    throw new Error(`ABORTED: Backup file ${backupFile} is unexpectedly small (${stat.size} bytes).`);
  }
  const sha = crypto.createHash("sha256").update(fs.readFileSync(backupFile)).digest("hex");
  console.log(`Backup verified: ${backupFile} (${stat.size} bytes, sha256=${sha})`);
}

function main() {
  assertConfigAndEnv();
  console.log(`Mode: ${APPLY ? "APPLY (backup -> additive DDL -> verify -> record 0001-0010)" : "DRY-RUN (read-only)"}`);

  const before = inspectState();
  console.log("Pre-check row counts:", before.counts);
  console.log("Pre-check offers SIM col:", before.offersSimCol, "non-SIM-1 count:", before.offersNonSim1Count);
  console.log("Pre-check d1_migrations:", before.appliedMigrations);
  console.log("Pre-check history_reset_epoch:", before.resetEpoch);

  const blockers0006 = findPreWrite0006Blockers(before);
  if (blockers0006.length > 0) {
    console.error("0006 SIM 1 BLOCKERS DETECTED:\n- " + blockers0006.join("\n- "));
  }

  const plan = buildPlan(before);
  console.log("Missing non-destructive effects:", plan.missingChecks);
  console.log("Planned additive SQL statements:", plan.statements.length);
  for (const stmt of plan.statements) console.log("  SQL:", stmt);

  if (!APPLY) {
    const preFailures = verifyAllRequiredEffects(before);
    console.log("Dry-run baseline failures before apply:", preFailures.length);
    for (const f of preFailures) console.log("  PENDING/BLOCKED:", f);
    console.log("\nDry-run complete. No writes performed. Re-run with --apply only when no 0006 blockers remain.");
    return;
  }

  if (blockers0006.length > 0) {
    throw new Error(
      `ABORTED BEFORE ANY WRITE — 0006 SIM 1 requirements are not already satisfied:\n- ${blockers0006.join("\n- ")}`
    );
  }

  takeBackup();

  for (const stmt of plan.statements) {
    execSafeSql(stmt);
  }

  const afterSchema = inspectState();
  const failures = verifyAllRequiredEffects(afterSchema);
  if (failures.length > 0) {
    throw new Error(
      `ABORTED BEFORE RECORDING d1_migrations — verification failed:\n- ${failures.join("\n- ")}`
    );
  }

  const countMismatches = verifyRowCounts(before.counts, afterSchema.counts);
  if (countMismatches.length > 0) {
    throw new Error(
      `ABORTED BEFORE RECORDING d1_migrations — row count changed:\n- ${countMismatches.join("\n- ")}`
    );
  }
  if (before.resetEpoch !== afterSchema.resetEpoch) {
    throw new Error(`ABORTED: history_reset_epoch changed: before=${before.resetEpoch}, after=${afterSchema.resetEpoch}`);
  }

  const valuesSql = BASELINE_MIGRATIONS_TO_RECORD.map((name) => `('${name}')`).join(", ");
  queryD1(`INSERT OR IGNORE INTO d1_migrations (name) VALUES ${valuesSql};`);

  const finalState = inspectState();
  console.log("Post-verify row counts:", finalState.counts);
  console.log("Post-verify d1_migrations:", finalState.appliedMigrations);

  const list = runWrangler(["d1", "migrations", "list", DB_NAME, "--remote", "--config", "wrangler.jsonc"]);
  console.log("=== Pending migrations check ===\n" + redact(list.stdout || list.stderr).trim());
}

if (require.main === module) {
  main();
}

module.exports = {
  FORBIDDEN_SQL,
  BUSINESS_TABLES,
  CORE_TABLES,
  SIM_0006_REQUIRED_SETTINGS,
  SIM_SETTINGS_DEFAULTS,
  BASELINE_MIGRATIONS_TO_RECORD,
  buildPlan,
  findPreWrite0006Blockers,
  verifyAllRequiredEffects,
  verifyRowCounts
};
