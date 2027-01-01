#!/usr/bin/env node
/**
 * Safe, additive-only D1 reconciliation runner for `scanfordzion_db`.
 *
 * Defaults strictly to `--dry-run` (zero writes).
 *
 * Usage:
 *   node scripts/apply-d1-additive-reconcile.js --dry-run
 *   node scripts/apply-d1-additive-reconcile.js --apply --confirm-backup=<bookmark-or-file>
 *   node scripts/apply-d1-additive-reconcile.js --apply --reconcile-history --confirm-backup=<bookmark-or-file>
 *
 * Non-negotiable safety guarantees:
 * 1. NEVER executes or records destructive migrations:
 *    - 0008_reset_history_and_replace_offers.sql
 *    - 0009_clean_slate_and_exact_offers.sql
 *    - 0010_replace_exact_31_offers.sql
 * 2. NEVER executes or records 0001_init.sql or 0002_seed_offers.sql.
 * 3. NEVER deletes, replaces, renames, reseeds, or updates any row in `offers`,
 *    `orders`, `sync_logs`, `c2b_confirmations`, `dedup_keys`, or `dedup_transids`.
 * 4. Verifies identical row counts across ALL 6 business tables, unchanged
 *    `history_reset_epoch`, AND identical SHA-256 fingerprint across all live
 *    `offers` rows before and after any additive operation.
 * 5. Only inserts into `d1_migrations` when `--reconcile-history` is explicitly
 *    passed AND ONLY for migrations in VERIFY_AND_RECORD_ALLOWLIST (0003-0007)
 *    whose live effects are 100% verified present.
 */

const { spawnSync } = require("child_process");
const crypto = require("crypto");
const fs = require("fs");
const {
  WRANGLER_VERSION,
  DB_NAME,
  EXPECTED_DB_ID,
  NEVER_RECORD_MIGRATIONS,
  BASE_ADMIN_SETTINGS_DEFAULTS,
  inspectState,
  inspectBusinessCounts,
  verifyRowCounts,
  buildReconciliationReport,
  loadExpectedOffers,
  assertReadOnlySql,
  buildQuietWranglerEnv,
  parseWranglerJsonOutput
} = require("./reconcile-d1-baseline.js");

const NEVER_RECORD_SET = new Set(NEVER_RECORD_MIGRATIONS);

// Strict allowlist of non-destructive migrations whose history entries may be
// reconciled ONLY after their live effects are verified 100% present.
const VERIFY_AND_RECORD_ALLOWLIST = Object.freeze([
  "0003_execution_lines.sql",
  "0004_dedup_keys.sql",
  "0005_dedup_transids.sql",
  "0006_single_sim_lock.sql",
  "0007_ussd_response.sql"
]);

const VERIFY_AND_RECORD_SET = new Set(VERIFY_AND_RECORD_ALLOWLIST);
const ALLOWED_SETTINGS_KEYS = new Set(BASE_ADMIN_SETTINGS_DEFAULTS.map(([k]) => k));

const ALLOWED_CREATE_TABLES = new Set(["d1_migrations", "dedup_keys", "dedup_transids"]);
const ALLOWED_INDEX_NAMES = new Set([
  "idx_orders_status",
  "idx_orders_msisdn",
  "idx_orders_created_at",
  "idx_sync_logs_trans_id",
  "idx_sync_logs_created_at",
  "idx_dedup_keys_first_seen",
  "idx_dedup_transids_created_at",
  "idx_offers_price_window_lookup"
]);
const ALLOWED_ALTER_COLUMNS = new Set([
  "orders.execution_line",
  "orders.ussd_response",
  "sync_logs.execution_line",
  "offers.retry_limit"
]);

const FORBIDDEN_ADDITIVE_PATTERNS = [
  /\bDELETE\b/i,
  /\bDROP\b/i,
  /\bTRUNCATE\b/i,
  /\bUPDATE\b/i,
  /\bREPLACE\b/i,
  /\bUPSERT\b/i,
  /\bON\s+CONFLICT\b/i,
  /\bsqlite_sequence\b/i,
  /\bhistory_reset_epoch\b/i,
  /\bINSERT\s+(?:OR\s+\w+\s+)?INTO\s+(?!admin_settings\b)/i,
  /\bPRAGMA\b/i,
  /--|\/\*/
];

