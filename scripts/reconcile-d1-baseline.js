#!/usr/bin/env node
/**
 * Strict, read-only D1 reconciliation audit & report for `scanfordzion_db`.
 *
 * Usage:
 *   node scripts/reconcile-d1-baseline.js            # Read-only reconciliation report (only permitted mode)
 *   node scripts/reconcile-d1-baseline.js --json     # Emit full JSON report to stdout
 *   node scripts/reconcile-d1-baseline.js --dry-run  # Same read-only reconciliation report
 *
 * Production-safety guarantees:
 * - Strictly READ-ONLY: only `SELECT` and read-only `PRAGMA` queries are permitted.
 * - NEVER inserts into `d1_migrations`.
 * - NEVER records, executes, or simulates completion of migrations
 *   `0008_reset_history_and_replace_offers.sql`,
 *   `0009_clean_slate_and_exact_offers.sql`, or
 *   `0010_replace_exact_31_offers.sql`.
 * - Rejects `--apply` and any other write flags immediately (fail closed).
 * - Never modifies, deletes, replaces, resets, or renames offers, orders, sync logs,
 *   C2B confirmations, deduplication records (`dedup_keys`, `dedup_transids`), or admin settings.
 * - Compares all 31 expected offers field-by-field verbatim; suffixed offer codes are
 *   NEVER treated as equivalent matches.
 * - Verifies migration 0006 SIM 1 settings and offers assignment strictly without mutating values.
 * - Verifies all 6 business-table row counts (including `dedup_transids`) before and after the audit.
 */

const { spawnSync } = require("child_process");
const fs = require("fs");
const path = require("path");

const WRANGLER_VERSION = "3.114.17";
const DB_NAME = "scanfordzion_db";
const EXPECTED_DB_ID = "b69f24a9-4379-46df-9499-b4cc8e02353a";
const DEFAULT_EXPECTED_CATALOGUE_PATH = path.join(
  __dirname,
  "..",
  "migrations-archive",
  "0010_replace_exact_31_offers.sql"
);

const DISALLOWED_WRITE_FLAGS = new Set([
  "--apply",
  "--write",
  "--execute",
  "--record",
  "--force",
  "--migrate",
  "--seed",
  "--reset"
]);

// Migrations that are destructive and MUST NEVER be executed or recorded as applied.
const NEVER_RECORD_MIGRATIONS = Object.freeze([
  "0008_reset_history_and_replace_offers.sql",
  "0009_clean_slate_and_exact_offers.sql",
  "0010_replace_exact_31_offers.sql"
]);

const NEVER_RECORD_SET = new Set(NEVER_RECORD_MIGRATIONS);

const ALL_MIGRATIONS = Object.freeze([
  "0001_init.sql",
  "0002_seed_offers.sql",
  "0003_execution_lines.sql",
  "0004_dedup_keys.sql",
  "0005_dedup_transids.sql",
  "0006_single_sim_lock.sql",
  "0007_ussd_response.sql",
  "0008_reset_history_and_replace_offers.sql",
  "0009_clean_slate_and_exact_offers.sql",
  "0010_replace_exact_31_offers.sql",
  "0011_d1_single_source_of_truth.sql"
]);

// This script NEVER records any migration into d1_migrations.
const RECORDABLE_MIGRATIONS = Object.freeze([]);

const FORBIDDEN_SQL = /\b(INSERT|UPDATE|DELETE|DROP|ALTER|CREATE|TRUNCATE|REPLACE|UPSERT|MERGE|ATTACH|DETACH|VACUUM|REINDEX|BEGIN|COMMIT|ROLLBACK|SAVEPOINT|RELEASE|ANALYZE|GRANT|REVOKE)\b/i;
const READ_ONLY_SQL_START = /^(SELECT|PRAGMA)\b/i;
const PRAGMA_WRITE_RE = /^PRAGMA\s+[a-zA-Z_][a-zA-Z0-9_]*\s*=/i;
const ALLOWED_PRAGMAS = new Set(["table_info", "index_list", "index_info"]);

const BUSINESS_TABLES = Object.freeze([
  "offers",
  "orders",
  "sync_logs",
  "c2b_confirmations",
  "dedup_keys",
  "dedup_transids"
]);

const CORE_TABLES = Object.freeze([
  "d1_migrations",
  "admin_settings",
  "resellers",
  "reseller_credentials",
  ...BUSINESS_TABLES
]);

const INIT_0001_TABLES = Object.freeze([
  "admin_settings",
  "resellers",
  "reseller_credentials",
  "offers",
  "c2b_confirmations",
  "orders",
  "sync_logs"
]);

const INIT_0001_INDEXES = Object.freeze([
  { table: "orders", name: "idx_orders_status" },
  { table: "orders", name: "idx_orders_msisdn" },
  { table: "orders", name: "idx_orders_created_at" },
  { table: "sync_logs", name: "idx_sync_logs_trans_id" },
  { table: "sync_logs", name: "idx_sync_logs_created_at" }
]);

const INIT_0001_ADMIN_KEYS = Object.freeze([
  "master_enabled",
  "enterprise_name",
  "mpesa_till",
  "mpesa_shortcode",
  "active_sim_data",
  "active_sim_tunukiwa",
  "accessibility_fallback_enabled",
  "aggregator_route_b_enabled",
  "sms_auto_parse_enabled",
  "wake_lock_seconds",
  "max_retries"
]);

const DEDUP_KEYS_COLUMNS = Object.freeze([
  "trans_id",
  "source",
  "amount",
  "customer_phone",
  "first_seen_at",
  "last_seen_at",
  "hit_count"
]);

const DEDUP_TRANSIDS_COLUMNS = Object.freeze([
  "trans_id",
  "source",
  "created_at"
]);

// Required exact key-value pairs from 0006_single_sim_lock.sql (SIM 1 / sub-1 / 0181678731).
const SIM_0006_REQUIRED_SETTINGS = Object.freeze([
  ["active_sim_data", "1"],
  ["active_sim_tunukiwa", "1"],
  ["ussd_execution_line_sim", "1"],
  ["ussd_execution_line_sub_id", "sub-1"],
  ["ussd_execution_line_label", "SIM 1 (0181678731)"],
  ["dialing_line_phone", "0181678731"]
]);

// Exact 0005 settings from 0005_dedup_transids.sql.
const SETTINGS_0005_REQUIRED = Object.freeze([
  ["dialing_line_phone", "0181678731"],
  ["ussd_execution_line_label", "SIM 1 (0181678731)"]
]);

// Strictly additive INSERT OR IGNORE defaults (base + SIM 1 lock; never overwrites live values).
// Note: active_sim_tunukiwa defaults to '1' (SIM 1 lock), never '2', and history_reset_epoch is excluded.
const BASE_ADMIN_SETTINGS_DEFAULTS = Object.freeze([
  ["master_enabled", "true"],
  ["enterprise_name", "SCANFORDZION ENTERPRISE"],
  ["mpesa_till", "1731432"],
  ["mpesa_shortcode", "1260696"],
  ["accessibility_fallback_enabled", "true"],
  ["aggregator_route_b_enabled", "false"],
  ["sms_auto_parse_enabled", "true"],
  ["wake_lock_seconds", "25"],
  ["max_retries", "2"],
  ["active_sim_data", "1"],
  ["active_sim_tunukiwa", "1"],
  ["ussd_execution_line_sim", "1"],
  ["ussd_execution_line_sub_id", "sub-1"],
  ["ussd_execution_line_label", "SIM 1 (0181678731)"],
  ["dialing_line_phone", "0181678731"],
  ["dialing_msisdn", "0181678731"]
]);

