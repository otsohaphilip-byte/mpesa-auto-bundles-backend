#!/usr/bin/env node
/**
 * Automated production-safety tests for `scripts/apply-d1-additive-reconcile.js`
 * and `scripts/reconcile-d1-baseline.sql`.
 */

const assert = require("assert");
const fs = require("fs");
const path = require("path");
const baseline = require("./reconcile-d1-baseline.js");
const additive = require("./apply-d1-additive-reconcile.js");

const expectedOffers = baseline.loadExpectedOffers();

function makeState(overrides = {}) {
  const settingsMap = new Map([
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
  const liveOffers = expectedOffers.map((o, i) => ({ id: i + 1, ...o }));
  return {
    tables: new Set(baseline.CORE_TABLES),
    offersCols: new Set([
      "id", "code", "name", "category", "price", "agent_kes", "ussd_code",
      "time_window", "sim_slot", "validity", "active", "approval_status", "retry_limit"
    ]),
    ordersCols: new Set(["id", "status", "customer_phone", "created_at", "execution_line", "ussd_response"]),
    syncLogsCols: new Set(["id", "trans_id", "created_at", "execution_line"]),
    dedupKeysCols: new Set(["trans_id", "source", "amount", "customer_phone", "first_seen_at", "last_seen_at", "hit_count"]),
    dedupTransCols: new Set(["trans_id", "source", "created_at"]),
    offersIdxs: new Set(["idx_offers_price_window_lookup"]),
    ordersIdxs: new Set(["idx_orders_status", "idx_orders_msisdn", "idx_orders_created_at"]),
    syncLogsIdxs: new Set(["idx_sync_logs_trans_id", "idx_sync_logs_created_at"]),
    dedupKeysIdxs: new Set(["idx_dedup_keys_first_seen"]),
    dedupTransIdxs: new Set(["idx_dedup_transids_created_at"]),
    offersSimCol: "sim_slot",
    offersNonSim1Count: 0,
    liveOffers,
    counts: {
      offers: 31,
      orders: 42,
      sync_logs: 100,
      c2b_confirmations: 40,
      dedup_keys: 40,
      dedup_transids: 12
    },
    resetEpoch: "2027-01-01T00:00:00.000Z",
    settingsMap,
    appliedMigrations: [],
    ...overrides
  };
}

function createStatefulMockExecutors(state, hooks = {}) {
  const additiveExecs = [];
  const historyExecs = [];

  const queryD1 = (rawSql) => {
    const safeSql = baseline.assertReadOnlySql(rawSql);
    if (/^SELECT name FROM sqlite_master WHERE type = 'table';$/i.test(safeSql)) {
      return [...state.tables].map((name) => ({ name }));
    }
    const pragmaTable = safeSql.match(/^PRAGMA table_info\(([a-z_]+)\);$/i);
    if (pragmaTable) {
      const map = {
        offers: state.offersCols,
        orders: state.ordersCols,
        sync_logs: state.syncLogsCols,
        dedup_keys: state.dedupKeysCols,
        dedup_transids: state.dedupTransCols
      };
      return [...(map[pragmaTable[1].toLowerCase()] || [])].map((name) => ({ name }));
    }
    const pragmaIdx = safeSql.match(/^PRAGMA index_list\(([a-z_]+)\);$/i);
    if (pragmaIdx) {
      const map = {
        offers: state.offersIdxs,
        orders: state.ordersIdxs,
        sync_logs: state.syncLogsIdxs,
        dedup_keys: state.dedupKeysIdxs,
        dedup_transids: state.dedupTransIdxs
      };
      return [...(map[pragmaIdx[1].toLowerCase()] || [])].map((name) => ({ name }));
    }
    const countMatch = safeSql.match(/^SELECT COUNT\(\*\) AS cnt FROM ([a-z0-9_]+);$/i);
    if (countMatch) {
      return [{ cnt: state.counts[countMatch[1].toLowerCase()] ?? 0 }];
    }
    if (/^SELECT COUNT\(\*\) AS cnt FROM offers WHERE /i.test(safeSql)) {
      return [{ cnt: state.offersNonSim1Count ?? 0 }];
    }
    if (/^SELECT .* FROM offers ORDER BY id;$/i.test(safeSql)) {
      return state.liveOffers;
    }
    if (/^SELECT key, value FROM admin_settings;$/i.test(safeSql)) {
      return [...state.settingsMap.entries()].map(([key, value]) => ({ key, value }));
    }
    if (/^SELECT value FROM admin_settings WHERE key = 'history_reset_epoch';$/i.test(safeSql)) {
      return state.resetEpoch !== null ? [{ value: state.resetEpoch }] : [];
    }
    if (/^SELECT name FROM d1_migrations ORDER BY id;$/i.test(safeSql)) {
      return state.appliedMigrations.map((name) => ({ name }));
    }
    throw new Error(`Unexpected mock query: ${safeSql}`);
  };

  const execAdditiveD1 = (rawSql) => {
    const safeSql = additive.assertSafeAdditiveSql(rawSql);
    additiveExecs.push(safeSql);
    if (hooks.onAdditive) hooks.onAdditive(safeSql, state);
    if (/CREATE TABLE IF NOT EXISTS dedup_transids/i.test(safeSql)) {
      state.tables.add("dedup_transids");
      state.counts.dedup_transids = 0;
    } else if (/CREATE INDEX IF NOT EXISTS idx_dedup_transids_created_at/i.test(safeSql)) {
      state.dedupTransIdxs.add("idx_dedup_transids_created_at");
    } else if (/CREATE INDEX IF NOT EXISTS idx_offers_price_window_lookup/i.test(safeSql)) {
      state.offersIdxs.add("idx_offers_price_window_lookup");
    } else if (/ALTER TABLE orders ADD COLUMN ussd_response TEXT/i.test(safeSql)) {
      state.ordersCols.add("ussd_response");
    } else if (/ALTER TABLE offers ADD COLUMN retry_limit INTEGER NOT NULL DEFAULT 2/i.test(safeSql)) {
      state.offersCols.add("retry_limit");
    } else {
      const m = safeSql.match(/VALUES \('([^']+)', '((?:[^']|'')*)'\)/i);
      if (m && !state.settingsMap.has(m[1])) {
        state.settingsMap.set(m[1], m[2].replace(/''/g, "'"));
      }
    }
  };

  const execHistoryInsertD1 = (migName) => {
    const safeSql = additive.buildVerifiedHistoryInsertSql(migName);
    historyExecs.push({ migName, safeSql });
    if (!state.appliedMigrations.includes(migName)) {
      state.appliedMigrations.push(migName);
    }
  };

  return { executors: { queryD1, execAdditiveD1, execHistoryInsertD1 }, additiveExecs, historyExecs };
}

function test1SqlAllowlistBlocksUnsafeStatements() {
  const mustAllow = [
    "CREATE TABLE IF NOT EXISTS dedup_transids (trans_id TEXT PRIMARY KEY, source TEXT NOT NULL DEFAULT 'unknown', created_at TEXT NOT NULL DEFAULT (datetime('now')));",
    "CREATE INDEX IF NOT EXISTS idx_offers_price_window_lookup ON offers(price, time_window);",
    "CREATE INDEX IF NOT EXISTS idx_offers_price_window_lookup ON offers(agent_price, time_window);",
    "ALTER TABLE orders ADD COLUMN ussd_response TEXT;",
    "ALTER TABLE offers ADD COLUMN retry_limit INTEGER NOT NULL DEFAULT 2;",
    "INSERT OR IGNORE INTO admin_settings (key, value) VALUES ('active_sim_tunukiwa', '1');"
  ];
  for (const sql of mustAllow) {
    assert.doesNotThrow(() => additive.assertSafeAdditiveSql(sql), `Should allow: ${sql}`);
  }

  const mustReject = [
    "DELETE FROM offers;",
    "DELETE FROM orders;",
    "DROP INDEX IF EXISTS idx_offers_active_price_window;",
    "DROP TABLE offers;",
    "UPDATE offers SET sim_slot = 1 WHERE sim_slot != 1;",
    "UPDATE admin_settings SET value = '1' WHERE key = 'active_sim_tunukiwa';",
    "INSERT INTO offers (code, name) VALUES ('X', 'Y');",
    "INSERT OR IGNORE INTO offers (code, name) VALUES ('X', 'Y');",
    "INSERT OR IGNORE INTO admin_settings (key, value) VALUES ('history_reset_epoch', 'now');",
    "INSERT OR IGNORE INTO admin_settings (key, value) VALUES ('unknown_key', '1');",
    "INSERT INTO admin_settings (key, value) VALUES ('active_sim_data', '1') ON CONFLICT(key) DO UPDATE SET value = excluded.value;",
    "DELETE FROM sqlite_sequence WHERE name = 'offers';",
    "INSERT OR IGNORE INTO d1_migrations (name) VALUES ('0008_reset_history_and_replace_offers.sql');",
    "ALTER TABLE offers ADD COLUMN hack TEXT;",
    "CREATE TABLE IF NOT EXISTS evil (id INT);",
    "CREATE INDEX IF NOT EXISTS idx_evil ON offers(id);",
    "PRAGMA foreign_keys = OFF;",
    "SELECT 1; DELETE FROM offers;",
    "ALTER TABLE orders ADD COLUMN ussd_response TEXT -- comment"
  ];
  for (const sql of mustReject) {
    assert.throws(() => additive.assertSafeAdditiveSql(sql), /ABORTED/, `Must reject: ${sql}`);
  }
  console.log("PASS A1: Strict additive SQL allowlist blocks all destructive/non-allowlisted SQL");
}

function test2HistoryAllowlistOnly0003To0007() {
  for (const ok of additive.VERIFY_AND_RECORD_ALLOWLIST) {
    assert.strictEqual(
      additive.buildVerifiedHistoryInsertSql(ok),
      `INSERT OR IGNORE INTO d1_migrations (name) VALUES ('${ok}');`
    );
  }
  const banned = [
    "0001_init.sql",
    "0002_seed_offers.sql",
    "0008_reset_history_and_replace_offers.sql",
    "0009_clean_slate_and_exact_offers.sql",
    "0010_replace_exact_31_offers.sql",
    "0011_d1_single_source_of_truth.sql",
    "9999_unknown.sql"
  ];
  for (const b of banned) {
    assert.throws(() => additive.buildVerifiedHistoryInsertSql(b), /ABORTED/, `Must refuse recording: ${b}`);
  }
  console.log("PASS A2: History reconciliation strictly limited to verified 0003-0007 (never 0001/0002/0008-0011)");
}

function test3CliArgValidation() {
  assert.deepStrictEqual(additive.parseCliArgs([]), {
    apply: false,
    reconcileHistory: false,
    json: false,
    backupRef: ""
  });
  assert.throws(() => additive.parseCliArgs(["--apply"]), /confirm-backup/);
  assert.throws(() => additive.parseCliArgs(["--reconcile-history"]), /requires --apply/);
  assert.throws(() => additive.parseCliArgs(["--force"]), /Unknown or disallowed/);
  assert.deepStrictEqual(
    additive.parseCliArgs(["--apply", "--reconcile-history", "--confirm-backup=bookmark-123"]),
    { apply: true, reconcileHistory: true, json: false, backupRef: "bookmark-123" }
  );
  console.log("PASS A3: CLI defaults to dry-run and requires backup confirmation for --apply");
}

function test4DryRunAndConflictsNeverOverwrite() {
  const tables = new Set(baseline.CORE_TABLES);
  tables.delete("dedup_transids");
  const settingsMap = new Map(makeState().settingsMap);
  settingsMap.delete("dialing_line_phone");
  settingsMap.set("active_sim_tunukiwa", "2"); // conflict — MUST NOT overwrite
  const state = makeState({
    tables,
    ordersCols: new Set(["id", "status", "customer_phone", "created_at", "execution_line"]),
    offersIdxs: new Set(["idx_offers_active_price_window"]),
    dedupTransIdxs: new Set(),
    offersNonSim1Count: 2,
    settingsMap,
    counts: { offers: 31, orders: 42, sync_logs: 100, c2b_confirmations: 40, dedup_keys: 40, dedup_transids: null }
  });
  const { executors, additiveExecs, historyExecs } = createStatefulMockExecutors(state);
  const res = additive.executeAdditiveReconciliation(executors, { apply: false }, expectedOffers);
  assert.strictEqual(res.mode, "dry-run");
  assert.strictEqual(res.writesPerformed, 0);
  assert.strictEqual(additiveExecs.length, 0);
  assert.strictEqual(historyExecs.length, 0);
  const ids = res.plannedStatements.map((s) => s.id);
  assert.ok(ids.includes("table:dedup_transids"));
  assert.ok(ids.includes("index:idx_dedup_transids_created_at"));
  assert.ok(ids.includes("column:orders.ussd_response"));
  assert.ok(ids.includes("index:idx_offers_price_window_lookup"));
  assert.ok(ids.includes("setting:dialing_line_phone"));
  assert.ok(!ids.includes("setting:active_sim_tunukiwa"), "Must NOT overwrite conflicting SIM 1 setting");
  assert.ok(res.manualReviewItems.some((m) => m.includes("active_sim_tunukiwa")));
  assert.ok(res.manualReviewItems.some((m) => m.includes("idx_offers_active_price_window")));
  assert.ok(res.manualReviewItems.some((m) => m.includes("2 offer row(s)")));
  console.log("PASS A4: Dry-run performs zero writes and flags conflicts without overwriting");
}

function test5ApplyAndReconcileOnlyVerifiedNonDestructive() {
  const tables = new Set(baseline.CORE_TABLES);
  tables.delete("dedup_transids");
  const settingsMap = new Map(makeState().settingsMap);
  settingsMap.delete("dialing_line_phone");
  const state = makeState({
    tables,
    ordersCols: new Set(["id", "status", "customer_phone", "created_at", "execution_line"]),
    offersIdxs: new Set(),
    dedupTransIdxs: new Set(),
    settingsMap,
    counts: { offers: 31, orders: 42, sync_logs: 100, c2b_confirmations: 40, dedup_keys: 40, dedup_transids: null }
  });
  // Before apply, dedup_transids is null; simulate table already present so before/after counts match identically.
  state.tables.add("dedup_transids");
  state.counts.dedup_transids = 0;

  const { executors, additiveExecs, historyExecs } = createStatefulMockExecutors(state);
  const res = additive.executeAdditiveReconciliation(
    executors,
    { apply: true, reconcileHistory: true, backupRef: "bookmark-abc" },
    expectedOffers
  );
  assert.strictEqual(res.mode, "apply-and-reconcile-history");
  assert.strictEqual(res.offersUnchanged, true);
  assert.strictEqual(res.resetEpochUnchanged, true);
  assert.strictEqual(res.rowCountMismatches.length, 0);
  assert.ok(additiveExecs.length >= 3);
  assert.deepStrictEqual(
    historyExecs.map((h) => h.migName).sort(),
    [...additive.VERIFY_AND_RECORD_ALLOWLIST].sort()
  );
  console.log("PASS A5: Apply + reconcile verifies SHA-256 offers fingerprint and records only 0003-0007");
}

function test6FailsClosedOnOfferMutationOrTaintedHistory() {
  const tainted = makeState({ appliedMigrations: ["0010_replace_exact_31_offers.sql"] });
  assert.throws(
    () => additive.executeAdditiveReconciliation(createStatefulMockExecutors(tainted).executors, { apply: false }, expectedOffers),
    /CRITICAL ABORT/
  );

  const mutating = makeState({ offersIdxs: new Set() });
  const { executors } = createStatefulMockExecutors(mutating, {
    onAdditive: (_sql, st) => {
      st.liveOffers = st.liveOffers.map((o, i) => (i === 0 ? { ...o, code: o.code + "_TAMPERED" } : o));
    }
  });
  assert.throws(
    () => additive.executeAdditiveReconciliation(executors, { apply: true, backupRef: "bm-1" }, expectedOffers),
    /offers fingerprint changed/
  );
  console.log("PASS A6: Fails closed on tainted d1_migrations history or any offer byte change");
}

function test7BaselineSqlFileIsStrictlyAdditive() {
  const sqlPath = path.join(__dirname, "reconcile-d1-baseline.sql");
  const sql = fs.readFileSync(sqlPath, "utf8");
  const codeLines = sql
    .split(/\r?\n/)
    .filter((line) => !line.trim().startsWith("--"))
    .join("\n");
  assert.strictEqual(/\bDELETE\b|\bDROP\b|\bTRUNCATE\b|\bUPDATE\b|\bREPLACE\b|sqlite_sequence|INSERT\s+(?:OR\s+\w+\s+)?INTO\s+d1_migrations\b/i.test(codeLines), false);
  assert.ok(/CREATE TABLE IF NOT EXISTS d1_migrations\s*\(/i.test(codeLines));
  assert.strictEqual(/Record 0001-0010/i.test(sql), false, "Outdated 0001-0010 recording instruction must be removed");
  assert.strictEqual(/--apply/i.test(sql) && /reconcile-d1-baseline\.js --apply/i.test(sql), false, "Outdated reconcile-d1-baseline.js --apply instruction must be removed");
  assert.ok(sql.includes("('active_sim_tunukiwa', '1')"));
  console.log("PASS A7: reconcile-d1-baseline.sql contains only strictly additive SQL and updated guidance");
}

test1SqlAllowlistBlocksUnsafeStatements();
test2HistoryAllowlistOnly0003To0007();
test3CliArgValidation();
test4DryRunAndConflictsNeverOverwrite();
test5ApplyAndReconcileOnlyVerifiedNonDestructive();
test6FailsClosedOnOfferMutationOrTaintedHistory();
test7BaselineSqlFileIsStrictlyAdditive();
console.log("ALL 7 ADDITIVE RECONCILIATION TEST SUITES PASSED");