function redact(text) {
  return String(text || "")
    .replace(/(Bearer\s+)[^\s"']+/gi, "$1[REDACTED]")
    .replace(/("authorization"\s*:\s*")[^"]+"/gi, '$1[REDACTED]"')
    .replace(/(CLOUDFLARE_API_TOKEN=)[^\s]+/g, "$1[REDACTED]");
}

/**
 * Strictly validates that a SQL statement is purely additive and permitted to run
 * against live `scanfordzion_db`. Throws on any deviation (fail closed).
 */
function assertSafeAdditiveSql(rawSql) {
  if (typeof rawSql !== "string") throw new Error("ABORTED: SQL must be a string.");
  const trimmed = rawSql.trim();
  if (!trimmed) throw new Error("ABORTED: Empty SQL statement.");
  const body = trimmed.endsWith(";") ? trimmed.slice(0, -1).trim() : trimmed;
  if (body.includes(";")) throw new Error(`ABORTED: Multi-statement SQL rejected: ${rawSql}`);

  for (const re of FORBIDDEN_ADDITIVE_PATTERNS) {
    if (re.test(body)) {
      throw new Error(`ABORTED: Non-additive or forbidden SQL pattern (${re}) rejected: ${rawSql}`);
    }
  }

  const createTable = body.match(/^CREATE\s+TABLE\s+IF\s+NOT\s+EXISTS\s+([a-z0-9_]+)\s*\(/i);
  if (createTable) {
    const tbl = createTable[1].toLowerCase();
    if (!ALLOWED_CREATE_TABLES.has(tbl)) {
      throw new Error(`ABORTED: CREATE TABLE not allowlisted: ${tbl}`);
    }
    return body + ";";
  }

  const createIndex = body.match(/^CREATE\s+INDEX\s+IF\s+NOT\s+EXISTS\s+([a-z0-9_]+)\s+ON\s+([a-z0-9_]+)\s*\(/i);
  if (createIndex) {
    const idx = createIndex[1].toLowerCase();
    if (!ALLOWED_INDEX_NAMES.has(idx)) {
      throw new Error(`ABORTED: CREATE INDEX not allowlisted: ${idx}`);
    }
    return body + ";";
  }

  const alterCol = body.match(/^ALTER\s+TABLE\s+([a-z0-9_]+)\s+ADD\s+COLUMN\s+([a-z0-9_]+)\s+(TEXT|INTEGER\s+NOT\s+NULL\s+DEFAULT\s+2)$/i);
  if (alterCol) {
    const ref = `${alterCol[1].toLowerCase()}.${alterCol[2].toLowerCase()}`;
    if (!ALLOWED_ALTER_COLUMNS.has(ref)) {
      throw new Error(`ABORTED: ALTER TABLE ADD COLUMN not allowlisted: ${ref}`);
    }
    return body + ";";
  }

  const insertSetting = body.match(
    /^INSERT\s+OR\s+IGNORE\s+INTO\s+admin_settings\s*\(\s*key\s*,\s*value\s*\)\s*VALUES\s*\(\s*'([^']+)'\s*,\s*'((?:[^']|'')*)'\s*\)$/i
  );
  if (insertSetting) {
    const key = insertSetting[1];
    if (!ALLOWED_SETTINGS_KEYS.has(key)) {
      throw new Error(`ABORTED: admin_settings key not allowlisted for INSERT OR IGNORE: ${key}`);
    }
    return body + ";";
  }

  throw new Error(`ABORTED: SQL statement did not match any safe additive allowlist rule: ${rawSql}`);
}

/**
 * Strictly validates that a migration name is permitted for `d1_migrations` history
 * reconciliation and is NEVER a destructive migration (0008/0009/0010), 0001, or 0002.
 */
function buildVerifiedHistoryInsertSql(migrationName) {
  const clean = String(migrationName || "").trim();
  if (NEVER_RECORD_SET.has(clean)) {
    throw new Error(`ABORTED: Refusing to record destructive migration in d1_migrations: ${clean}`);
  }
  if (!VERIFY_AND_RECORD_SET.has(clean)) {
    throw new Error(`ABORTED: Migration "${clean}" is not in VERIFY_AND_RECORD_ALLOWLIST (0003-0007).`);
  }
  return `INSERT OR IGNORE INTO d1_migrations (name) VALUES ('${clean.replace(/'/g, "''")}');`;
}

/**
 * Deterministic SHA-256 fingerprint of all live offer rows so we can prove
 * zero offer rows or fields (including codes) were altered during reconciliation.
 */
function computeOffersFingerprint(liveOffers) {
  if (!Array.isArray(liveOffers)) return null;
  const canonical = liveOffers
    .map((o) => ({
      id: o.id ?? null,
      code: o.code ?? null,
      name: o.name ?? null,
      category: o.category ?? null,
      price: o.price ?? null,
      agent_kes: o.agent_kes ?? null,
      ussd_code: o.ussd_code ?? null,
      time_window: o.time_window ?? null,
      sim_slot: o.sim_slot ?? null,
      validity: o.validity ?? null,
      active: o.active ?? null,
      approval_status: o.approval_status ?? null
    }))
    .sort((a, b) => Number(a.id ?? 0) - Number(b.id ?? 0) || String(a.code ?? "").localeCompare(String(b.code ?? "")));
  return crypto.createHash("sha256").update(JSON.stringify(canonical)).digest("hex");
}

function getEligibleHistoryMigrations(report) {
  const recorded = new Set(report.d1MigrationsRecorded || []);
  const eligible = [];
  for (const m of report.migrations || []) {
    if (m.destructive || NEVER_RECORD_SET.has(m.migration)) continue;
    if (!VERIFY_AND_RECORD_SET.has(m.migration)) continue;
    if (recorded.has(m.migration)) continue;
    if (m.status === "verified" && m.blockers.length === 0 && m.missingEffects.length === 0) {
      eligible.push(m.migration);
    }
  }
  return eligible;
}

function parseCliArgs(argv) {
  let apply = false;
  let reconcileHistory = false;
  let json = false;
  let backupRef = "";

  for (const arg of argv) {
    if (arg === "--dry-run") continue;
    else if (arg === "--apply") apply = true;
    else if (arg === "--reconcile-history") reconcileHistory = true;
    else if (arg === "--json") json = true;
    else if (arg.startsWith("--confirm-backup=")) backupRef = arg.slice("--confirm-backup=".length).trim();
    else throw new Error(`ABORTED: Unknown or disallowed argument "${arg}".`);
  }

  if (reconcileHistory && !apply) {
    throw new Error("ABORTED: --reconcile-history requires --apply (dry-run reports eligible entries without applying).");
  }
  if (apply && !backupRef) {
    throw new Error(
      "ABORTED: --apply requires --confirm-backup=<time-travel-bookmark-or-backup-file>. Back up scanfordzion_db first."
    );
  }

  return { apply, reconcileHistory, json, backupRef };
}

function formatStreamDiagnostics(stdout, stderr) {
  const outText = redact(String(stdout || "")).trim().slice(0, 800) || "(empty)";
  const errText = redact(String(stderr || "")).trim().slice(0, 800) || "(empty)";
  return `stdout:\n${outText}\nstderr:\n${errText}`;
}

function runWrangler(args) {
  const res = spawnSync(
    "npx",
    ["--yes", `wrangler@${WRANGLER_VERSION}`, ...args],
    {
      encoding: "utf8",
      stdio: ["ignore", "pipe", "pipe"],
      env: buildQuietWranglerEnv(process.env)
    }
  );
  if (res.error) {
    throw new Error(`wrangler ${args.join(" ")} failed to spawn: ${redact(res.error.message || String(res.error))}`);
  }
  if (res.status !== 0) {
    throw new Error(
      `wrangler ${args.join(" ")} failed (exit ${res.status}):\n${formatStreamDiagnostics(res.stdout, res.stderr)}`
    );
  }
  return {
    status: res.status,
    stdout: typeof res.stdout === "string" ? res.stdout : "",
    stderr: typeof res.stderr === "string" ? res.stderr : ""
  };
}

function createWranglerExecutors() {
  const queryD1 = (sql) => {
    const safeSql = assertReadOnlySql(sql);
    const context = `wrangler d1 execute (${safeSql.slice(0, 80)})`;
    const res = runWrangler([
      "d1", "execute", DB_NAME, "--remote", "--config", "wrangler.jsonc", "--json", "--command", safeSql
    ]);
    return parseWranglerJsonOutput(res.stdout, context, res.stderr);
  };

  const execAdditiveD1 = (sql) => {
    const safeSql = assertSafeAdditiveSql(sql);
    const context = `wrangler d1 execute additive (${safeSql.slice(0, 80)})`;
    const res = runWrangler([
      "d1", "execute", DB_NAME, "--remote", "--config", "wrangler.jsonc", "--json", "--command", safeSql
    ]);
    return parseWranglerJsonOutput(res.stdout, context, res.stderr);
  };

  const execHistoryInsertD1 = (migrationName) => {
    const safeSql = buildVerifiedHistoryInsertSql(migrationName);
    const context = `wrangler d1 execute history (${migrationName})`;
    const res = runWrangler([
      "d1", "execute", DB_NAME, "--remote", "--config", "wrangler.jsonc", "--json", "--command", safeSql
    ]);
    return parseWranglerJsonOutput(res.stdout, context, res.stderr);
  };

  return { queryD1, execAdditiveD1, execHistoryInsertD1 };
}

function executeAdditiveReconciliation(executors, options = {}, expectedOffers = loadExpectedOffers()) {
  const { apply = false, reconcileHistory = false, backupRef = null } = options;
  const { queryD1, execAdditiveD1, execHistoryInsertD1 } = executors;

  const beforeState = inspectState(queryD1);
  const beforeReport = buildReconciliationReport(beforeState, expectedOffers);
  const beforeCounts = { ...beforeState.counts };
  const beforeOffersHash = computeOffersFingerprint(beforeState.liveOffers);
  const beforeResetEpoch = beforeState.resetEpoch;

  const recordedDestructive = beforeState.appliedMigrations.filter((m) => NEVER_RECORD_SET.has(m));
  if (recordedDestructive.length > 0) {
    throw new Error(
      `CRITICAL ABORT: destructive migration(s) already recorded in d1_migrations: ${recordedDestructive.join(", ")}`
    );
  }

  // Validate every planned additive statement up front (even in dry-run).
  const validatedStatements = beforeReport.additivePlan.statements.map((st) => ({
    ...st,
    sql: assertSafeAdditiveSql(st.sql)
  }));

  if (!apply) {
    return {
      mode: "dry-run",
      database: DB_NAME,
      databaseId: EXPECTED_DB_ID,
      backupRef: null,
      writesPerformed: 0,
      plannedStatements: validatedStatements,
      manualReviewItems: beforeReport.additivePlan.manualReviewItems,
      eligibleHistoryMigrations: getEligibleHistoryMigrations(beforeReport),
      appliedStatements: [],
      recordedHistoryMigrations: [],
      businessCountsBefore: beforeCounts,
      businessCountsAfter: beforeCounts,
      offersFingerprintBefore: beforeOffersHash,
      offersFingerprintAfter: beforeOffersHash,
      offersUnchanged: true,
      resetEpochUnchanged: true,
      rowCountMismatches: []
    };
  }

  const appliedStatements = [];
  for (const st of validatedStatements) {
    execAdditiveD1(st.sql);
    appliedStatements.push(st.id);
  }

  // Re-inspect state AFTER additive DDL/defaults to verify zero drift before any history write.
  const midState = inspectState(queryD1);
  const midCounts = inspectBusinessCounts(queryD1, beforeState.tables);
  const midOffersHash = computeOffersFingerprint(midState.liveOffers);
  const midRowMismatches = verifyRowCounts(beforeCounts, midCounts);
  if (midRowMismatches.length > 0) {
    throw new Error(`CRITICAL ABORT: Row counts changed after additive SQL: ${midRowMismatches.join("; ")}`);
  }
  if (midOffersHash !== beforeOffersHash) {
    throw new Error("CRITICAL ABORT: Live offers fingerprint changed after additive SQL!");
  }
  if (midState.resetEpoch !== beforeResetEpoch) {
    throw new Error("CRITICAL ABORT: history_reset_epoch changed after additive SQL!");
  }

  const midReport = buildReconciliationReport(midState, expectedOffers, midCounts, midState.resetEpoch);
  const eligibleHistory = getEligibleHistoryMigrations(midReport);
  const recordedHistoryMigrations = [];

  if (reconcileHistory) {
    if (!midState.tables.has("d1_migrations")) {
      throw new Error("ABORTED: d1_migrations table is missing; cannot reconcile migration history.");
    }
    for (const migName of eligibleHistory) {
      execHistoryInsertD1(migName);
      recordedHistoryMigrations.push(migName);
    }
  }

  // Final post-check across counts, offers SHA-256, reset epoch, and destructive migration guard.
  const afterState = inspectState(queryD1);
  const afterCounts = afterState.counts;
  const afterOffersHash = computeOffersFingerprint(afterState.liveOffers);
  const rowCountMismatches = verifyRowCounts(beforeCounts, afterCounts);
  const afterRecordedDestructive = afterState.appliedMigrations.filter((m) => NEVER_RECORD_SET.has(m));
  if (rowCountMismatches.length > 0) {
    throw new Error(`CRITICAL ABORT: Row counts changed during reconciliation: ${rowCountMismatches.join("; ")}`);
  }
  if (afterOffersHash !== beforeOffersHash) {
    throw new Error("CRITICAL ABORT: Live offers fingerprint changed during reconciliation!");
  }
  if (afterState.resetEpoch !== beforeResetEpoch) {
    throw new Error("CRITICAL ABORT: history_reset_epoch changed during reconciliation!");
  }
  if (afterRecordedDestructive.length > 0) {
    throw new Error(
      `CRITICAL ABORT: Destructive migration(s) detected in d1_migrations: ${afterRecordedDestructive.join(", ")}`
    );
  }

  return {
    mode: reconcileHistory ? "apply-and-reconcile-history" : "apply-additive-only",
    database: DB_NAME,
    databaseId: EXPECTED_DB_ID,
    backupRef,
    writesPerformed: appliedStatements.length + recordedHistoryMigrations.length,
    plannedStatements: validatedStatements,
    manualReviewItems: midReport.additivePlan.manualReviewItems,
    eligibleHistoryMigrations: eligibleHistory,
    appliedStatements,
    recordedHistoryMigrations,
    businessCountsBefore: beforeCounts,
    businessCountsAfter: afterCounts,
    offersFingerprintBefore: beforeOffersHash,
    offersFingerprintAfter: afterOffersHash,
    offersUnchanged: afterOffersHash === beforeOffersHash,
    resetEpochUnchanged: afterState.resetEpoch === beforeResetEpoch,
    rowCountMismatches
  };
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

function main(argv = process.argv.slice(2)) {
  const opts = parseCliArgs(argv);
  assertConfigAndEnv();
  const result = executeAdditiveReconciliation(createWranglerExecutors(), opts);

  if (opts.json) {
    console.log(JSON.stringify(result, null, 2));
  } else {
    console.log(`=== SAFE ADDITIVE D1 RECONCILIATION (${result.mode}) ===`);
    console.log(`Database: ${result.database} (${result.databaseId})`);
    console.log(`Writes performed: ${result.writesPerformed}`);
    console.log(`Planned additive statements: ${result.plannedStatements.length}`);
    for (const st of result.plannedStatements) {
      console.log(`  [${st.category}] ${st.id}: ${st.sql}`);
    }
    console.log(`Eligible non-destructive history reconciliations (0003-0007): ${result.eligibleHistoryMigrations.join(", ") || "(none)"}`);
    if (result.recordedHistoryMigrations.length > 0) {
      console.log(`Recorded in d1_migrations: ${result.recordedHistoryMigrations.join(", ")}`);
    }
    console.log(`Offers SHA-256 unchanged: ${result.offersUnchanged} (${result.offersFingerprintAfter})`);
    console.log(`history_reset_epoch unchanged: ${result.resetEpochUnchanged}`);
    if (result.manualReviewItems.length > 0) {
      console.log("Manual review items (untouched):");
      for (const item of result.manualReviewItems) console.log(`  - ${item}`);
    }
  }
}

if (require.main === module) {
  try {
    main();
  } catch (err) {
    console.error(err.message || String(err));
    process.exit(1);
  }
}

module.exports = {
  VERIFY_AND_RECORD_ALLOWLIST,
  ALLOWED_CREATE_TABLES,
  ALLOWED_INDEX_NAMES,
  ALLOWED_ALTER_COLUMNS,
  assertSafeAdditiveSql,
  buildVerifiedHistoryInsertSql,
  computeOffersFingerprint,
  getEligibleHistoryMigrations,
  parseCliArgs,
  executeAdditiveReconciliation
};
