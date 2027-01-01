#!/usr/bin/env node
/**
 * Automated production-safety tests for `scripts/reconcile-d1-baseline.js`.
 *
 * Verifies:
 * 1. Migrations 0008, 0009, and 0010 are NEVER recorded as applied (and nothing is inserted into d1_migrations).
 * 2. No destructive or mutating SQL can ever be executed; --apply and write flags fail closed.
 * 3. Existing offer codes and fields are NOT assumed equivalent (all 11 fields + suffixed codes checked strictly).
 * 4. Existing business records are preserved (all 6 business tables including dedup_transids checked before/after).
 * 5. Incomplete migration effects fail closed (especially 0006 SIM 1 lock).
 * 6. Default read-only audit performs ZERO writes.
 * 7. Deployment workflow safety gate for 0008/0009/0010 remains intact.
 */

const assert = require("assert");
const fs = require("fs");
const path = require("path");
const mod = require("./reconcile-d1-baseline.js");

const {
  ALL_MIGRATIONS,
  RECORDABLE_MIGRATIONS,
  NEVER_RECORD_MIGRATIONS,
  BUSINESS_TABLES,
  CORE_TABLES,
  SIM_0006_REQUIRED_SETTINGS,
  SETTINGS_0005_REQUIRED,
  OFFER_COMPARISON_FIELDS,
  assertReadOnlyCliArgs,
  assertReadOnlySql,
  buildQuietWranglerEnv,
  parseWranglerJsonOutput,
  loadExpectedOffers,
  compareOffersCatalogue,
  verifyRowCounts,
  verifyMigration0006,
  buildReconciliationReport,
  runAudit
} = mod;

const expectedOffers = loadExpectedOffers();

function makeCompleteState(overrides = {}) {
  const settingsMap = new Map([
    ["master_enabled", "true"],
    ["enterprise_name", "Scanford Zion Enterprise"],
    ["mpesa_till", "1731432"],
    ["mpesa_shortcode", "1260696"],
    ["accessibility_fallback_enabled", "true"],
    ["aggregator_route_b_enabled", "false"],
    ["sms_auto_parse_enabled", "true"],
    ["wake_lock_seconds", "25"],
    ["max_retries", "2"],
    ...SETTINGS_0005_REQUIRED,
    ...SIM_0006_REQUIRED_SETTINGS,
    ["dialing_msisdn", "0181678731"]
  ]);
  const liveOffers = expectedOffers.map((o, idx) => ({ id: idx + 1, ...o }));
  return {
    tables: new Set(CORE_TABLES),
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
    resetEpoch: null,
    settingsMap,
    appliedMigrations: [],
    ...overrides
  };
}