// All 11 required fields compared verbatim for every offer.
const OFFER_COMPARISON_FIELDS = Object.freeze([
  "code",
  "name",
  "category",
  "price",
  "agent_kes",
  "ussd_code",
  "time_window",
  "sim_slot",
  "validity",
  "active",
  "approval_status"
]);

// Legacy 0002 seed offer codes (distinct from 0008-0010 verbatim catalogue).
const LEGACY_0002_CODES = Object.freeze([
  "BF_DATA_1GB_1H", "BF_DATA_250MB_24H", "BF_DATA_1GB_24H", "BF_DATA_1_5GB_3H",
  "BF_DATA_1_25GB_MID", "BF_DATA_2GB_24H", "BF_DATA_2_5GB_7D", "BF_DATA_6GB_7D",
  "BF_DATA_1GB_NIGHT", "BF_DATA_3GB_EVE", "BF_TUN_1GB_DAY", "BF_TUN_2GB_DAY",
  "BF_TUN_500MB_SMS", "BF_TUN_1_5GB_MIN", "BF_TUN_3_5GB_WK", "BF_TUN_2GB_NIGHT",
  "BF_TUN_5GB_WKND", "BF_TUN_10GB_MO", "BF_SMS_20_DAY", "BF_SMS_200_DAY",
  "BF_SMS_100_WK", "BF_SMS_1000_WK", "BF_SMS_1500_MO", "BF_SMS_3500_MO",
  "BF_MIN_45_3H", "BF_MIN_50_MID", "BF_MIN_150_DAY", "BF_MIN_300_WK",
  "BF_MIN_800_MO", "BF_MIN_100_EVE", "BF_MIN_1500_MO"
]);

function redact(text) {
  return String(text || "")
    .replace(/(Bearer\s+)[^\s"']+/gi, "$1[REDACTED]")
    .replace(/("authorization"\s*:\s*")[^"]+"/gi, '$1[REDACTED]"')
    .replace(/(CLOUDFLARE_API_TOKEN=)[^\s]+/g, "$1[REDACTED]");
}

function assertReadOnlyCliArgs(argv) {
  for (const arg of argv) {
    if (DISALLOWED_WRITE_FLAGS.has(arg) || arg.startsWith("--apply=")) {
      throw new Error(
        `ABORTED: Flag "${arg}" is disabled. This script is strictly read-only, never executes migrations or DDL/DML, and never records 0001-0010 in d1_migrations.`
      );
    }
  }
}

function assertReadOnlySql(sql) {
  if (typeof sql !== "string") {
    throw new Error("ABORTED: SQL must be a string.");
  }
  const trimmed = sql.trim();
  if (!trimmed) {
    throw new Error("ABORTED: Empty SQL statement.");
  }
  // Allow at most a single trailing semicolon; reject multi-statement chains.
  const withoutTrailingSemi = trimmed.endsWith(";") ? trimmed.slice(0, -1).trim() : trimmed;
  if (withoutTrailingSemi.includes(";")) {
    throw new Error(`ABORTED: Refusing multi-statement SQL: ${sql}`);
  }
  if (/--|\/\*/.test(withoutTrailingSemi)) {
    throw new Error(`ABORTED: Refusing SQL containing comments: ${sql}`);
  }
  if (!READ_ONLY_SQL_START.test(withoutTrailingSemi)) {
    throw new Error(`ABORTED: Only read-only SELECT/PRAGMA statements are allowed: ${sql}`);
  }
  if (PRAGMA_WRITE_RE.test(withoutTrailingSemi)) {
    throw new Error(`ABORTED: Refusing mutating PRAGMA statement: ${sql}`);
  }
  if (/^PRAGMA\b/i.test(withoutTrailingSemi)) {
    const m = withoutTrailingSemi.match(/^PRAGMA\s+([a-zA-Z_][a-zA-Z0-9_]*)\s*\(\s*[a-zA-Z_][a-zA-Z0-9_]*\s*\)$/i);
    if (!m || !ALLOWED_PRAGMAS.has(m[1].toLowerCase())) {
      throw new Error(`ABORTED: Refusing non-allowlisted PRAGMA statement: ${sql}`);
    }
    return withoutTrailingSemi + ";";
  }
  if (FORBIDDEN_SQL.test(withoutTrailingSemi)) {
    throw new Error(`ABORTED: Refusing forbidden SQL keyword in read-only query: ${sql}`);
  }
  return withoutTrailingSemi + ";";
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

function stripAnsi(text) {
  return String(text || "").replace(/\u001b\[[0-9;?]*[ -/]*[@-~]/g, "");
}

function buildQuietWranglerEnv(baseEnv = process.env) {
  const env = { ...baseEnv };
  // Wrangler 3.114.17 emits `d1 execute --json` results via logger.log().
  // Setting WRANGLER_LOG="none" (or "warn"/"error") suppresses the JSON result itself.
  // Use "log" to suppress debug/info noise while keeping JSON output on stdout.
  env.WRANGLER_LOG = "log";
  delete env.WRANGLER_LOG_PATH;
  env.WRANGLER_SEND_METRICS = "false";
  env.NO_COLOR = "1";
  return env;
}

function findMatchingJsonEnd(text, startIdx) {
  const stack = [];
  let inString = false;
  let escaped = false;
  for (let i = startIdx; i < text.length; i++) {
    const ch = text[i];
    if (inString) {
      if (escaped) {
        escaped = false;
      } else if (ch === "\\") {
        escaped = true;
      } else if (ch === "\"") {
        inString = false;
      }
      continue;
    }
    if (ch === "\"") {
      inString = true;
    } else if (ch === "{" || ch === "[") {
      stack.push(ch === "{" ? "}" : "]");
    } else if (ch === "}" || ch === "]") {
      if (stack.length === 0 || stack[stack.length - 1] !== ch) {
        return -1;
      }
      stack.pop();
      if (stack.length === 0) {
        return i;
      }
    }
  }
  return -1;
}

function extractWranglerResultsEnvelope(parsed, context = "wrangler d1 execute") {
  let entry = null;
  if (Array.isArray(parsed)) {
    if (parsed.length !== 1) {
      throw new Error(
        `ABORTED: Ambiguous or empty Wrangler JSON result array (length=${parsed.length}) from ${context}.`
      );
    }
    entry = parsed[0];
  } else if (parsed && typeof parsed === "object") {
    entry = parsed;
  } else {
    throw new Error(`ABORTED: Unexpected Wrangler JSON payload type from ${context}.`);
  }

  if (!entry || typeof entry !== "object" || Array.isArray(entry)) {
    throw new Error(`ABORTED: Unexpected Wrangler D1 result entry from ${context}.`);
  }
  if (entry.success === false) {
    const detail = redact(entry.error || entry.message || "query returned success=false");
    throw new Error(`ABORTED: Wrangler D1 query failed (${context}): ${detail}`);
  }
  if (entry.error) {
    throw new Error(`ABORTED: Wrangler D1 query error (${context}): ${redact(String(entry.error))}`);
  }
  if (!Array.isArray(entry.results)) {
    throw new Error(`ABORTED: Wrangler D1 JSON result is missing a valid results array (${context}).`);
  }
  return entry.results;
}

/**
 * Safely extracts and validates a single Wrangler D1 `--json` result payload from stdout.
 * Handles leading/trailing Wrangler log banners (e.g. `🪵  Writing logs to "..."`),
 * and fails closed on missing, malformed, ambiguous, or failed query results.
 */
function parseWranglerJsonOutput(rawStdout, context = "wrangler d1 execute", rawStderr = "") {
  const stderrSnippet = rawStderr ? redact(String(rawStderr)).trim().slice(0, 400) : "";
  const stderrDiag = stderrSnippet ? ` stderr=${JSON.stringify(stderrSnippet)}` : "";
  if (typeof rawStdout !== "string") {
    throw new Error(`ABORTED: Wrangler stdout is not a string (${context}).${stderrDiag}`);
  }
  const cleaned = stripAnsi(rawStdout).replace(/^\uFEFF/, "");
  const trimmed = cleaned.trim();
  if (!trimmed) {
    throw new Error(
      `ABORTED: Empty stdout received from ${context} (refusing to treat empty output as success).${stderrDiag}`
    );
  }

  try {
    const direct = JSON.parse(trimmed);
    return extractWranglerResultsEnvelope(direct, context);
  } catch (directErr) {
    if (directErr && String(directErr.message || "").startsWith("ABORTED:")) {
      throw directErr;
    }
    // Fall through to line-anchored top-level JSON extraction when non-JSON log banners are present.
  }

  const candidates = [];
  let lineStart = 0;
  while (lineStart < cleaned.length) {
    const nextNewline = cleaned.indexOf("\n", lineStart);
    const lineEnd = nextNewline === -1 ? cleaned.length : nextNewline;
    const line = cleaned.slice(lineStart, lineEnd);
    const leadMatch = line.match(/^[\t ]*([\[{])/);
    if (leadMatch) {
      const jsonStart = lineStart + leadMatch[0].length - 1;
      const jsonEnd = findMatchingJsonEnd(cleaned, jsonStart);
      if (jsonEnd !== -1) {
        const candidateStr = cleaned.slice(jsonStart, jsonEnd + 1);
        let parsed = null;
        let ok = false;
        try {
          parsed = JSON.parse(candidateStr);
          ok = true;
        } catch {
          ok = false;
        }
        if (ok) {
          candidates.push(parsed);
          const afterJsonNl = cleaned.indexOf("\n", jsonEnd + 1);
          lineStart = afterJsonNl === -1 ? cleaned.length : afterJsonNl + 1;
          continue;
        }
      }
    }
    lineStart = nextNewline === -1 ? cleaned.length : nextNewline + 1;
  }

  if (candidates.length === 0) {
    const snippet = redact(trimmed).slice(0, 240);
    throw new Error(
      `ABORTED: Unable to extract valid JSON result from ${context}. stdout=${JSON.stringify(snippet)}${stderrDiag}`
    );
  }
  if (candidates.length > 1) {
    throw new Error(
      `ABORTED: Ambiguous Wrangler JSON output (${candidates.length} valid JSON payloads found) from ${context}.`
    );
  }
  return extractWranglerResultsEnvelope(candidates[0], context);
}

function formatStreamDiagnostics(stdout, stderr) {
  const outText = redact(String(stdout || "")).trim().slice(0, 800) || "(empty)";
  const errText = redact(String(stderr || "")).trim().slice(0, 800) || "(empty)";
  return `stdout:\n${outText}\nstderr:\n${errText}`;
}

function runWranglerReadOnly(args) {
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

function createWranglerQueryExecutor() {
  return function queryD1(sql) {
    const safeSql = assertReadOnlySql(sql);
    const context = `wrangler d1 execute (${safeSql.slice(0, 80)})`;
    const res = runWranglerReadOnly([
      "d1",
      "execute",
      DB_NAME,
      "--remote",
      "--config",
      "wrangler.jsonc",
      "--json",
      "--command",
      safeSql
    ]);
    if (!res.stdout.trim()) {
      throw new Error(
        `ABORTED: Empty stdout received from ${context} (WRANGLER_LOG=log).\n${formatStreamDiagnostics(res.stdout, res.stderr)}`
      );
    }
    return parseWranglerJsonOutput(res.stdout, context, res.stderr);
  };
}

/**
 * Parse the 31 historical reference offer rows from migrations-archive/0010_replace_exact_31_offers.sql
 * (informational only; never used as a deployment blocker against verified live production offers).
 */
function parseSqlTupleValues(tupleStr) {
  const values = [];
  let i = 0;
  const n = tupleStr.length;
  while (i < n) {
    while (i < n && /\s/.test(tupleStr[i])) i++;
    if (i >= n) break;
    if (tupleStr[i] === "'") {
      i++;
      let s = "";
      while (i < n) {
        if (tupleStr[i] === "'" && tupleStr[i + 1] === "'") {
          s += "'";
          i += 2;
        } else if (tupleStr[i] === "'") {
          i++;
          break;
        } else {
          s += tupleStr[i];
          i++;
        }
      }
      values.push(s);
    } else {
      let start = i;
      let depth = 0;
      while (i < n) {
        const ch = tupleStr[i];
        if (ch === "(") depth++;
        else if (ch === ")") depth--;
        else if (ch === "," && depth === 0) break;
        i++;
      }
      const raw = tupleStr.slice(start, i).trim();
      if (/^-?\d+(\.\d+)?$/.test(raw)) {
        values.push(Number(raw));
      } else if (/^null$/i.test(raw)) {
        values.push(null);
      } else {
        values.push(raw);
      }
    }
    while (i < n && /\s/.test(tupleStr[i])) i++;
    if (tupleStr[i] === ",") i++;
  }
  return values;
}

function parseExpectedOffersFromSqlText(sqlText) {
  const offers = [];
  const insertRe = /INSERT\s+INTO\s+offers\s*\(([^)]+)\)\s*VALUES\s*([\s\S]*?);/gi;
  let match;
  while ((match = insertRe.exec(sqlText)) !== null) {
    const cols = match[1].split(",").map((c) => c.trim().toLowerCase());
    const valuesBlock = match[2];
    let i = 0;
    while (i < valuesBlock.length) {
      if (valuesBlock[i] === "(") {
        let depth = 1;
        let inQuote = false;
        const start = i + 1;
        i++;
        while (i < valuesBlock.length && depth > 0) {
          const ch = valuesBlock[i];
          if (inQuote) {
            if (ch === "'" && valuesBlock[i + 1] === "'") i += 2;
            else {
              if (ch === "'") inQuote = false;
              i++;
            }
          } else {
            if (ch === "'") inQuote = true;
            else if (ch === "(") depth++;
            else if (ch === ")") depth--;
            i++;
          }
        }
        const tupleStr = valuesBlock.slice(start, i - 1);
        const vals = parseSqlTupleValues(tupleStr);
        const row = {};
        for (let c = 0; c < cols.length; c++) {
          if (cols[c] !== "updated_at") {
            row[cols[c]] = vals[c];
          }
        }
        offers.push(row);
      } else {
        i++;
      }
    }
  }
  return offers;
}

function loadExpectedOffers(cataloguePath = DEFAULT_EXPECTED_CATALOGUE_PATH) {
  const text = fs.readFileSync(cataloguePath, "utf8");
  const offers = parseExpectedOffersFromSqlText(text);
  if (offers.length !== 31) {
    throw new Error(
      `Expected exactly 31 offers in ${cataloguePath}, parsed ${offers.length}.`
    );
  }
  return offers;
}

function normalizeLiveOfferRow(row) {
  const price = row.price !== undefined ? row.price : row.agent_price;
  const agentKes = row.agent_kes !== undefined ? row.agent_kes : row.safaricom_price;
  const simSlot = row.sim_slot !== undefined ? row.sim_slot : row.sim;
  return {
    id: row.id ?? null,
    code: row.code === null || row.code === undefined ? null : String(row.code),
    name: row.name === null || row.name === undefined ? null : String(row.name),
    category: row.category === null || row.category === undefined ? null : String(row.category),
    price: price === null || price === undefined || price === "" ? null : Number(price),
    agent_kes: agentKes === null || agentKes === undefined || agentKes === "" ? null : Number(agentKes),
    ussd_code: row.ussd_code === null || row.ussd_code === undefined ? null : String(row.ussd_code),
    time_window: row.time_window === null || row.time_window === undefined ? null : String(row.time_window),
    sim_slot: simSlot === null || simSlot === undefined || simSlot === "" ? null : Number(simSlot),
    validity: row.validity === null || row.validity === undefined ? null : String(row.validity),
    active: row.active === null || row.active === undefined || row.active === "" ? null : Number(row.active),
    approval_status:
      row.approval_status === null || row.approval_status === undefined
        ? null
        : String(row.approval_status)
  };
}

function fieldValuesEqual(field, expected, actual) {
  if (field === "price" || field === "agent_kes" || field === "sim_slot" || field === "active") {
    return (
      typeof expected === "number" &&
      typeof actual === "number" &&
      Number.isFinite(expected) &&
      Number.isFinite(actual) &&
      expected === actual
    );
  }
  return typeof expected === "string" && typeof actual === "string" && expected === actual;
}

/**
 * Field-by-field comparison of live production offers against the exact 31-offer catalogue.
 * Suffixed codes (e.g., DATA_1_5GB_3HRS_1 or DATA_1_5GB_3HRS_V2) are NEVER treated as matches.
 */
function compareOffersCatalogue(rawLiveOffers, rawExpectedOffers) {
  if (!Array.isArray(rawLiveOffers)) {
    return {
      exactMatch: false,
      expectedCount: rawExpectedOffers.length,
      liveCount: null,
      exactMatches: [],
      missingExpected: rawExpectedOffers.map((o) => ({ code: o.code, name: o.name })),
      unexpectedLive: [],
      suffixedCandidates: [],
      duplicateLiveCodes: [],
      fieldMismatches: [],
      error: "Live offers array unavailable (table missing or query failed)."
    };
  }

  const expectedOffers = rawExpectedOffers.map(normalizeLiveOfferRow);
  const liveOffers = rawLiveOffers.map(normalizeLiveOfferRow);

  const expectedByCode = new Map();
  for (const exp of expectedOffers) {
    expectedByCode.set(exp.code, exp);
  }

  const liveByCode = new Map();
  const duplicateLiveCodes = [];
  for (const live of liveOffers) {
    const key = live.code;
    if (liveByCode.has(key)) {
      if (!duplicateLiveCodes.includes(key)) duplicateLiveCodes.push(key);
    } else {
      liveByCode.set(key, live);
    }
  }

  const exactMatches = [];
  const missingExpected = [];
  const fieldMismatches = [];

  for (const exp of expectedOffers) {
    const live = liveByCode.get(exp.code);
    if (!live) {
      missingExpected.push({ code: exp.code, name: exp.name, category: exp.category, price: exp.price });
      continue;
    }
    const diffs = [];
    for (const field of OFFER_COMPARISON_FIELDS) {
      if (!fieldValuesEqual(field, exp[field], live[field])) {
        diffs.push({ field, expected: exp[field], actual: live[field] });
      }
    }
    if (diffs.length > 0) {
      fieldMismatches.push({ code: exp.code, diffs });
    } else if (!duplicateLiveCodes.includes(exp.code)) {
      exactMatches.push(exp.code);
    }
  }

  const unexpectedLive = [];
  const suffixedCandidates = [];
  for (const live of liveOffers) {
    if (!expectedByCode.has(live.code)) {
      unexpectedLive.push({
        code: live.code,
        name: live.name,
        category: live.category,
        price: live.price,
        ussd_code: live.ussd_code
      });
      if (typeof live.code === "string") {
        for (const expCode of expectedByCode.keys()) {
          if (live.code.startsWith(expCode) && live.code !== expCode) {
            suffixedCandidates.push({
              liveCode: live.code,
              expectedCode: expCode,
              suffix: live.code.slice(expCode.length),
              equivalent: false
            });
            break;
          }
        }
      }
    }
  }

  const exactMatch =
    liveOffers.length === expectedOffers.length &&
    exactMatches.length === expectedOffers.length &&
    missingExpected.length === 0 &&
    unexpectedLive.length === 0 &&
    suffixedCandidates.length === 0 &&
    duplicateLiveCodes.length === 0 &&
    fieldMismatches.length === 0;

  return {
    exactMatch,
    expectedCount: expectedOffers.length,
    liveCount: liveOffers.length,
    exactMatches,
    missingExpected,
    unexpectedLive,
    suffixedCandidates,
    duplicateLiveCodes,
    fieldMismatches,
    error: null
  };
}

function inspectBusinessCounts(queryD1, tables) {
  const counts = {};
  for (const tbl of BUSINESS_TABLES) {
    if (tables.has(tbl)) {
      const r = queryD1(`SELECT COUNT(*) AS cnt FROM ${tbl};`);
      counts[tbl] = Number(r[0]?.cnt ?? 0);
    } else {
      counts[tbl] = null;
    }
  }
  return counts;
}

function inspectState(queryD1) {
  const tableRows = queryD1("SELECT name FROM sqlite_master WHERE type = 'table';");
  const tables = new Set(tableRows.map((r) => String(r.name || "").toLowerCase()));

  const getCols = (tbl) =>
    tables.has(tbl)
      ? new Set(queryD1(`PRAGMA table_info(${tbl});`).map((r) => String(r.name || "").toLowerCase()))
      : new Set();
  const getIdxs = (tbl) =>
    tables.has(tbl)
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

  const counts = inspectBusinessCounts(queryD1, tables);

  const offersSimCol = offersCols.has("sim_slot")
    ? "sim_slot"
    : offersCols.has("sim")
      ? "sim"
      : null;
  let offersNonSim1Count = null;
  if (tables.has("offers") && offersSimCol) {
    const r = queryD1(
      `SELECT COUNT(*) AS cnt FROM offers WHERE ${offersSimCol} != 1 OR ${offersSimCol} IS NULL;`
    );
    offersNonSim1Count = Number(r[0]?.cnt ?? 0);
  }

  let liveOffers = null;
  if (tables.has("offers")) {
    const selectCols = [
      "id",
      "code",
      "name",
      "category",
      offersCols.has("price") ? "price" : (offersCols.has("agent_price") ? "agent_price AS price" : "NULL AS price"),
      offersCols.has("agent_kes") ? "agent_kes" : (offersCols.has("safaricom_price") ? "safaricom_price AS agent_kes" : "NULL AS agent_kes"),
      "ussd_code",
      "time_window",
      offersCols.has("sim_slot") ? "sim_slot" : (offersCols.has("sim") ? "sim AS sim_slot" : "NULL AS sim_slot"),
      "validity",
      "active",
      "approval_status"
    ].filter((expr) => {
      if (expr.includes(" AS ")) return true;
      return offersCols.has(expr);
    });
    liveOffers = queryD1(`SELECT ${selectCols.join(", ")} FROM offers ORDER BY id;`);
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
    liveOffers,
    counts,
    resetEpoch,
    settingsMap,
    appliedMigrations
  };
}

function verifyRowCounts(beforeCounts, afterCounts) {
  const mismatches = [];
  for (const tbl of BUSINESS_TABLES) {
    const beforeVal = Object.prototype.hasOwnProperty.call(beforeCounts, tbl) ? beforeCounts[tbl] : undefined;
    const afterVal = Object.prototype.hasOwnProperty.call(afterCounts, tbl) ? afterCounts[tbl] : undefined;
    if (beforeVal !== afterVal) {
      mismatches.push(`${tbl}: before=${beforeVal}, after=${afterVal}`);
    }
  }
  return mismatches;
}

function verifyMigration0006(s) {
  const verifiedEffects = [];
  const missingEffects = [];
  const blockers = [];

  if (!s.tables.has("admin_settings")) {
    missingEffects.push("table:admin_settings");
    blockers.push("missing admin_settings table (cannot verify 0006 SIM 1 settings)");
  } else {
    for (const [k, expectedVal] of SIM_0006_REQUIRED_SETTINGS) {
      if (!s.settingsMap || !s.settingsMap.has(k)) {
        missingEffects.push(`admin_settings.${k}=${expectedVal}`);
      } else {
        const actual = s.settingsMap.get(k);
        if (actual !== expectedVal) {
          blockers.push(
            `admin_settings.${k} is "${actual}", expected "${expectedVal}" (refusing to overwrite or mark 0006 verified)`
          );
        } else {
          verifiedEffects.push(`admin_settings.${k}="${expectedVal}"`);
        }
      }
    }
  }

  if (!s.tables.has("offers")) {
    missingEffects.push("table:offers");
    blockers.push("missing offers table (cannot verify 0006 SIM 1 offer lock)");
  } else if (!s.offersSimCol) {
    missingEffects.push("offers.sim_slot/sim");
    blockers.push("offers table has neither sim_slot nor sim column (cannot verify 0006 SIM 1 lock)");
  } else if (s.counts.offers === null || s.counts.offers <= 0) {
    blockers.push("offers table has 0 rows or unknown count (incomplete evidence for 0006 verification)");
  } else if (s.offersNonSim1Count === null) {
    blockers.push("unable to verify offers SIM 1 assignment count (incomplete evidence for 0006 verification)");
  } else if (s.offersNonSim1Count > 0) {
    blockers.push(
      `${s.offersNonSim1Count} offer row(s) have ${s.offersSimCol} != 1 or NULL (refusing to update offers or mark 0006 verified)`
    );
  } else {
    verifiedEffects.push(`all ${s.counts.offers} offers have ${s.offersSimCol}=1`);
  }

  const status =
    blockers.length > 0
      ? "blocked"
      : missingEffects.length > 0
        ? "missing"
        : "verified";

  return {
    migration: "0006_single_sim_lock.sql",
    status,
    recordable: false,
    destructive: false,
    verifiedEffects,
    missingEffects,
    cannotProveEffects: [],
    blockers
  };
}

function sqlStringLiteral(val) {
  return `'${String(val).replace(/'/g, "''")}'`;
}

/**
 * Computes a minimal, strictly additive SQL plan for missing schema elements,
 * non-unique lookup indexes, and missing base/SIM 1 admin_settings defaults.
 * Never mutates offers, orders, sync_logs, c2b_confirmations, dedup records,
 * history_reset_epoch, or d1_migrations, and never executes SQL.
 */
function buildAdditivePlan(s) {
  const statements = [];
  const manualReviewItems = [];

  if (!s.tables.has("d1_migrations")) {
    statements.push({
      id: "table:d1_migrations",
      category: "table",
      source: "wrangler_meta",
      sql: "CREATE TABLE IF NOT EXISTS d1_migrations (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT UNIQUE, applied_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL);"
    });
  }

  if (s.tables.has("orders")) {
    if (!s.ordersCols.has("execution_line")) {
      statements.push({
        id: "column:orders.execution_line",
        category: "column",
        source: "0003_execution_lines.sql",
        sql: "ALTER TABLE orders ADD COLUMN execution_line TEXT;"
      });
    }
    if (!s.ordersCols.has("ussd_response")) {
      statements.push({
        id: "column:orders.ussd_response",
        category: "column",
        source: "0007_ussd_response.sql",
        sql: "ALTER TABLE orders ADD COLUMN ussd_response TEXT;"
      });
    }
    const orderIndexes = [
      ["idx_orders_status", "CREATE INDEX IF NOT EXISTS idx_orders_status ON orders(status);"],
      ["idx_orders_msisdn", "CREATE INDEX IF NOT EXISTS idx_orders_msisdn ON orders(customer_phone);"],
      ["idx_orders_created_at", "CREATE INDEX IF NOT EXISTS idx_orders_created_at ON orders(created_at DESC);"]
    ];
    for (const [name, sql] of orderIndexes) {
      if (!s.ordersIdxs.has(name)) {
        statements.push({ id: `index:${name}`, category: "index", source: "0001_init.sql", sql });
      }
    }
  } else {
    manualReviewItems.push("Table `orders` is missing; inspect schema manually before running additive DDL.");
  }

  if (s.tables.has("sync_logs")) {
    if (!s.syncLogsCols.has("execution_line")) {
      statements.push({
        id: "column:sync_logs.execution_line",
        category: "column",
        source: "0003_execution_lines.sql",
        sql: "ALTER TABLE sync_logs ADD COLUMN execution_line TEXT;"
      });
    }
    const logIndexes = [
      ["idx_sync_logs_trans_id", "CREATE INDEX IF NOT EXISTS idx_sync_logs_trans_id ON sync_logs(trans_id);"],
      ["idx_sync_logs_created_at", "CREATE INDEX IF NOT EXISTS idx_sync_logs_created_at ON sync_logs(created_at DESC);"]
    ];
    for (const [name, sql] of logIndexes) {
      if (!s.syncLogsIdxs.has(name)) {
        statements.push({ id: `index:${name}`, category: "index", source: "0001_init.sql", sql });
      }
    }
  } else {
    manualReviewItems.push("Table `sync_logs` is missing; inspect schema manually before running additive DDL.");
  }

  if (s.tables.has("offers")) {
    if (!s.offersCols.has("retry_limit")) {
      statements.push({
        id: "column:offers.retry_limit",
        category: "column",
        source: "0003_execution_lines.sql",
        sql: "ALTER TABLE offers ADD COLUMN retry_limit INTEGER NOT NULL DEFAULT 2;"
      });
    }
    const priceCol = s.offersCols.has("price")
      ? "price"
      : s.offersCols.has("agent_price")
        ? "agent_price"
        : null;
    if (priceCol && s.offersCols.has("time_window") && !s.offersIdxs.has("idx_offers_price_window_lookup")) {
      statements.push({
        id: "index:idx_offers_price_window_lookup",
        category: "index",
        source: "additive_lookup",
        sql: `CREATE INDEX IF NOT EXISTS idx_offers_price_window_lookup ON offers(${priceCol}, time_window);`
      });
    } else if (!priceCol || !s.offersCols.has("time_window")) {
      manualReviewItems.push("Cannot plan `idx_offers_price_window_lookup`: offers lacks recognizable price/time_window columns.");
    }
    if (s.offersIdxs.has("idx_offers_active_price_window")) {
      manualReviewItems.push("Legacy unique index `idx_offers_active_price_window` is still present; never auto-dropped by additive tooling (review manually if cross-category same-price offers are needed).");
    }
    if (s.offersNonSim1Count !== null && s.offersNonSim1Count > 0) {
      manualReviewItems.push(`${s.offersNonSim1Count} offer row(s) have ${s.offersSimCol || "sim_slot"} != 1 or NULL; additive tooling will NEVER mutate offers rows.`);
    }
  } else {
    manualReviewItems.push("Table `offers` is missing; inspect schema manually before running additive DDL.");
  }

  if (!s.tables.has("dedup_keys")) {
    statements.push({
      id: "table:dedup_keys",
      category: "table",
      source: "0004_dedup_keys.sql",
      sql: "CREATE TABLE IF NOT EXISTS dedup_keys (trans_id TEXT PRIMARY KEY, source TEXT NOT NULL DEFAULT 'unknown', amount REAL, customer_phone TEXT, first_seen_at TEXT NOT NULL DEFAULT (datetime('now')), last_seen_at TEXT NOT NULL DEFAULT (datetime('now')), hit_count INTEGER NOT NULL DEFAULT 1);"
    });
  } else {
    const missingDedupCols = DEDUP_KEYS_COLUMNS.filter((c) => !s.dedupKeysCols.has(c));
    if (missingDedupCols.length > 0) {
      manualReviewItems.push(`Existing table \`dedup_keys\` is missing column(s): ${missingDedupCols.join(", ")}. Review manually.`);
    }
  }
  if (!s.dedupKeysIdxs.has("idx_dedup_keys_first_seen")) {
    statements.push({
      id: "index:idx_dedup_keys_first_seen",
      category: "index",
      source: "0004_dedup_keys.sql",
      sql: "CREATE INDEX IF NOT EXISTS idx_dedup_keys_first_seen ON dedup_keys(first_seen_at DESC);"
    });
  }

  if (!s.tables.has("dedup_transids")) {
    statements.push({
      id: "table:dedup_transids",
      category: "table",
      source: "0005_dedup_transids.sql",
      sql: "CREATE TABLE IF NOT EXISTS dedup_transids (trans_id TEXT PRIMARY KEY, source TEXT NOT NULL DEFAULT 'unknown', created_at TEXT NOT NULL DEFAULT (datetime('now')));"
    });
  } else {
    const missingTransCols = DEDUP_TRANSIDS_COLUMNS.filter((c) => !s.dedupTransCols.has(c));
    if (missingTransCols.length > 0) {
      manualReviewItems.push(`Existing table \`dedup_transids\` is missing column(s): ${missingTransCols.join(", ")}. Review manually.`);
    }
  }
  if (!s.dedupTransIdxs.has("idx_dedup_transids_created_at")) {
    statements.push({
      id: "index:idx_dedup_transids_created_at",
      category: "index",
      source: "0005_dedup_transids.sql",
      sql: "CREATE INDEX IF NOT EXISTS idx_dedup_transids_created_at ON dedup_transids(created_at DESC);"
    });
  }

  if (s.tables.has("admin_settings")) {
    const simRequiredMap = new Map(SIM_0006_REQUIRED_SETTINGS);
    for (const [key, defaultVal] of BASE_ADMIN_SETTINGS_DEFAULTS) {
      if (!s.settingsMap || !s.settingsMap.has(key)) {
        statements.push({
          id: `setting:${key}`,
          category: "setting_default",
          source: simRequiredMap.has(key) ? "0006_sim1_default" : "0001_init_default",
          sql: `INSERT OR IGNORE INTO admin_settings (key, value) VALUES (${sqlStringLiteral(key)}, ${sqlStringLiteral(defaultVal)});`
        });
      } else if (simRequiredMap.has(key) && s.settingsMap.get(key) !== simRequiredMap.get(key)) {
        manualReviewItems.push(
          `Existing admin_settings.${key}="${s.settingsMap.get(key)}" differs from SIM 1 lock target "${simRequiredMap.get(key)}"; additive tooling will NOT overwrite it.`
        );
      }
    }
  } else {
    manualReviewItems.push("Table `admin_settings` is missing; inspect schema manually before inserting defaults.");
  }

  return {
    safeOnlyAdditive: true,
    executesAgainstDb: false,
    statementCount: statements.length,
    statements,
    manualReviewItems
  };
}

function buildReconciliationReport(s, expectedOffers, afterCounts = s.counts, afterResetEpoch = s.resetEpoch) {
  const offerComparison = compareOffersCatalogue(s.liveOffers, expectedOffers);
  const additivePlan = buildAdditivePlan(s);
  const migrations = [];

  // 0001_init.sql
  {
    const verified = [];
    const missing = [];
    const cannotProve = [
      "Original 0001 active_sim_tunukiwa='2' value cannot be proven if overridden by 0006_single_sim_lock.sql",
      "Original 0001 unique index idx_offers_active_price_window may have been dropped later (not re-created)",
      "Exact historical DDL CHECK constraints and foreign keys are not inferred by presence checks alone"
    ];
    for (const tbl of INIT_0001_TABLES) {
      if (s.tables.has(tbl)) verified.push(`table:${tbl}`);
      else missing.push(`table:${tbl}`);
    }
    const idxMap = { orders: s.ordersIdxs, sync_logs: s.syncLogsIdxs };
    for (const idx of INIT_0001_INDEXES) {
      if (idxMap[idx.table] && idxMap[idx.table].has(idx.name)) {
        verified.push(`index:${idx.name}`);
      } else {
        missing.push(`index:${idx.name}`);
      }
    }
    for (const key of INIT_0001_ADMIN_KEYS) {
      if (s.settingsMap && s.settingsMap.has(key)) verified.push(`admin_settings:${key}`);
      else missing.push(`admin_settings:${key}`);
    }
    migrations.push({
      migration: "0001_init.sql",
      status: missing.length > 0 ? "missing" : "cannot_prove",
      recordable: false,
      destructive: false,
      verifiedEffects: verified,
      missingEffects: missing,
      cannotProveEffects: cannotProve,
      blockers: missing.length > 0 ? [`${missing.length} required 0001 schema/setting element(s) missing`] : []
    });
  }

  // 0002_seed_offers.sql
  {
    const liveCodes = new Set(Array.isArray(s.liveOffers) ? s.liveOffers.map((o) => String(o.code || "")) : []);
    const presentLegacy = LEGACY_0002_CODES.filter((c) => liveCodes.has(c));
    migrations.push({
      migration: "0002_seed_offers.sql",
      status: "cannot_prove",
      recordable: false,
      destructive: false,
      verifiedEffects: presentLegacy.length > 0 ? [`legacy_seed_codes_present:${presentLegacy.length}/${LEGACY_0002_CODES.length}`] : [],
      missingEffects: presentLegacy.length === 0 ? ["0 legacy BF_* seed codes present in offers"] : [],
      cannotProveEffects: [
        "Cannot prove historical execution of 0002 INSERT OR IGNORE seed rows without d1_migrations history"
      ],
      blockers: []
    });
  }

  // 0003_execution_lines.sql
  {
    const verified = [];
    const missing = [];
    const cannotProve = [
      "Original 0003 ussd_execution_line_label ('Safaricom KE · Agent Line 1') cannot be proven if later replaced"
    ];
    if (s.ordersCols.has("execution_line")) verified.push("orders.execution_line");
    else missing.push("orders.execution_line");
    if (s.syncLogsCols.has("execution_line")) verified.push("sync_logs.execution_line");
    else missing.push("sync_logs.execution_line");
    if (s.offersCols.has("retry_limit")) verified.push("offers.retry_limit");
    else missing.push("offers.retry_limit");
    for (const k of ["ussd_execution_line_sim", "ussd_execution_line_sub_id", "ussd_execution_line_label"]) {
      if (s.settingsMap && s.settingsMap.has(k)) verified.push(`admin_settings:${k}`);
      else missing.push(`admin_settings:${k}`);
    }
    migrations.push({
      migration: "0003_execution_lines.sql",
      status: missing.length > 0 ? "missing" : "verified",
      recordable: false,
      destructive: false,
      verifiedEffects: verified,
      missingEffects: missing,
      cannotProveEffects: cannotProve,
      blockers: missing.length > 0 ? [`${missing.length} required 0003 effect(s) missing`] : []
    });
  }

  // 0004_dedup_keys.sql
  {
    const verified = [];
    const missing = [];
    if (s.tables.has("dedup_keys")) verified.push("table:dedup_keys");
    else missing.push("table:dedup_keys");
    for (const col of DEDUP_KEYS_COLUMNS) {
      if (s.dedupKeysCols.has(col)) verified.push(`dedup_keys.${col}`);
      else missing.push(`dedup_keys.${col}`);
    }
    if (s.dedupKeysIdxs.has("idx_dedup_keys_first_seen")) verified.push("index:idx_dedup_keys_first_seen");
    else missing.push("index:idx_dedup_keys_first_seen");
    migrations.push({
      migration: "0004_dedup_keys.sql",
      status: missing.length > 0 ? "missing" : "verified",
      recordable: false,
      destructive: false,
      verifiedEffects: verified,
      missingEffects: missing,
      cannotProveEffects: [],
      blockers: missing.length > 0 ? [`${missing.length} required 0004 effect(s) missing`] : []
    });
  }

  // 0005_dedup_transids.sql
  {
    const verified = [];
    const missing = [];
    const blockers = [];
    if (s.tables.has("dedup_transids")) verified.push("table:dedup_transids");
    else missing.push("table:dedup_transids");
    for (const col of DEDUP_TRANSIDS_COLUMNS) {
      if (s.dedupTransCols.has(col)) verified.push(`dedup_transids.${col}`);
      else missing.push(`dedup_transids.${col}`);
    }
    if (s.dedupTransIdxs.has("idx_dedup_transids_created_at")) {
      verified.push("index:idx_dedup_transids_created_at");
    } else {
      missing.push("index:idx_dedup_transids_created_at");
    }
    for (const [k, expectedVal] of SETTINGS_0005_REQUIRED) {
      if (!s.settingsMap || !s.settingsMap.has(k)) {
        missing.push(`admin_settings.${k}=${expectedVal}`);
      } else if (s.settingsMap.get(k) !== expectedVal) {
        blockers.push(`admin_settings.${k} is "${s.settingsMap.get(k)}", expected "${expectedVal}"`);
      } else {
        verified.push(`admin_settings.${k}="${expectedVal}"`);
      }
    }
    migrations.push({
      migration: "0005_dedup_transids.sql",
      status: blockers.length > 0 ? "blocked" : missing.length > 0 ? "missing" : "verified",
      recordable: false,
      destructive: false,
      verifiedEffects: verified,
      missingEffects: missing,
      cannotProveEffects: [],
      blockers
    });
  }

  // 0006_single_sim_lock.sql (strict, never mutates settings or offers)
  migrations.push(verifyMigration0006(s));

  // 0007_ussd_response.sql
  {
    const hasCol = s.ordersCols.has("ussd_response");
    migrations.push({
      migration: "0007_ussd_response.sql",
      status: hasCol ? "verified" : "missing",
      recordable: false,
      destructive: false,
      verifiedEffects: hasCol ? ["orders.ussd_response"] : [],
      missingEffects: hasCol ? [] : ["orders.ussd_response"],
      cannotProveEffects: [],
      blockers: hasCol ? [] : ["missing orders.ussd_response column"]
    });
  }

  // 0008_reset_history_and_replace_offers.sql (DESTRUCTIVE — NEVER RECORD)
  {
    const verified = [];
    const missing = [];
    if (!s.offersIdxs.has("idx_offers_active_price_window")) {
      verified.push("legacy_index_absent:idx_offers_active_price_window");
    } else {
      missing.push("legacy_index_still_present:idx_offers_active_price_window");
    }
    if (s.offersIdxs.has("idx_offers_price_window_lookup")) {
      verified.push("index:idx_offers_price_window_lookup");
    } else {
      missing.push("index:idx_offers_price_window_lookup");
    }
    if (s.resetEpoch !== null) verified.push("admin_settings.history_reset_epoch present");
    else missing.push("admin_settings.history_reset_epoch absent");

    migrations.push({
      migration: "0008_reset_history_and_replace_offers.sql",
      status: "never_record_destructive",
      recordable: false,
      destructive: true,
      verifiedEffects: verified,
      missingEffects: missing,
      cannotProveEffects: [
        "Destructive DELETE FROM orders/sync_logs/c2b_confirmations/dedup_keys/offers cannot be proven and MUST NEVER be executed or recorded",
        "Whether current history_reset_epoch originated from 0008 vs 0009 vs manual admin action cannot be proven"
      ],
      blockers: ["DESTRUCTIVE_MIGRATION: never record 0008_reset_history_and_replace_offers.sql as applied"]
    });
  }

  // 0009_clean_slate_and_exact_offers.sql (DESTRUCTIVE — NEVER RECORD)
  {
    migrations.push({
      migration: "0009_clean_slate_and_exact_offers.sql",
      status: "never_record_destructive",
      recordable: false,
      destructive: true,
      verifiedEffects: s.resetEpoch !== null && s.resetEpoch.startsWith("2027-01-v9-")
        ? ["history_reset_epoch has 2027-01-v9- prefix"]
        : [],
      missingEffects: !s.offersIdxs.has("idx_offers_price_window_lookup")
        ? ["index:idx_offers_price_window_lookup"]
        : [],
      cannotProveEffects: [
        "Destructive DELETE statements, sqlite_sequence resets, and DELETE FROM admin_settings cannot be proven and MUST NEVER be executed or recorded"
      ],
      blockers: ["DESTRUCTIVE_MIGRATION: never record 0009_clean_slate_and_exact_offers.sql as applied"]
    });
  }

  // 0010_replace_exact_31_offers.sql (DESTRUCTIVE — NEVER RECORD)
  {
    const verified = [];
    const missing = [];
    if (offerComparison.exactMatch) {
      verified.push(`offers_catalogue_exact_match:${offerComparison.expectedCount}/${offerComparison.expectedCount}`);
    } else {
      missing.push(
        `offers_catalogue_mismatch:live=${offerComparison.liveCount},exact=${offerComparison.exactMatches.length}/${offerComparison.expectedCount},missing=${offerComparison.missingExpected.length},unexpected=${offerComparison.unexpectedLive.length},suffixed=${offerComparison.suffixedCandidates.length},fieldDiffs=${offerComparison.fieldMismatches.length}`
      );
    }
    migrations.push({
      migration: "0010_replace_exact_31_offers.sql",
      status: "never_record_destructive",
      recordable: false,
      destructive: true,
      verifiedEffects: verified,
      missingEffects: missing,
      cannotProveEffects: [
        "Destructive DELETE FROM offers and sqlite_sequence reset cannot be proven and MUST NEVER be executed or recorded"
      ],
      blockers: [
        "DESTRUCTIVE_MIGRATION: never record 0010_replace_exact_31_offers.sql as applied",
        ...(offerComparison.exactMatch ? [] : ["Live offers do not match the exact 31-offer catalogue field-by-field"])
      ]
    });
  }

  // 0011_d1_single_source_of_truth.sql
  {
    migrations.push({
      migration: "0011_d1_single_source_of_truth.sql",
      status: "cannot_prove",
      recordable: false,
      destructive: false,
      verifiedEffects: [],
      missingEffects: [],
      cannotProveEffects: [
        "Documentation-only no-op migration (SELECT 1;); leave pending for the deployment workflow once safety gate is legitimately cleared"
      ],
      blockers: []
    });
  }

  const rowCountMismatches = verifyRowCounts(s.counts, afterCounts);
  const resetEpochChanged = s.resetEpoch !== afterResetEpoch;

  const recordedDestructive = s.appliedMigrations.filter((m) => NEVER_RECORD_SET.has(m));
  const blockers = [];
  if (recordedDestructive.length > 0) {
    blockers.push(`CRITICAL: destructive migration(s) already present in d1_migrations: ${recordedDestructive.join(", ")}`);
  }
  if (!s.tables.has("d1_migrations")) {
    blockers.push("missing table:d1_migrations");
  }
  if (rowCountMismatches.length > 0) {
    blockers.push(`business table row counts changed during audit: ${rowCountMismatches.join("; ")}`);
  }
  if (resetEpochChanged) {
    blockers.push(`history_reset_epoch changed during audit: before=${s.resetEpoch}, after=${afterResetEpoch}`);
  }
  for (const m of migrations) {
    if (m.destructive) continue;
    for (const b of m.blockers) blockers.push(`${m.migration}: ${b}`);
    if (m.migration !== "0002_seed_offers.sql" && m.status === "missing" && m.blockers.length === 0) {
      blockers.push(`${m.migration}: missing required effect(s): ${m.missingEffects.join(", ")}`);
    }
  }
  // Live production offers and their codes are verified and authoritative.
  // Historical 0010 catalogue comparison is reported strictly as informational and
  // is NEVER added to deployment blockers.

  return {
    mode: "read-only-audit",
    database: DB_NAME,
    databaseId: EXPECTED_DB_ID,
    writesPerformed: 0,
    recordableMigrations: [...RECORDABLE_MIGRATIONS],
    neverRecordMigrations: [...NEVER_RECORD_MIGRATIONS],
    d1MigrationsRecorded: [...s.appliedMigrations],
    historyResetEpoch: s.resetEpoch,
    businessCountsBefore: { ...s.counts },
    businessCountsAfter: { ...afterCounts },
    rowCountMismatches,
    historicalCatalogueBlocking: false,
    offerComparison,
    additivePlan,
    migrations,
    blockers,
    safeToProceed: blockers.length === 0
  };
}

function runAudit(queryD1, expectedOffers = loadExpectedOffers()) {
  const before = inspectState(queryD1);
  const afterCounts = inspectBusinessCounts(queryD1, before.tables);
  let afterResetEpoch = null;
  if (before.tables.has("admin_settings")) {
    const r = queryD1("SELECT value FROM admin_settings WHERE key = 'history_reset_epoch';");
    afterResetEpoch = r.length > 0 ? String(r[0].value ?? "") : null;
  }
  return buildReconciliationReport(before, expectedOffers, afterCounts, afterResetEpoch);
}

function printHumanReport(report) {
  console.log("=== STRICT READ-ONLY D1 RECONCILIATION REPORT ===");
  console.log(`Database: ${report.database} (${report.databaseId})`);
  console.log(`Mode: ${report.mode} | Writes performed: ${report.writesPerformed}`);
  console.log("Recorded in d1_migrations:", report.d1MigrationsRecorded);
  console.log("Never-record migrations (0008-0010):", report.neverRecordMigrations);
  console.log("Recordable migrations (this tool never inserts into d1_migrations):", report.recordableMigrations);
  console.log("history_reset_epoch:", report.historyResetEpoch);

  console.log("\n=== Business table row counts (before -> after) ===");
  for (const tbl of BUSINESS_TABLES) {
    console.log(`  ${tbl}: ${report.businessCountsBefore[tbl]} -> ${report.businessCountsAfter[tbl]}`);
  }
  if (report.rowCountMismatches.length > 0) {
    console.error("  ROW COUNT MISMATCHES:", report.rowCountMismatches);
  }

  console.log("\n=== Per-migration verification status ===");
  for (const m of report.migrations) {
    console.log(
      `  ${m.migration}: status=${m.status} recordable=${m.recordable} verified=${m.verifiedEffects.length} missing=${m.missingEffects.length} cannotProve=${m.cannotProveEffects.length} blockers=${m.blockers.length}`
    );
    for (const f of m.missingEffects) console.log(`    MISSING: ${f}`);
    for (const b of m.blockers) console.log(`    BLOCKER: ${b}`);
    for (const c of m.cannotProveEffects) console.log(`    CANNOT_PROVE: ${c}`);
  }

  const oc = report.offerComparison;
  console.log("\n=== Historical 0010 31-Offer Comparison (Informational Only — Non-Blocking) ===");
  console.log(
    `  exactMatch=${oc.exactMatch} | live=${oc.liveCount} archived0010=${oc.expectedCount} | exact=${oc.exactMatches.length} missing=${oc.missingExpected.length} unexpected=${oc.unexpectedLive.length} suffixed=${oc.suffixedCandidates.length} duplicates=${oc.duplicateLiveCodes.length} fieldMismatches=${oc.fieldMismatches.length}`
  );
  if (oc.error) console.log(`  ERROR: ${oc.error}`);
  for (const m of oc.missingExpected) console.log(`  MISSING_OFFER: ${m.code} (${m.name})`);
  for (const u of oc.unexpectedLive) console.log(`  UNEXPECTED_OFFER: ${u.code} (${u.name})`);
  for (const s of oc.suffixedCandidates) {
    console.log(`  SUFFIXED_NOT_EQUIVALENT: live=${s.liveCode} vs expected=${s.expectedCode} (suffix="${s.suffix}")`);
  }
  for (const d of oc.duplicateLiveCodes) console.log(`  DUPLICATE_CODE: ${d}`);
  for (const fm of oc.fieldMismatches) {
    console.log(`  FIELD_MISMATCH: ${fm.code}`);
    for (const diff of fm.diffs) {
      console.log(`    ${diff.field}: expected=${JSON.stringify(diff.expected)} actual=${JSON.stringify(diff.actual)}`);
    }
  }

  if (report.additivePlan) {
    console.log(`\n=== Safe Additive Plan (dry-run only; ${report.additivePlan.statementCount} statement(s)) ===`);
    for (const st of report.additivePlan.statements) {
      console.log(`  [${st.category}] ${st.id}: ${st.sql}`);
    }
    if (report.additivePlan.manualReviewItems.length > 0) {
      console.log("  Manual review items (never auto-modified):");
      for (const item of report.additivePlan.manualReviewItems) {
        console.log(`    - ${item}`);
      }
    }
  }

  console.log("\n=== Summary Blockers ===");
  if (report.blockers.length === 0) {
    console.log("  No non-destructive schema/catalogue blockers detected.");
  } else {
    for (const b of report.blockers) console.log(`  - ${b}`);
  }
  console.log("\nNo SQL writes performed. d1_migrations was not modified.");
}

function main(argv = process.argv.slice(2)) {
  assertReadOnlyCliArgs(argv);
  assertConfigAndEnv();
  const queryD1 = createWranglerQueryExecutor();
  const report = runAudit(queryD1);

  if (argv.includes("--json")) {
    console.log(JSON.stringify(report, null, 2));
  } else {
    printHumanReport(report);
  }

  if (!report.safeToProceed) {
    process.exitCode = 1;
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
  WRANGLER_VERSION,
  DB_NAME,
  EXPECTED_DB_ID,
  ALL_MIGRATIONS,
  RECORDABLE_MIGRATIONS,
  NEVER_RECORD_MIGRATIONS,
  BUSINESS_TABLES,
  CORE_TABLES,
  SIM_0006_REQUIRED_SETTINGS,
  SETTINGS_0005_REQUIRED,
  BASE_ADMIN_SETTINGS_DEFAULTS,
  OFFER_COMPARISON_FIELDS,
  FORBIDDEN_SQL,
  assertReadOnlyCliArgs,
  assertReadOnlySql,
  buildQuietWranglerEnv,
  parseWranglerJsonOutput,
  parseSqlTupleValues,
  parseExpectedOffersFromSqlText,
  loadExpectedOffers,
  normalizeLiveOfferRow,
  compareOffersCatalogue,
  inspectBusinessCounts,
  inspectState,
  verifyRowCounts,
  verifyMigration0006,
  buildAdditivePlan,
  buildReconciliationReport,
  runAudit
};