function createMockReadOnlyExecutor(state) {
  const executedSql = [];
  const queryD1 = (rawSql) => {
    const safeSql = assertReadOnlySql(rawSql);
    executedSql.push(safeSql);

    if (/^SELECT name FROM sqlite_master WHERE type = 'table';$/i.test(safeSql)) {
      return [...state.tables].map((name) => ({ name }));
    }
    const pragmaTable = safeSql.match(/^PRAGMA table_info\(([a-z_]+)\);$/i);
    if (pragmaTable) {
      const tbl = pragmaTable[1].toLowerCase();
      const map = {
        offers: state.offersCols,
        orders: state.ordersCols,
        sync_logs: state.syncLogsCols,
        dedup_keys: state.dedupKeysCols,
        dedup_transids: state.dedupTransCols
      };
      return [...(map[tbl] || [])].map((name) => ({ name }));
    }
    const pragmaIdx = safeSql.match(/^PRAGMA index_list\(([a-z_]+)\);$/i);
    if (pragmaIdx) {
      const tbl = pragmaIdx[1].toLowerCase();
      const map = {
        offers: state.offersIdxs,
        orders: state.ordersIdxs,
        sync_logs: state.syncLogsIdxs,
        dedup_keys: state.dedupKeysIdxs,
        dedup_transids: state.dedupTransIdxs
      };
      return [...(map[tbl] || [])].map((name) => ({ name }));
    }
    const countMatch = safeSql.match(/^SELECT COUNT\(\*\) AS cnt FROM ([a-z0-9_]+);$/i);
    if (countMatch) {
      const tbl = countMatch[1].toLowerCase();
      return [{ cnt: state.counts[tbl] ?? 0 }];
    }
    if (/^SELECT COUNT\(\*\) AS cnt FROM offers WHERE /i.test(safeSql)) {
      return [{ cnt: state.offersNonSim1Count ?? 0 }];
    }
    if (/^SELECT .* FROM offers ORDER BY id;$/i.test(safeSql)) {
      return state.liveOffers || [];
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
    throw new Error(`Unexpected SQL in mock executor: ${safeSql}`);
  };
  return { queryD1, executedSql };
}

function test1NeverRecords0008To0010OrAnyMigration() {
  assert.deepStrictEqual(RECORDABLE_MIGRATIONS, []);
  assert.deepStrictEqual(NEVER_RECORD_MIGRATIONS, [
    "0008_reset_history_and_replace_offers.sql",
    "0009_clean_slate_and_exact_offers.sql",
    "0010_replace_exact_31_offers.sql"
  ]);
  const report = buildReconciliationReport(makeCompleteState(), expectedOffers);
  assert.deepStrictEqual(report.recordableMigrations, []);
  assert.strictEqual(report.writesPerformed, 0);
  for (const name of NEVER_RECORD_MIGRATIONS) {
    const entry = report.migrations.find((m) => m.migration === name);
    assert.ok(entry, `Missing report entry for ${name}`);
    assert.strictEqual(entry.recordable, false, `${name} must never be recordable`);
    assert.strictEqual(entry.destructive, true, `${name} must be flagged destructive`);
    assert.strictEqual(entry.status, "never_record_destructive");
  }
  for (const entry of report.migrations) {
    assert.strictEqual(entry.recordable, false, `${entry.migration} must not be auto-recorded`);
  }
  // If a destructive migration was somehow already in d1_migrations, report flags CRITICAL blocker.
  const tainted = buildReconciliationReport(
    makeCompleteState({ appliedMigrations: ["0008_reset_history_and_replace_offers.sql"] }),
    expectedOffers
  );
  assert.strictEqual(tainted.safeToProceed, false);
  assert.ok(tainted.blockers.some((b) => b.includes("0008_reset_history_and_replace_offers.sql")));
  console.log("PASS 1: 0008, 0009, 0010 (and 0001-0011) are never recorded as applied");
}

function test2NoDestructiveSqlAndWriteFlagsRejected() {
  const mustReject = [
    "DELETE FROM offers;",
    "DELETE FROM orders WHERE id = 1;",
    "INSERT INTO d1_migrations (name) VALUES ('0001_init.sql');",
    "INSERT OR IGNORE INTO admin_settings (key, value) VALUES ('active_sim_data', '1');",
    "UPDATE offers SET sim_slot = 1;",
    "UPDATE admin_settings SET value = '1';",
    "ALTER TABLE orders ADD COLUMN ussd_response TEXT;",
    "CREATE TABLE IF NOT EXISTS dedup_transids (trans_id TEXT PRIMARY KEY);",
    "DROP TABLE offers;",
    "DROP INDEX IF EXISTS idx_offers_active_price_window;",
    "TRUNCATE TABLE orders;",
    "REPLACE INTO offers (code) VALUES ('X');",
    "PRAGMA foreign_keys = OFF;",
    "PRAGMA writable_schema(1);",
    "SELECT 1; DELETE FROM offers;",
    "SELECT 1 -- comment"
  ];
  for (const sql of mustReject) {
    assert.throws(() => assertReadOnlySql(sql), /ABORTED/, `Must reject SQL: ${sql}`);
  }
  const mustAllow = [
    "SELECT name FROM sqlite_master WHERE type = 'table';",
    "PRAGMA table_info(offers);",
    "PRAGMA index_list(orders);",
    "SELECT COUNT(*) AS cnt FROM dedup_transids;"
  ];
  for (const sql of mustAllow) {
    assert.doesNotThrow(() => assertReadOnlySql(sql), `Must allow read-only SQL: ${sql}`);
  }
  for (const flag of ["--apply", "--apply=true", "--write", "--execute", "--record", "--force", "--migrate", "--seed", "--reset"]) {
    assert.throws(() => assertReadOnlyCliArgs([flag]), /ABORTED/, `Must reject flag: ${flag}`);
  }
  assert.doesNotThrow(() => assertReadOnlyCliArgs(["--dry-run", "--json"]));
  // Ensure source script itself has no d1_migrations INSERT execution.
  const src = fs.readFileSync(path.join(__dirname, "reconcile-d1-baseline.js"), "utf8");
  assert.strictEqual(/INSERT\s+OR\s+IGNORE\s+INTO\s+d1_migrations/i.test(src), false);
  assert.strictEqual(/INSERT\s+INTO\s+d1_migrations/i.test(src), false);
  console.log("PASS 2: No destructive SQL allowed and write flags fail closed");
}

function test3OfferCatalogueExactFieldByFieldComparison() {
  assert.strictEqual(expectedOffers.length, 31);
  assert.strictEqual(OFFER_COMPARISON_FIELDS.length, 11);

  // Exact match
  const exactLive = expectedOffers.map((o, i) => ({ id: i + 1, ...o }));
  const exactRes = compareOffersCatalogue(exactLive, expectedOffers);
  assert.strictEqual(exactRes.exactMatch, true);
  assert.strictEqual(exactRes.exactMatches.length, 31);

  // Exact match using legacy Worker column aliases (agent_price, safaricom_price, sim)
  const aliasedLive = expectedOffers.map((o, i) => ({
    id: i + 1,
    code: o.code,
    name: o.name,
    category: o.category,
    agent_price: o.price,
    safaricom_price: o.agent_kes,
    ussd_code: o.ussd_code,
    time_window: o.time_window,
    sim: o.sim_slot,
    validity: o.validity,
    active: o.active,
    approval_status: o.approval_status
  }));
  assert.strictEqual(compareOffersCatalogue(aliasedLive, expectedOffers).exactMatch, true);

  // Suffixed offer code MUST NOT be treated as equivalent!
  const suffixedLive = exactLive.map((o) => ({ ...o }));
  suffixedLive[0].code = `${suffixedLive[0].code}_V2`;
  const suffixedRes = compareOffersCatalogue(suffixedLive, expectedOffers);
  assert.strictEqual(suffixedRes.exactMatch, false);
  assert.strictEqual(suffixedRes.missingExpected.length, 1);
  assert.strictEqual(suffixedRes.unexpectedLive.length, 1);
  assert.strictEqual(suffixedRes.suffixedCandidates.length, 1);
  assert.strictEqual(suffixedRes.suffixedCandidates[0].equivalent, false);
  assert.strictEqual(suffixedRes.suffixedCandidates[0].suffix, "_V2");

  // Mutating each of the 10 non-code fields individually must fail exactMatch.
  const mutations = [
    ["name", "1.5GB 3hrs"],
    ["category", "tunukiwa"],
    ["price", 53],
    ["agent_kes", 51],
    ["ussd_code", "*180*5*2*BF*7*1 #"],
    ["time_window", "12am-7pm"],
    ["sim_slot", 2],
    ["validity", "3hrs"],
    ["active", 0],
    ["approval_status", "pending"]
  ];
  for (const [field, badValue] of mutations) {
    const mutated = exactLive.map((o) => ({ ...o }));
    mutated[0][field] = badValue;
    const res = compareOffersCatalogue(mutated, expectedOffers);
    assert.strictEqual(res.exactMatch, false, `Field ${field} mismatch must fail exactMatch`);
    assert.strictEqual(res.fieldMismatches.length, 1);
    assert.strictEqual(res.fieldMismatches[0].diffs[0].field, field);
  }

  // Duplicate code must fail even if all 31 expected codes exist.
  const dupLive = [...exactLive, { ...exactLive[0], id: 99 }];
  const dupRes = compareOffersCatalogue(dupLive, expectedOffers);
  assert.strictEqual(dupRes.exactMatch, false);
  assert.deepStrictEqual(dupRes.duplicateLiveCodes, [expectedOffers[0].code]);

  // Extra or missing offer must fail.
  const missingOne = exactLive.slice(1);
  assert.strictEqual(compareOffersCatalogue(missingOne, expectedOffers).exactMatch, false);
  console.log("PASS 3: Offer catalogue compares all 11 fields strictly and rejects suffixed codes");
}

function test4BusinessRecordsPreservedIncludingDedupTransids() {
  assert.ok(BUSINESS_TABLES.includes("dedup_transids"));
  const before = {
    offers: 31,
    orders: 42,
    sync_logs: 100,
    c2b_confirmations: 40,
    dedup_keys: 40,
    dedup_transids: 12
  };
  assert.deepStrictEqual(verifyRowCounts(before, { ...before }), []);
  for (const tbl of BUSINESS_TABLES) {
    const changed = { ...before, [tbl]: before[tbl] - 1 };
    const mismatches = verifyRowCounts(before, changed);
    assert.strictEqual(mismatches.length, 1, `Row count check must detect change in ${tbl}`);
    assert.ok(mismatches[0].includes(tbl));
  }
  assert.strictEqual(verifyRowCounts({ ...before, dedup_transids: null }, { ...before, dedup_transids: 0 }).length, 1);
  const report = buildReconciliationReport(makeCompleteState(), expectedOffers, { ...before, dedup_transids: 11 });
  assert.strictEqual(report.safeToProceed, false);
  assert.ok(report.rowCountMismatches.some((m) => m.includes("dedup_transids")));
  console.log("PASS 4: All 6 business tables (including dedup_transids) verified for zero drift");
}

function test5IncompleteMigrationEffectsFailClosed() {
  // 0006 strict checks
  assert.strictEqual(verifyMigration0006(makeCompleteState()).status, "verified");

  const nonSim1 = makeCompleteState({ offersNonSim1Count: 1 });
  assert.strictEqual(verifyMigration0006(nonSim1).status, "blocked");
  assert.strictEqual(buildReconciliationReport(nonSim1, expectedOffers).safeToProceed, false);

  const noSimCol = makeCompleteState({ offersSimCol: null, offersNonSim1Count: null });
  assert.strictEqual(verifyMigration0006(noSimCol).status, "blocked");

  const zeroOffers = makeCompleteState({
    counts: { ...makeCompleteState().counts, offers: 0 },
    liveOffers: []
  });
  assert.strictEqual(verifyMigration0006(zeroOffers).status, "blocked");

  const badSettings = new Map(makeCompleteState().settingsMap);
  badSettings.set("active_sim_tunukiwa", "2");
  const mismatch0006 = makeCompleteState({ settingsMap: badSettings });
  assert.strictEqual(verifyMigration0006(mismatch0006).status, "blocked");
  assert.strictEqual(buildReconciliationReport(mismatch0006, expectedOffers).safeToProceed, false);

  const missingSettingMap = new Map(makeCompleteState().settingsMap);
  missingSettingMap.delete("dialing_line_phone");
  const missing0006 = makeCompleteState({ settingsMap: missingSettingMap });
  assert.strictEqual(verifyMigration0006(missing0006).status, "missing");
  assert.strictEqual(buildReconciliationReport(missing0006, expectedOffers).safeToProceed, false);

  // Missing 0004 / 0005 / 0007 effects
  const missingDedupTrans = new Set(CORE_TABLES);
  missingDedupTrans.delete("dedup_transids");
  const r5 = buildReconciliationReport(makeCompleteState({ tables: missingDedupTrans }), expectedOffers);
  assert.strictEqual(r5.migrations.find((m) => m.migration === "0005_dedup_transids.sql").status, "missing");
  assert.strictEqual(r5.safeToProceed, false);

  const r7 = buildReconciliationReport(
    makeCompleteState({ ordersCols: new Set(["id", "execution_line"]) }),
    expectedOffers
  );
  assert.strictEqual(r7.migrations.find((m) => m.migration === "0007_ussd_response.sql").status, "missing");
  assert.strictEqual(r7.safeToProceed, false);

  const r4 = buildReconciliationReport(
    makeCompleteState({ dedupKeysCols: new Set(["trans_id"]) }),
    expectedOffers
  );
  assert.strictEqual(r4.migrations.find((m) => m.migration === "0004_dedup_keys.sql").status, "missing");
  assert.strictEqual(r4.safeToProceed, false);

  // Confirm all 11 migrations appear in report
  const full = buildReconciliationReport(makeCompleteState(), expectedOffers);
  assert.deepStrictEqual(
    full.migrations.map((m) => m.migration),
    [...ALL_MIGRATIONS]
  );
  console.log("PASS 5: Incomplete migration effects and 0006 mismatches fail closed");
}

function test6DryRunPerformsZeroWrites() {
  const state = makeCompleteState();
  const { queryD1, executedSql } = createMockReadOnlyExecutor(state);
  const report = runAudit(queryD1, expectedOffers);

  assert.strictEqual(report.mode, "read-only-audit");
  assert.strictEqual(report.writesPerformed, 0);
  assert.ok(executedSql.length > 0);
  for (const sql of executedSql) {
    assert.doesNotThrow(() => assertReadOnlySql(sql));
  }
  assert.strictEqual(report.rowCountMismatches.length, 0);
  assert.strictEqual(report.offerComparison.exactMatch, true);
  assert.strictEqual(report.safeToProceed, true);
  // Ensure mock actually queried dedup_transids count before and after
  const dedupCounts = executedSql.filter((s) => /SELECT COUNT\(\*\) AS cnt FROM dedup_transids;/i.test(s));
  assert.strictEqual(dedupCounts.length, 2, "dedup_transids must be counted before and after audit");
  console.log("PASS 6: Read-only audit executes zero writes and counts dedup_transids before/after");
}

function test7DeploymentWorkflowSafetyGateIntact() {
  const wfPath = path.join(__dirname, "..", ".github", "workflows", "cloudflare-worker.yml");
  const wf = fs.readFileSync(wfPath, "utf8");
  assert.ok(wf.includes("0008_reset_history_and_replace_offers\\.sql"));
  assert.ok(wf.includes("0009_clean_slate_and_exact_offers\\.sql"));
  assert.ok(wf.includes("0010_replace_exact_31_offers\\.sql"));
  assert.ok(wf.includes("ABORTED: Historical destructive migration(s) (0008/0009/0010)"));
  assert.ok(wf.includes("0001_init\\.sql"));
  assert.ok(wf.includes("0007_ussd_response\\.sql"));
  assert.ok(wf.includes("Refusing blind migration execution"));
  assert.ok(wf.includes("migrations-archive/$archived"));
  assert.ok(wf.includes("historicalCatalogueBlocking !== false"));
  assert.strictEqual(/wrangler@[^\n]*d1\s+migrations\s+apply/i.test(wf), false, "Workflow must not execute blind d1 migrations apply");
  assert.ok(wf.includes("node scripts/reconcile-d1-baseline.js --json"));
  assert.ok(wf.includes("exit 1"));
  console.log("PASS 7: Deployment workflow 0008/0009/0010 + 0001-0007 + archive safety gates and readiness check are intact");
}

function test8AdditivePlanInAuditReportIsReadOnly() {
  const state = makeCompleteState({
    offersIdxs: new Set(["idx_offers_active_price_window"]),
    ordersCols: new Set(["id", "status", "customer_phone", "created_at", "execution_line"])
  });
  const report = buildReconciliationReport(state, expectedOffers);
  assert.ok(report.additivePlan);
  assert.strictEqual(report.additivePlan.safeOnlyAdditive, true);
  assert.strictEqual(report.additivePlan.executesAgainstDb, false);
  const ids = report.additivePlan.statements.map((s) => s.id);
  assert.ok(ids.includes("column:orders.ussd_response"));
  assert.ok(ids.includes("index:idx_offers_price_window_lookup"));
  assert.ok(report.additivePlan.manualReviewItems.some((m) => m.includes("idx_offers_active_price_window")));
  console.log("PASS 8: Read-only audit includes strictly additive plan without executing SQL");
}

function test9ArchiveAndVerifiedLiveOffersNonBlocking() {
  // Verify active migrations/ contains ONLY 0011 and migrations-archive/ preserves 0001-0010.
  const activeDir = path.join(__dirname, "..", "migrations");
  const archiveDir = path.join(__dirname, "..", "migrations-archive");
  const activeSql = fs.readdirSync(activeDir).filter((f) => f.endsWith(".sql")).sort();
  assert.deepStrictEqual(activeSql, ["0011_d1_single_source_of_truth.sql"]);
  const archivedSql = fs.readdirSync(archiveDir).filter((f) => f.endsWith(".sql")).sort();
  assert.deepStrictEqual(archivedSql, ALL_MIGRATIONS.slice(0, 10));
  assert.ok(fs.existsSync(path.join(archiveDir, "README.md")));

  // Verify 31 authoritative live offers with different codes from archived 0010 do NOT block deployment.
  const verifiedLiveOffers = expectedOffers.map((o, idx) => ({
    id: idx + 1,
    ...o,
    code: `LIVE_VERIFIED_${idx + 1}`,
    sim_slot: 1
  }));
  const report = buildReconciliationReport(
    makeCompleteState({ liveOffers: verifiedLiveOffers }),
    expectedOffers
  );
  assert.strictEqual(report.historicalCatalogueBlocking, false);
  assert.strictEqual(report.offerComparison.exactMatch, false);
  assert.strictEqual(report.blockers.length, 0);
  assert.strictEqual(report.safeToProceed, true);
  console.log("PASS 9: Active/archived migrations separated and verified live offers never blocked by historical 0010 codes");
}

function test10WranglerJsonParsingAndQuietEnv() {
  const { spawnSync } = require("child_process");

  // 1. Quiet env overrides debug/file-logging without silencing Wrangler logger.log() JSON output.
  const quiet = buildQuietWranglerEnv({
    CLOUDFLARE_API_TOKEN: "tok",
    WRANGLER_LOG: "debug",
    WRANGLER_LOG_PATH: "/tmp/wrangler-logs",
    WRANGLER_SEND_METRICS: "true"
  });
  assert.strictEqual(quiet.WRANGLER_LOG, "log");
  assert.notStrictEqual(quiet.WRANGLER_LOG, "none");
  assert.strictEqual(quiet.WRANGLER_LOG_PATH, undefined);
  assert.strictEqual(quiet.WRANGLER_SEND_METRICS, "false");
  assert.strictEqual(quiet.NO_COLOR, "1");
  assert.strictEqual(quiet.CLOUDFLARE_API_TOKEN, "tok");

  // 1b. Simulated Wrangler 3.114.17 logger emitting --json via logger.log() (suppressed at "none").
  const simScript = [
    "const lvl = (process.env.WRANGLER_LOG || 'log').toLowerCase();",
    "const rank = { none: 0, error: 1, warn: 2, log: 3, info: 4, debug: 5 };",
    "if ((rank[lvl] ?? 3) >= rank.debug) console.log('🪵  Writing logs to \"/tmp/w.log\"');",
    "if ((rank[lvl] ?? 3) >= rank.log) console.log(JSON.stringify([{ results: [{ ok: 1 }], success: true }]));",
    "console.error('wrangler diagnostic notice');"
  ].join(" ");
  const childOk = spawnSync(process.execPath, ["-e", simScript], {
    encoding: "utf8",
    stdio: ["ignore", "pipe", "pipe"],
    env: quiet
  });
  assert.strictEqual(childOk.status, 0);
  assert.ok(childOk.stdout.includes('"results"'), "WRANGLER_LOG=log must allow JSON result to reach stdout");
  assert.ok(childOk.stderr.includes("wrangler diagnostic notice"), "stderr must be captured separately");
  assert.deepStrictEqual(
    parseWranglerJsonOutput(childOk.stdout, "sim-wrangler", childOk.stderr),
    [{ ok: 1 }]
  );

  // Confirm that WRANGLER_LOG=none in the same model suppresses stdout and fails closed with stderr diagnostic.
  const childSuppressed = spawnSync(process.execPath, ["-e", simScript], {
    encoding: "utf8",
    stdio: ["ignore", "pipe", "pipe"],
    env: { ...quiet, WRANGLER_LOG: "none" }
  });
  assert.strictEqual(childSuppressed.stdout.trim(), "");
  assert.throws(
    () => parseWranglerJsonOutput(childSuppressed.stdout, "sim-wrangler-none", childSuppressed.stderr),
    /Empty stdout.*wrangler diagnostic notice/
  );

  // 2. Clean JSON array & single-object envelopes.
  assert.deepStrictEqual(
    parseWranglerJsonOutput('[{"results":[{"cnt":31}],"success":true,"meta":{}}]'),
    [{ cnt: 31 }]
  );
  assert.deepStrictEqual(
    parseWranglerJsonOutput('{"results":[{"name":"offers"}],"success":true}'),
    [{ name: "offers" }]
  );

  // 3. Realistic Wrangler 3.114.17 stdout with `🪵  Writing logs...`, banner, ANSI, and trailing text.
  const noisyStdout = [
    "\u001b[33m⛅️ wrangler 3.114.17\u001b[0m",
    "-------------------",
    "🪵  Writing logs to \"/home/runner/work/_temp/wrangler-logs/wrangler-2027-01-01_18-09-00.log\"",
    "[INFO] Executing remote SQL on scanfordzion_db",
    "[",
    "  {",
    "    \"results\": [",
    "      { \"name\": \"offers\", \"note\": \"has [brackets] and {braces} and \\\"quotes\\\"\" }",
    "    ],",
    "    \"success\": true,",
    "    \"meta\": { \"changes\": 0 }",
    "  }",
    "]",
    "✨ Done."
  ].join("\n");
  assert.deepStrictEqual(parseWranglerJsonOutput(noisyStdout), [
    { name: "offers", note: 'has [brackets] and {braces} and "quotes"' }
  ]);

  // 4. Fail closed on empty / missing / malformed JSON.
  for (const bad of [
    "",
    "   \n  ",
    "🪵  Writing logs to \"/tmp/w.log\"\nNo JSON here",
    "🪵  Writing logs to \"/tmp/w.log\"\n[{\"results\":[",
    "{\"not_an_envelope\": true}",
    "[]",
    "null",
    "\"string\""
  ]) {
    assert.throws(() => parseWranglerJsonOutput(bad), /ABORTED/, `Must fail closed on: ${JSON.stringify(bad)}`);
  }

  // 5. Fail closed on ambiguous stdout (multiple JSON payloads or multi-statement array).
  assert.throws(
    () => parseWranglerJsonOutput('[{"results":[{"a":1}],"success":true}]\n[{"results":[{"b":2}],"success":true}]'),
    /Ambiguous/
  );
  assert.throws(
    () => parseWranglerJsonOutput('[{"results":[{"a":1}],"success":true},{"results":[{"b":2}],"success":true}]'),
    /Ambiguous/
  );

  // 6. Fail closed on query failure (`success: false` or `error` field).
  assert.throws(
    () => parseWranglerJsonOutput('🪵  Writing logs to "/tmp/w.log"\n[{"results":[],"success":false,"error":"no such table: foo"}]'),
    /query failed/i
  );
  assert.throws(
    () => parseWranglerJsonOutput('[{"results":[],"error":"SQLITE_ERROR"}]'),
    /query error/i
  );
  console.log("PASS 10: Wrangler log-banner JSON extraction succeeds and fails closed on invalid/ambiguous/failed output");
}

test1NeverRecords0008To0010OrAnyMigration();
test2NoDestructiveSqlAndWriteFlagsRejected();
test3OfferCatalogueExactFieldByFieldComparison();
test4BusinessRecordsPreservedIncludingDedupTransids();
test5IncompleteMigrationEffectsFailClosed();
test6DryRunPerformsZeroWrites();
test7DeploymentWorkflowSafetyGateIntact();
test8AdditivePlanInAuditReportIsReadOnly();
test9ArchiveAndVerifiedLiveOffersNonBlocking();
test10WranglerJsonParsingAndQuietEnv();
console.log("ALL 10 TEST SUITES PASSED");
