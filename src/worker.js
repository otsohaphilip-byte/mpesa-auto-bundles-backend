// Cloudflare Worker entrypoint for Scanford Zion Enterprise (Till 1731432, Shortcode 1260696)
// Uses pure Web-standard APIs (fetch, Request, Response, URL, crypto.subtle) + Cloudflare D1 binding `DB`.
// Zero Node.js fs/listen dependencies and zero hardcoded secrets.

import { BINGWA_OFFERS, DEFAULT_SETTINGS } from "./offers-data.js";

let _ephemeralSecretKey = null;

const TEXT_ENCODER = new TextEncoder();
const TEXT_DECODER = new TextDecoder();

function getEnvString(env, ...keys) {
  if (!env) return "";
  for (const key of keys) {
    const val = env[key];
    if (typeof val === "string" && val.trim()) return val.trim();
  }
  return "";
}

function getAllowedOrigin(env) {
  return getEnvString(env, "ALLOWED_ORIGIN");
}

function getEnterpriseName(env) {
  return getEnvString(env, "ENTERPRISE_NAME") || DEFAULT_SETTINGS.enterprise_name;
}

function getMpesaTill(env) {
  return getEnvString(env, "MPESA_TILL") || DEFAULT_SETTINGS.mpesa_till;
}

function getMpesaShortcode(env) {
  return getEnvString(env, "MPESA_SHORTCODE") || DEFAULT_SETTINGS.mpesa_shortcode;
}

const DARAJA_BASE_URL_PROD = "https://api.safaricom.co.ke";
const DARAJA_OAUTH_URL = "https://api.safaricom.co.ke/oauth/v1/generate?grant_type=client_credentials";
const SINGLE_SIM_SLOT = 1;
const SINGLE_SIM_SUB_ID = "sub-1";
const SINGLE_SIM_LABEL = "SIM 1 (0181678731)";

function getDarajaBaseUrl() {
  return DARAJA_BASE_URL_PROD;
}

function getDarajaOAuthUrl() {
  return DARAJA_OAUTH_URL;
}

function cleanErrorMessage(msg, fallback = "OAuth check failed") {
  const raw = String(msg || fallback);
  return raw
    .replace(/\[[^\]]*\]\([^)]*\)/g, DARAJA_OAUTH_URL)
    .replace(/Invalid URL:[^\n]*/gi, `OAuth failed against ${DARAJA_OAUTH_URL}`)
    .slice(0, 200);
}

function getDarajaConsumerKey(env) {
  return getEnvString(env, "CONSUMER_KEY", "DARAJA_CONSUMER_KEY");
}

function getDarajaConsumerSecret(env) {
  return getEnvString(env, "CONSUMER_SECRET", "DARAJA_CONSUMER_SECRET");
}

function getMpesaPasskey(env) {
  return getEnvString(env, "PASSKEY", "DARAJA_PASSKEY", "MPESA_PASSKEY");
}

function isDarajaConfigured(env) {
  return Boolean(getDarajaConsumerKey(env) && getDarajaConsumerSecret(env));
}

function getAdminPhone(env) {
  return getEnvString(env, "ADMIN_PHONE");
}

function getAdminPassword(env) {
  return env && typeof env.ADMIN_PASSWORD === "string" && env.ADMIN_PASSWORD.length > 0 ? env.ADMIN_PASSWORD : "";
}

function getDeviceSyncToken(env) {
  return getEnvString(env, "DEVICE_SYNC_TOKEN");
}

const SESSION_COOKIE_NAME = "sze_session";
const SESSION_TTL_SECONDS = 604800; // 7 days so background polls never expire active sessions prematurely

function parseCookies(request) {
  const raw = request.headers.get("Cookie") || "";
  const out = {};
  if (!raw) return out;
  for (const part of raw.split(";")) {
    const idx = part.indexOf("=");
    if (idx <= 0) continue;
    const key = part.slice(0, idx).trim();
    const val = part.slice(idx + 1).trim();
    if (key) {
      try {
        out[key] = decodeURIComponent(val);
      } catch {
        out[key] = val;
      }
    }
  }
  return out;
}

function buildSessionCookieHeader(request, token, maxAgeSeconds = SESSION_TTL_SECONDS) {
  let isHttps = false;
  try {
    isHttps = new URL(request.url).protocol === "https:";
  } catch {
    isHttps = false;
  }
  const parts = [
    `${SESSION_COOKIE_NAME}=${encodeURIComponent(token || "")}`,
    "Path=/",
    "HttpOnly",
    `Max-Age=${maxAgeSeconds}`
  ];
  if (isHttps) {
    parts.push("Secure", "SameSite=None", "Partitioned");
  } else {
    parts.push("SameSite=Lax");
  }
  return parts.join("; ");
}

function getCorsHeaders(request, env) {
  const origin = request.headers.get("Origin");
  const allowedOrigin = getAllowedOrigin(env);
  const headers = {
    "Vary": "Origin",
    "Access-Control-Allow-Methods": "GET, POST, PATCH, DELETE, OPTIONS",
    "Access-Control-Allow-Headers": "Content-Type, Authorization, X-Device-Id, X-Requested-With"
  };

  if (origin && allowedOrigin && origin === allowedOrigin) {
    headers["Access-Control-Allow-Origin"] = allowedOrigin;
    headers["Access-Control-Allow-Credentials"] = "true";
  }
  return headers;
}

function jsonResponse(request, env, payload, status = 200, extraHeaders = {}) {
  return new Response(JSON.stringify(payload), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store",
      ...getCorsHeaders(request, env),
      ...extraHeaders
    }
  });
}

function sendError(request, env, status, message) {
  return jsonResponse(request, env, { status: "ERROR", message }, status);
}

function base64UrlEncode(bytes) {
  let binary = "";
  const arr = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
  for (let i = 0; i < arr.length; i += 1) {
    binary += String.fromCharCode(arr[i]);
  }
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function base64UrlDecode(str) {
  const padded = str.replace(/-/g, "+").replace(/_/g, "/") + "===".slice((str.length + 3) % 4);
  const binary = atob(padded);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i += 1) {
    bytes[i] = binary.charCodeAt(i);
  }
  return bytes;
}

function timingSafeEqual(a, b) {
  const aBytes = TEXT_ENCODER.encode(String(a || ""));
  const bBytes = TEXT_ENCODER.encode(String(b || ""));
  const maxLen = Math.max(aBytes.length, bBytes.length);
  let diff = aBytes.length ^ bBytes.length;
  for (let i = 0; i < maxLen; i += 1) {
    diff |= (aBytes[i] || 0) ^ (bBytes[i] || 0);
  }
  return diff === 0;
}

function getSigningSecret(env) {
  // Always prefer configured Wrangler secret; generate ephemeral fallback lazily inside request scope.
  const configured = getEnvString(env, "JWT_SECRET");
  if (configured) return configured;
  if (!_ephemeralSecretKey) {
    const bytes = new Uint8Array(32);
    crypto.getRandomValues(bytes);
    _ephemeralSecretKey = btoa(String.fromCharCode(...bytes));
  }
  return _ephemeralSecretKey;
}

async function importHmacKey(secret) {
  return crypto.subtle.importKey(
    "raw",
    TEXT_ENCODER.encode(secret),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign", "verify"]
  );
}

async function signJwt(payload, env, ttlSeconds = SESSION_TTL_SECONDS) {
  const now = Math.floor(Date.now() / 1000);
  const header = base64UrlEncode(TEXT_ENCODER.encode(JSON.stringify({ alg: "HS256", typ: "JWT" })));
  const body = base64UrlEncode(
    TEXT_ENCODER.encode(JSON.stringify({ ...payload, iat: now, exp: now + ttlSeconds }))
  );
  const key = await importHmacKey(getSigningSecret(env));
  const sig = await crypto.subtle.sign("HMAC", key, TEXT_ENCODER.encode(`${header}.${body}`));
  return `${header}.${body}.${base64UrlEncode(sig)}`;
}

async function verifyJwt(token, env) {
  const parts = String(token || "").split(".");
  if (parts.length !== 3) return null;
  const [header, body, sig] = parts;
  const key = await importHmacKey(getSigningSecret(env));
  const valid = await crypto.subtle.verify(
    "HMAC",
    key,
    base64UrlDecode(sig),
    TEXT_ENCODER.encode(`${header}.${body}`)
  );
  if (!valid) return null;
  const claims = JSON.parse(TEXT_DECODER.decode(base64UrlDecode(body)));
  const now = Math.floor(Date.now() / 1000);
  if (claims.exp && claims.exp < now) return null;
  return claims;
}

async function hashPassword(password) {
  const salt = new Uint8Array(16);
  crypto.getRandomValues(salt);
  const keyMaterial = await crypto.subtle.importKey(
    "raw",
    TEXT_ENCODER.encode(String(password)),
    { name: "PBKDF2" },
    false,
    ["deriveBits"]
  );
  const derived = await crypto.subtle.deriveBits(
    { name: "PBKDF2", salt, iterations: 100000, hash: "SHA-256" },
    keyMaterial,
    256
  );
  return `pbkdf2$${base64UrlEncode(salt)}$${base64UrlEncode(derived)}`;
}

async function verifyPassword(password, storedHash) {
  const parts = String(storedHash || "").split("$");
  if (parts.length !== 3 || parts[0] !== "pbkdf2") return false;
  const salt = base64UrlDecode(parts[1]);
  const expected = parts[2];
  const keyMaterial = await crypto.subtle.importKey(
    "raw",
    TEXT_ENCODER.encode(String(password)),
    { name: "PBKDF2" },
    false,
    ["deriveBits"]
  );
  const derived = await crypto.subtle.deriveBits(
    { name: "PBKDF2", salt, iterations: 100000, hash: "SHA-256" },
    keyMaterial,
    256
  );
  return timingSafeEqual(base64UrlEncode(derived), expected);
}

function normalizePhone(phone) {
  let digits = String(phone || "").replace(/\D/g, "");
  if (digits.startsWith("0")) {
    digits = digits.slice(1);
  } else if (digits.startsWith("254")) {
    digits = digits.slice(3);
  }
  if (!/^[17]\d{8}$/.test(digits)) {
    throw new Error("Enter a valid Kenyan mobile number.");
  }
  return "254" + digits;
}

function formatLocalPhone(msisdn) {
  const digits = String(msisdn || "").replace(/\D/g, "");
  if (digits.startsWith("254") && digits.length === 12) {
    return "0" + digits.slice(3);
  }
  return digits;
}

function getEatDateKey(dateInput = new Date()) {
  const dt = dateInput instanceof Date ? dateInput : new Date(dateInput);
  if (Number.isNaN(dt.getTime())) return "";
  const eatMs = dt.getTime() + 3 * 3600000;
  return new Date(eatMs).toISOString().slice(0, 10);
}

function getCurrentEatWeekMonSun() {
  // Africa/Nairobi is UTC+3 (no DST). Return exact Mon..Sun of current EAT week.
  const eatNow = new Date(Date.now() + 3 * 3600000);
  const dow = eatNow.getUTCDay(); // 0=Sun, 1=Mon, ..., 6=Sat
  const offsetFromMon = (dow + 6) % 7;
  const monMs = eatNow.getTime() - offsetFromMon * 86400000;
  const labels = ["Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"];
  return labels.map((label, idx) => {
    const dayKey = new Date(monMs + idx * 86400000).toISOString().slice(0, 10);
    return { day: dayKey, label, orders: 0, fulfilled: 0, revenue_kes: 0, profit_kes: 0 };
  });
}

function getCurrentEatWindow() {
  // Africa/Nairobi is UTC+3 (no DST).
  const eatHour = (new Date().getUTCHours() + 3) % 24;
  return eatHour >= 19 && eatHour < 23 ? "7pm-11pm" : "12am-7pm";
}

function normalizeUssdTemplate(template) {
  return String(template || "*180*1*1*BF#").trim().replaceAll("{PHONE}", "BF");
}

function expandUssd(template, msisdn) {
  const local = formatLocalPhone(msisdn);
  return String(template || "*180*1*1*BF#")
    .replaceAll("{PHONE}", local)
    .replace(/\bBF\b/g, local);
}

function validateOfferInput(raw, fallbackIndex = 1) {
  const name = String(raw?.name || "").trim();
  const category = String(raw?.category || "").trim().toLowerCase();
  const price = Number(raw?.price);
  const agentKes = Number(raw?.agent_kes ?? 0);
  const timeWindow = String(raw?.time_window || "all_day").trim();
  const simSlot = SINGLE_SIM_SLOT;
  const validity = String(raw?.validity || "24 Hours").trim().slice(0, 80);
  const ussdCode = normalizeUssdTemplate(raw?.ussd_code || "*180*1*1*BF#");
  const active = raw?.active === undefined ? true : Boolean(raw.active);
  const code = String(raw?.code || `BF_${category.toUpperCase()}_${price}_${fallbackIndex}`)
    .trim()
    .toUpperCase()
    .replace(/[^A-Z0-9_]/g, "_")
    .slice(0, 64);

  if (!name || name.length > 120) throw new Error(`Row ${fallbackIndex}: offer name is required.`);
  if (!["data", "tunukiwa", "sms", "minutes"].includes(category)) {
    throw new Error(`Row ${fallbackIndex}: category must be data, tunukiwa, sms, or minutes.`);
  }
  if (!Number.isFinite(price) || price <= 0 || price > 1000000) {
    throw new Error(`Row ${fallbackIndex}: price must be a positive number.`);
  }
  if (!Number.isFinite(agentKes) || agentKes < 0 || agentKes > 1000000) {
    throw new Error(`Row ${fallbackIndex}: agent_kes must be zero or positive.`);
  }
  if (!["12am-7pm", "7pm-11pm", "all_day"].includes(timeWindow)) {
    throw new Error(`Row ${fallbackIndex}: time_window must be 12am-7pm, 7pm-11pm, or all_day.`);
  }
  if (!/^[*0-9#]+$/.test(ussdCode.replaceAll("BF", ""))) {
    throw new Error(`Row ${fallbackIndex}: ussd_code contains unsupported characters.`);
  }

  return {
    code,
    name,
    category,
    price,
    agent_kes: agentKes,
    ussd_code: ussdCode,
    time_window: timeWindow,
    sim_slot: simSlot,
    validity,
    active
  };
}

async function readJson(request) {
  const text = await request.text();
  if (!text) return {};
  if (text.length > 120000) {
    throw new Error("Payload exceeds 120KB limit.");
  }
  return JSON.parse(text);
}

function isSafeCookieOrigin(request, env) {
  const method = request.method;
  if (method === "GET" || method === "HEAD" || method === "OPTIONS") return true;
  if (request.headers.get("X-Requested-With") === "ScanfordZion") return true;
  const origin = request.headers.get("Origin") || "";
  if (!origin) return false;
  try {
    const reqOrigin = new URL(request.url).origin;
    if (origin === reqOrigin) return true;
  } catch {
    // ignore
  }
  const allowed = getAllowedOrigin(env);
  return Boolean(allowed && origin === allowed);
}

async function authenticateRequest(request, env) {
  const auth = request.headers.get("Authorization") || "";
  if (auth.startsWith("Bearer ")) {
    const token = auth.slice(7).trim();
    if (!token) return null;
    const deviceSyncToken = getDeviceSyncToken(env);
    if (deviceSyncToken && timingSafeEqual(token, deviceSyncToken)) {
      return { role: "device", deviceId: request.headers.get("X-Device-Id") || "redmi-14c" };
    }
    return verifyJwt(token, env);
  }

  const cookies = parseCookies(request);
  const cookieToken = cookies[SESSION_COOKIE_NAME];
  if (!cookieToken) return null;
  if (!isSafeCookieOrigin(request, env)) return null;
  return verifyJwt(cookieToken, env);
}

function hasD1(env) {
  return Boolean(env && env.DB && typeof env.DB.prepare === "function");
}

let _schemaEnsured = false;
let _darajaCache = { checkedAt: 0, baseUrl: "", ok: false, status: "unconfigured", message: "Not checked yet" };

async function checkD1Live(env) {
  if (!hasD1(env)) {
    return {
      ok: false,
      d1: false,
      binding: "DB",
      error: "D1 binding 'DB' is missing from Worker env. Check wrangler.toml [[d1_databases]] binding = \"DB\"."
    };
  }
  try {
    const row = await env.DB.prepare("SELECT 1 AS ok").first();
    if (row && Number(row.ok) === 1) {
      return { ok: true, d1: true, binding: "DB", error: null };
    }
    return { ok: false, d1: false, binding: "DB", error: "D1 SELECT 1 returned unexpected result." };
  } catch (err) {
    return {
      ok: false,
      d1: false,
      binding: "DB",
      error: String(err && err.message ? err.message : err).slice(0, 300)
    };
  }
}

/**
 * Ensures required tables exist using CREATE TABLE IF NOT EXISTS ONLY.
 * NEVER drops, deletes, resets, or re-seeds existing offers in D1.
 */
async function ensureD1Schema(env) {
  if (_schemaEnsured || !hasD1(env)) return;
  const statements = [
    `CREATE TABLE IF NOT EXISTS admin_settings (
      key TEXT PRIMARY KEY,
      value TEXT NOT NULL,
      updated_at TEXT NOT NULL DEFAULT (datetime('now'))
    )`,
    `CREATE TABLE IF NOT EXISTS offers (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      code TEXT NOT NULL UNIQUE,
      name TEXT NOT NULL,
      category TEXT NOT NULL CHECK (category IN ('data', 'tunukiwa', 'sms', 'minutes')),
      price REAL NOT NULL CHECK (price > 0),
      agent_kes REAL NOT NULL CHECK (agent_kes >= 0),
      ussd_code TEXT NOT NULL,
      time_window TEXT NOT NULL DEFAULT 'all_day' CHECK (time_window IN ('12am-7pm', '7pm-11pm', 'all_day')),
      sim_slot INTEGER NOT NULL DEFAULT 1 CHECK (sim_slot IN (1, 2)),
      validity TEXT NOT NULL,
      active INTEGER NOT NULL DEFAULT 1,
      approval_status TEXT NOT NULL DEFAULT 'approved',
      reseller_id INTEGER,
      retry_limit INTEGER NOT NULL DEFAULT 2,
      created_at TEXT NOT NULL DEFAULT (datetime('now')),
      updated_at TEXT NOT NULL DEFAULT (datetime('now'))
    )`,
    `CREATE TABLE IF NOT EXISTS orders (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      order_reference TEXT NOT NULL UNIQUE,
      trans_id TEXT UNIQUE,
      offer_id INTEGER,
      offer_name TEXT NOT NULL,
      category TEXT NOT NULL DEFAULT 'data',
      customer_phone TEXT NOT NULL,
      customer_name TEXT,
      amount REAL NOT NULL CHECK (amount > 0),
      agent_kes REAL NOT NULL DEFAULT 0,
      sim_slot INTEGER NOT NULL DEFAULT 1 CHECK (sim_slot IN (1, 2)),
      ussd_code TEXT,
      status TEXT NOT NULL DEFAULT 'queued',
      channel TEXT NOT NULL DEFAULT 'ussd_single_shot',
      sync_state TEXT NOT NULL DEFAULT 'synced',
      retry_count INTEGER NOT NULL DEFAULT 0,
      last_error TEXT,
      source_device TEXT,
      execution_line TEXT,
      created_at TEXT NOT NULL DEFAULT (datetime('now')),
      updated_at TEXT NOT NULL DEFAULT (datetime('now'))
    )`,
    `CREATE TABLE IF NOT EXISTS dedup_transids (
      trans_id TEXT PRIMARY KEY,
      source TEXT NOT NULL DEFAULT 'unknown',
      created_at TEXT NOT NULL DEFAULT (datetime('now'))
    )`,
    `CREATE TABLE IF NOT EXISTS c2b_confirmations (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      trans_id TEXT NOT NULL UNIQUE,
      transaction_type TEXT,
      trans_time TEXT,
      amount REAL NOT NULL,
      business_short_code TEXT,
      bill_ref_number TEXT,
      msisdn TEXT NOT NULL,
      first_name TEXT,
      middle_name TEXT,
      last_name TEXT,
      raw_payload TEXT NOT NULL,
      received_at TEXT NOT NULL DEFAULT (datetime('now'))
    )`,
    `CREATE TABLE IF NOT EXISTS sync_logs (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      trans_id TEXT,
      device_id TEXT NOT NULL,
      direction TEXT NOT NULL,
      sync_state TEXT NOT NULL,
      execution_line TEXT,
      message TEXT,
      created_at TEXT NOT NULL DEFAULT (datetime('now'))
    )`,
    `CREATE TABLE IF NOT EXISTS resellers (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      name TEXT NOT NULL,
      phone TEXT NOT NULL UNIQUE,
      status TEXT NOT NULL DEFAULT 'pending',
      created_at TEXT NOT NULL DEFAULT (datetime('now'))
    )`,
    `CREATE TABLE IF NOT EXISTS reseller_credentials (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      reseller_id INTEGER NOT NULL UNIQUE,
      password_hash TEXT NOT NULL,
      created_at TEXT NOT NULL DEFAULT (datetime('now'))
    )`
  ];
  for (const sql of statements) {
    await env.DB.prepare(sql).run();
  }
  // Safe additive column checks for pre-existing tables (ignored if already present)
  const alters = [
    "ALTER TABLE orders ADD COLUMN execution_line TEXT",
    "ALTER TABLE sync_logs ADD COLUMN execution_line TEXT",
    "ALTER TABLE offers ADD COLUMN retry_limit INTEGER NOT NULL DEFAULT 2"
  ];
  for (const sql of alters) {
    try {
      await env.DB.prepare(sql).run();
    } catch {
      // column already exists
    }
  }
  // Enforce single-SIM lock (SIM 1, sub-1, 0181678731) without deleting or resetting any offers/orders
  try {
    await env.DB.batch([
      env.DB.prepare("INSERT INTO admin_settings (key, value) VALUES ('active_sim_data', '1') ON CONFLICT(key) DO UPDATE SET value = '1'"),
      env.DB.prepare("INSERT INTO admin_settings (key, value) VALUES ('active_sim_tunukiwa', '1') ON CONFLICT(key) DO UPDATE SET value = '1'"),
      env.DB.prepare("INSERT INTO admin_settings (key, value) VALUES ('ussd_execution_line_sim', '1') ON CONFLICT(key) DO UPDATE SET value = '1'"),
      env.DB.prepare("INSERT INTO admin_settings (key, value) VALUES ('ussd_execution_line_sub_id', 'sub-1') ON CONFLICT(key) DO UPDATE SET value = 'sub-1'"),
      env.DB.prepare("INSERT INTO admin_settings (key, value) VALUES ('ussd_execution_line_label', 'SIM 1 (0181678731)') ON CONFLICT(key) DO UPDATE SET value = 'SIM 1 (0181678731)'"),
      env.DB.prepare("UPDATE offers SET sim_slot = 1 WHERE sim_slot != 1")
    ]);
  } catch {
    // Non-fatal if table state is read-only
  }
  await seedOffersIfEmpty(env);
  _schemaEnsured = true;
}

/**
 * Safe non-destructive seed: ONLY inserts the 31 canonical Bingwa Sokoni offers
 * when the `offers` table is completely empty (COUNT(*) === 0).
 * Never deletes, resets, or overwrites existing offers in D1.
 */
async function seedOffersIfEmpty(env) {
  if (!hasD1(env)) return 0;
  const oc = await env.DB.prepare("SELECT COUNT(*) AS cnt FROM offers").first();
  const existingCount = Number(oc?.cnt ?? 0);
  if (existingCount > 0) return existingCount;

  const statements = BINGWA_OFFERS.map((item) =>
    env.DB.prepare(
      `INSERT OR IGNORE INTO offers (code, name, category, price, agent_kes, ussd_code, time_window, sim_slot, validity, active, approval_status)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'approved')`
    ).bind(
      item.code,
      item.name,
      item.category,
      item.price,
      item.agent_kes,
      normalizeUssdTemplate(item.ussd_code),
      item.time_window,
      SINGLE_SIM_SLOT,
      item.validity,
      item.active ? 1 : 0
    )
  );
  await env.DB.batch(statements);
  const after = await env.DB.prepare("SELECT COUNT(*) AS cnt FROM offers").first();
  return Number(after?.cnt ?? 0);
}

function csvEscapeCell(value) {
  const str = String(value ?? "");
  if (/[",\r\n]/.test(str)) {
    return `"${str.replaceAll('"', '""')}"`;
  }
  return str;
}

function parseCsvRows(csvText) {
  const rows = [];
  let row = [];
  let cell = "";
  let inQuotes = false;
  const text = String(csvText || "");
  for (let i = 0; i < text.length; i += 1) {
    const ch = text[i];
    if (inQuotes) {
      if (ch === '"') {
        if (text[i + 1] === '"') {
          cell += '"';
          i += 1;
        } else {
          inQuotes = false;
        }
      } else {
        cell += ch;
      }
    } else if (ch === '"') {
      inQuotes = true;
    } else if (ch === ",") {
      row.push(cell.trim());
      cell = "";
    } else if (ch === "\n" || ch === "\r") {
      if (ch === "\r" && text[i + 1] === "\n") i += 1;
      row.push(cell.trim());
      if (row.some((c) => c !== "")) rows.push(row);
      row = [];
      cell = "";
    } else {
      cell += ch;
    }
  }
  row.push(cell.trim());
  if (row.some((c) => c !== "")) rows.push(row);
  if (rows.length < 2) return [];

  const headers = rows[0].map((h) => h.toLowerCase().trim());
  return rows.slice(1).map((cols) => {
    const obj = {};
    headers.forEach((h, idx) => {
      if (h) obj[h] = cols[idx] ?? "";
    });
    if (obj.active !== undefined && obj.active !== "") {
      const norm = String(obj.active).toLowerCase();
      obj.active = norm === "1" || norm === "true" || norm === "yes";
    }
    if (obj.price !== undefined && obj.price !== "") obj.price = Number(obj.price);
    if (obj.agent_kes !== undefined && obj.agent_kes !== "") obj.agent_kes = Number(obj.agent_kes);
    if (obj.sim_slot !== undefined && obj.sim_slot !== "") obj.sim_slot = Number(obj.sim_slot);
    if (obj.retry_limit !== undefined && obj.retry_limit !== "") obj.retry_limit = Number(obj.retry_limit);
    return obj;
  });
}

async function claimTransId(env, transId, source) {
  const tid = String(transId || "").trim().toUpperCase();
  if (!tid) return false;
  const res = await env.DB.prepare(
    "INSERT OR IGNORE INTO dedup_transids (trans_id, source) VALUES (?, ?)"
  )
    .bind(tid, String(source || "unknown").slice(0, 40))
    .run();
  return Boolean(res.meta?.changes);
}

async function getSetting(env, key) {
  if (!hasD1(env)) return null;
  const row = await env.DB.prepare("SELECT value FROM admin_settings WHERE key = ? LIMIT 1").bind(key).first();
  return row ? row.value : null;
}

async function setSetting(env, key, value) {
  await env.DB.prepare(
    "INSERT INTO admin_settings (key, value, updated_at) VALUES (?, ?, datetime('now')) ON CONFLICT(key) DO UPDATE SET value = excluded.value, updated_at = datetime('now')"
  )
    .bind(key, String(value))
    .run();
}

function formatExecutionLine(settings, _overrideSim = null) {
  const subId = String(settings?.ussd_execution_line_sub_id || SINGLE_SIM_SUB_ID).trim() || SINGLE_SIM_SUB_ID;
  const label = String(settings?.ussd_execution_line_label || SINGLE_SIM_LABEL).trim() || SINGLE_SIM_LABEL;
  return `SIM ${SINGLE_SIM_SLOT} · ${subId} · ${label}`.slice(0, 120);
}

async function loadSettingsMap(env) {
  const out = {
    ...DEFAULT_SETTINGS,
    enterprise_name: getEnterpriseName(env),
    mpesa_till: getMpesaTill(env),
    mpesa_shortcode: getMpesaShortcode(env),
    active_sim_data: SINGLE_SIM_SLOT,
    active_sim_tunukiwa: SINGLE_SIM_SLOT,
    ussd_execution_line_sim: SINGLE_SIM_SLOT,
    ussd_execution_line_sub_id: SINGLE_SIM_SUB_ID,
    ussd_execution_line_label: SINGLE_SIM_LABEL
  };
  if (!hasD1(env)) return out;
  const { results } = await env.DB.prepare("SELECT key, value FROM admin_settings").all();
  for (const row of results || []) {
    if (row.key === "admin_password_hash" || row.key === "admin_phone_override") continue;
    if (["master_enabled", "accessibility_fallback_enabled", "aggregator_route_b_enabled", "sms_auto_parse_enabled"].includes(row.key)) {
      out[row.key] = row.value === "true";
    } else if (["wake_lock_seconds", "max_retries"].includes(row.key)) {
      out[row.key] = Number(row.value);
    } else if (row.key === "airtime_balance_kes") {
      const parsedBal = Number(row.value);
      out.airtime_balance_kes = Number.isFinite(parsedBal) && parsedBal >= 0 ? parsedBal : null;
    } else if (!["active_sim_data", "active_sim_tunukiwa", "ussd_execution_line_sim", "ussd_execution_line_sub_id"].includes(row.key)) {
      out[row.key] = row.value;
    }
  }
  if (out.airtime_balance_kes === undefined) out.airtime_balance_kes = null;
  if (out.airtime_last_checked_at === undefined) out.airtime_last_checked_at = null;
  out.active_sim_data = SINGLE_SIM_SLOT;
  out.active_sim_tunukiwa = SINGLE_SIM_SLOT;
  out.ussd_execution_line_sim = SINGLE_SIM_SLOT;
  out.ussd_execution_line_sub_id = SINGLE_SIM_SUB_ID;
  out.ussd_execution_line_label = SINGLE_SIM_LABEL;
  return out;
}

async function logSyncEvent(env, { transId = null, deviceId = "cloud-worker", direction, syncState, message, executionLine = null }) {
  if (!hasD1(env)) return;
  try {
    await env.DB.prepare(
      "INSERT INTO sync_logs (trans_id, device_id, direction, sync_state, message, execution_line) VALUES (?, ?, ?, ?, ?, ?)"
    )
      .bind(transId, deviceId, direction, syncState, String(message || "").slice(0, 400), executionLine)
      .run();
  } catch {
    await env.DB.prepare(
      "INSERT INTO sync_logs (trans_id, device_id, direction, sync_state, message) VALUES (?, ?, ?, ?, ?)"
    )
      .bind(transId, deviceId, direction, syncState, String(message || "").slice(0, 400))
      .run();
  }
}

async function getDarajaAccessToken(env) {
  const key = getDarajaConsumerKey(env);
  const secret = getDarajaConsumerSecret(env);
  if (!key || !secret) {
    throw new Error("Daraja credentials are not configured in Worker secrets.");
  }
  const credentials = btoa(`${key}:${secret}`);
  const response = await fetch(DARAJA_OAUTH_URL, {
    method: "GET",
    headers: { Authorization: `Basic ${credentials}` }
  });
  const data = await response.json().catch(() => ({}));
  if (!response.ok || !data.access_token) {
    const errMsg = cleanErrorMessage(data.errorMessage || data.error || `Daraja OAuth HTTP ${response.status}`);
    throw new Error(`Unable to obtain Daraja access token: ${errMsg}`);
  }
  return data.access_token;
}

async function checkDarajaLive(env, forceRefresh = false) {
  const baseUrl = getDarajaBaseUrl(env);
  const oauthUrl = getDarajaOAuthUrl(env);
  if (!isDarajaConfigured(env)) {
    return {
      configured: false,
      baseUrl,
      oauthUrl,
      ok: false,
      status: "unconfigured",
      message: "CONSUMER_KEY / CONSUMER_SECRET not set in Worker secrets"
    };
  }
  const now = Date.now();
  if (
    !forceRefresh &&
    _darajaCache.checkedAt &&
    _darajaCache.baseUrl === baseUrl &&
    now - _darajaCache.checkedAt < 5 * 60 * 1000
  ) {
    return {
      configured: true,
      baseUrl,
      oauthUrl,
      ok: _darajaCache.ok,
      status: _darajaCache.status,
      message: _darajaCache.message
    };
  }
  try {
    await getDarajaAccessToken(env);
    _darajaCache = { checkedAt: now, baseUrl, ok: true, status: "connected", message: "OAuth Active" };
  } catch (err) {
    _darajaCache = {
      checkedAt: now,
      baseUrl,
      ok: false,
      status: "error",
      message: cleanErrorMessage(err && err.message ? err.message : "OAuth check failed")
    };
  }
  return {
    configured: true,
    baseUrl,
    oauthUrl,
    ok: _darajaCache.ok,
    status: _darajaCache.status,
    message: _darajaCache.message
  };
}

async function matchOfferByAmount(env, amount) {
  const activeWindow = getCurrentEatWindow();
  const row = await env.DB.prepare(
    `SELECT * FROM offers
     WHERE active = 1 AND approval_status = 'approved' AND ABS(price - ?) < 0.01
       AND (time_window = ? OR time_window = 'all_day')
     ORDER BY CASE WHEN time_window = ? THEN 0 ELSE 1 END
     LIMIT 1`
  )
    .bind(Number(amount), activeWindow, activeWindow)
    .first();
  if (row) return row;
  // Fallback ignoring window if exact unique amount matches an active offer
  return env.DB.prepare(
    "SELECT * FROM offers WHERE active = 1 AND approval_status = 'approved' AND ABS(price - ?) < 0.01 LIMIT 1"
  )
    .bind(Number(amount))
    .first();
}

async function handleApi(request, env, url) {
  const path = url.pathname;
  const method = request.method;

  if (method === "OPTIONS") {
    return new Response(null, { status: 204, headers: getCorsHeaders(request, env) });
  }

  // Live D1 health & status (always executes SELECT 1 against env.DB)
  if ((path === "/health" || path === "/api/status" || path === "/api/health") && method === "GET") {
    const dbCheck = await checkD1Live(env);
    let schemaError = null;
    let masterEnabled = true;
    let offerCount = null;
    let airtimeBalanceKes = null;
    let airtimeLastCheckedAt = null;
    if (dbCheck.d1) {
      try {
        await ensureD1Schema(env);
        const val = await getSetting(env, "master_enabled");
        if (val !== null) masterEnabled = val === "true";
        const balRaw = await getSetting(env, "airtime_balance_kes");
        if (balRaw !== null) {
          const parsedBal = Number(balRaw);
          if (Number.isFinite(parsedBal) && parsedBal >= 0) airtimeBalanceKes = parsedBal;
        }
        airtimeLastCheckedAt = await getSetting(env, "airtime_last_checked_at");
        const oc = await env.DB.prepare("SELECT COUNT(*) AS cnt FROM offers").first();
        offerCount = Number(oc?.cnt ?? 0);
      } catch (err) {
        schemaError = String(err && err.message ? err.message : err).slice(0, 300);
      }
    }
    const daraja = await checkDarajaLive(env, url.searchParams.get("refresh") === "1");
    const ok = dbCheck.d1 && !schemaError;
    return jsonResponse(request, env, {
      ok,
      status: ok ? "OK" : "ERROR",
      d1: dbCheck.d1,
      d1_bound: dbCheck.d1,
      d1_connected: ok,
      binding: "DB",
      database: "scanfordzion_db",
      ...(dbCheck.error || schemaError ? { error: dbCheck.error || schemaError } : {}),
      enterprise: getEnterpriseName(env),
      till: getMpesaTill(env),
      shortcode: getMpesaShortcode(env),
      dialing_line: "0181678731",
      offer_count: offerCount,
      master_enabled: masterEnabled,
      airtime_balance_kes: airtimeBalanceKes,
      airtime_last_checked_at: airtimeLastCheckedAt,
      active_window: getCurrentEatWindow(),
      daraja_configured: daraja.configured,
      daraja_base_url: daraja.baseUrl,
      daraja_ok: daraja.ok,
      daraja_status: daraja.status,
      daraja_message: daraja.message,
      passkey_configured: Boolean(getMpesaPasskey(env)),
      jwt_configured: Boolean(getEnvString(env, "JWT_SECRET"))
    });
  }

  // Ensure D1 schema exists once D1 is bound (CREATE TABLE IF NOT EXISTS only; never touches existing offers).
  if (hasD1(env)) {
    try {
      await ensureD1Schema(env);
    } catch {
      // Specific route handlers surface the concrete SQL error.
    }
  }

  // Bootstrap status (allows preview first-run claim when ADMIN_PASSWORD secret is unset)
  if (path === "/api/admin/bootstrap-status" && method === "GET") {
    const envConfigured = Boolean(getAdminPhone(env) && getAdminPassword(env));
    let claimed = false;
    if (hasD1(env)) {
      try {
        claimed = Boolean(await getSetting(env, "admin_password_hash"));
      } catch {
        // schema may not be migrated yet
      }
    }
    return jsonResponse(request, env, {
      status: "OK",
      env_configured: envConfigured,
      needs_bootstrap: !envConfigured && !claimed && hasD1(env),
      d1_bound: hasD1(env),
      enterprise: getEnterpriseName(env),
      till: getMpesaTill(env),
      shortcode: getMpesaShortcode(env)
    });
  }

  if (path === "/api/admin/bootstrap" && method === "POST") {
    if (!hasD1(env)) {
      return sendError(request, env, 503, "D1 database binding DB is required for initial admin setup.");
    }
    if (getAdminPhone(env) && getAdminPassword(env)) {
      return sendError(request, env, 403, "Admin credentials are already configured via environment secrets.");
    }
    const existingHash = await getSetting(env, "admin_password_hash");
    if (existingHash) {
      return sendError(request, env, 409, "Admin account has already been claimed.");
    }
    const body = await readJson(request);
    if (!body.phone || !body.password || String(body.password).length < 8) {
      return sendError(request, env, 400, "Enter a valid Kenyan phone number and a password of at least 8 characters.");
    }
    let normalizedPhone;
    try {
      normalizedPhone = normalizePhone(body.phone);
    } catch (err) {
      return sendError(request, env, 400, err.message);
    }
    const hash = await hashPassword(body.password);
    // Atomic insert-if-absent prevents race conditions on first claim.
    const insertPhone = await env.DB.prepare(
      "INSERT OR IGNORE INTO admin_settings (key, value) VALUES ('admin_phone_override', ?)"
    )
      .bind(normalizedPhone)
      .run();
    const insertHash = await env.DB.prepare(
      "INSERT OR IGNORE INTO admin_settings (key, value) VALUES ('admin_password_hash', ?)"
    )
      .bind(hash)
      .run();
    if (!insertHash.meta?.changes || !insertPhone.meta?.changes) {
      return sendError(request, env, 409, "Admin account has already been claimed.");
    }
    const token = await signJwt({ role: "admin", phone: normalizedPhone }, env);
    return jsonResponse(
      request,
      env,
      { status: "OK", role: "admin", phone: normalizedPhone, token },
      201,
      { "Set-Cookie": buildSessionCookieHeader(request, token) }
    );
  }

  // Admin Login
  if (path === "/api/admin/login" && method === "POST") {
    const body = await readJson(request);
    const rawPhone = String(body.phone || "").trim();
    const password = String(body.password || "");
    if (!rawPhone || !password) {
      return sendError(request, env, 400, "Phone number and password are required.");
    }

    let authorized = false;
    let resolvedPhone = rawPhone;

    // Configured env secrets ALWAYS override any claimed fallback hash.
    const adminPhone = getAdminPhone(env);
    const adminPassword = getAdminPassword(env);
    if (adminPhone && adminPassword) {
      const phoneMatches =
        timingSafeEqual(rawPhone, adminPhone) ||
        (() => {
          try {
            return timingSafeEqual(normalizePhone(rawPhone), normalizePhone(adminPhone));
          } catch {
            return false;
          }
        })();
      if (phoneMatches && timingSafeEqual(password, adminPassword)) {
        authorized = true;
        resolvedPhone = adminPhone;
      }
    } else if (hasD1(env)) {
      const claimedPhone = await getSetting(env, "admin_phone_override");
      const claimedHash = await getSetting(env, "admin_password_hash");
      if (claimedPhone && claimedHash) {
        let normalized = rawPhone;
        try {
          normalized = normalizePhone(rawPhone);
        } catch {
          // keep raw for failed comparison
        }
        if (timingSafeEqual(normalized, claimedPhone) && (await verifyPassword(password, claimedHash))) {
          authorized = true;
          resolvedPhone = claimedPhone;
        }
      }
    }

    if (!authorized) {
      return sendError(request, env, 401, "Invalid administrator credentials.");
    }

    const token = await signJwt({ role: "admin", phone: resolvedPhone }, env);
    return jsonResponse(
      request,
      env,
      { status: "OK", token, role: "admin", phone: resolvedPhone },
      200,
      { "Set-Cookie": buildSessionCookieHeader(request, token) }
    );
  }

  if (path === "/api/admin/logout" && method === "POST") {
    return jsonResponse(
      request,
      env,
      { status: "OK", logged_out: true },
      200,
      { "Set-Cookie": buildSessionCookieHeader(request, "", 0) }
    );
  }

  // Public Daraja C2B Validation & Confirmation
  if (path === "/api/mpesa/validation" && method === "POST") {
    try {
      const payload = await readJson(request);
      const amount = Number(payload.TransAmount || 0);
      if (amount <= 0) {
        return jsonResponse(request, env, { ResultCode: "C2B00013", ResultDesc: "Invalid Amount" });
      }
      return jsonResponse(request, env, { ResultCode: 0, ResultDesc: "Accepted" });
    } catch {
      return jsonResponse(request, env, { ResultCode: 1, ResultDesc: "Validation processing failed" }, 400);
    }
  }

  if (path === "/api/mpesa/confirmation" && method === "POST") {
    if (!hasD1(env)) {
      return jsonResponse(request, env, { ResultCode: 1, ResultDesc: "D1 database not bound" }, 503);
    }
    try {
      const payload = await readJson(request);
      const transId = String(payload.TransID || "").trim().toUpperCase();
      const amount = Number(payload.TransAmount || 0);
      if (!transId || !Number.isFinite(amount) || amount <= 0) {
        return jsonResponse(request, env, { ResultCode: 1, ResultDesc: "Invalid confirmation payload" }, 400);
      }
      let msisdn = String(payload.MSISDN || "").trim();
      try {
        msisdn = normalizePhone(msisdn);
      } catch {
        // Keep raw masked MSISDN if Safaricom sends hashed MSISDN
      }

      // Dual C2B + SMS TransID deduplication via dedup_transids + c2b_confirmations
      const claimed = await claimTransId(env, transId, "daraja_c2b");
      const insertC2b = await env.DB.prepare(
        `INSERT OR IGNORE INTO c2b_confirmations
         (trans_id, transaction_type, trans_time, amount, business_short_code, bill_ref_number, msisdn, first_name, middle_name, last_name, raw_payload)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
      )
        .bind(
          transId,
          String(payload.TransactionType || "Pay Bill/Till"),
          String(payload.TransTime || ""),
          amount,
          String(payload.BusinessShortCode || getMpesaShortcode(env)),
          String(payload.BillRefNumber || ""),
          msisdn,
          String(payload.FirstName || ""),
          String(payload.MiddleName || ""),
          String(payload.LastName || ""),
          JSON.stringify(payload)
        )
        .run();

      if (!claimed || !insertC2b.meta?.changes) {
        await logSyncEvent(env, {
          transId,
          deviceId: "safaricom-daraja",
          direction: "daraja_c2b",
          syncState: "duplicate_ignored",
          message: `Duplicate Daraja C2B confirmation ignored for ${transId}`
        });
        return jsonResponse(request, env, { ResultCode: 0, ResultDesc: "Duplicate already processed" });
      }

      const matched = await matchOfferByAmount(env, amount);
      const customerName = [payload.FirstName, payload.MiddleName, payload.LastName].filter(Boolean).join(" ").trim() || null;
      const orderRef = `SZE-${transId}`;
      const status = matched ? "queued" : "manual_review";
      const offerName = matched ? matched.name : `Unmatched KSh ${amount}`;
      const ussdExpanded = matched && /^254[17]\d{8}$/.test(msisdn) ? expandUssd(matched.ussd_code, msisdn) : null;

      const settings = await loadSettingsMap(env);
      const execLine = formatExecutionLine(settings, SINGLE_SIM_SLOT);

      await env.DB.prepare(
        `INSERT OR IGNORE INTO orders
         (order_reference, trans_id, offer_id, offer_name, category, customer_phone, customer_name, amount, agent_kes, sim_slot, ussd_code, status, channel, sync_state, source_device, execution_line)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'ussd_single_shot', 'synced', 'daraja_c2b', ?)`
      )
        .bind(
          orderRef,
          transId,
          matched ? matched.id : null,
          offerName,
          matched ? matched.category : "data",
          msisdn,
          customerName,
          amount,
          matched ? matched.agent_kes : 0,
          SINGLE_SIM_SLOT,
          ussdExpanded,
          status,
          execLine
        )
        .run();

      await logSyncEvent(env, {
        transId,
        deviceId: "safaricom-daraja",
        direction: "daraja_c2b",
        syncState: "synced",
        executionLine: execLine,
        message: matched ? `Matched ${matched.name} (${transId}) · ${execLine}` : `Queued for manual review (${transId})`
      });

      return jsonResponse(request, env, { ResultCode: 0, ResultDesc: "Confirmation received" });
    } catch (err) {
      return jsonResponse(request, env, { ResultCode: 1, ResultDesc: "Confirmation processing failed" }, 500);
    }
  }

  // Reseller Registration / Login
  if (path === "/api/resellers/register" && method === "POST") {
    if (!hasD1(env)) return sendError(request, env, 503, "Database not configured.");
    const body = await readJson(request);
    if (!body.name || !body.phone || !body.password || String(body.password).length < 6) {
      return sendError(request, env, 400, "Name, phone number and password (min 6 chars) are required.");
    }
    let phone;
    try {
      phone = normalizePhone(body.phone);
    } catch (err) {
      return sendError(request, env, 400, err.message);
    }
    const existing = await env.DB.prepare("SELECT id FROM resellers WHERE phone = ? LIMIT 1").bind(phone).first();
    if (existing) {
      return sendError(request, env, 409, "A reseller with this phone number already exists.");
    }
    const res = await env.DB.prepare("INSERT INTO resellers (name, phone, status) VALUES (?, ?, 'pending')")
      .bind(String(body.name).trim(), phone)
      .run();
    const resellerId = res.meta?.last_row_id;
    const hash = await hashPassword(body.password);
    await env.DB.prepare("INSERT INTO reseller_credentials (reseller_id, password_hash) VALUES (?, ?)")
      .bind(resellerId, hash)
      .run();
    return jsonResponse(request, env, { status: "OK", message: "Registration received. Await administrator approval." }, 201);
  }

  if (path === "/api/resellers/login" && method === "POST") {
    if (!hasD1(env)) return sendError(request, env, 503, "Database not configured.");
    const body = await readJson(request);
    if (!body.phone || !body.password) {
      return sendError(request, env, 400, "Phone number and password are required.");
    }
    let phone;
    try {
      phone = normalizePhone(body.phone);
    } catch {
      return sendError(request, env, 401, "Invalid login details.");
    }
    const reseller = await env.DB.prepare(
      `SELECT r.id, r.name, r.phone, r.status, c.password_hash
       FROM resellers r JOIN reseller_credentials c ON c.reseller_id = r.id
       WHERE r.phone = ? LIMIT 1`
    )
      .bind(phone)
      .first();
    if (!reseller || !(await verifyPassword(body.password, reseller.password_hash))) {
      return sendError(request, env, 401, "Invalid login details.");
    }
    if (reseller.status !== "active") {
      return sendError(request, env, 403, "Account is awaiting approval or suspended.");
    }
    const token = await signJwt({ role: "reseller", resellerId: reseller.id, phone: reseller.phone }, env);
    return jsonResponse(request, env, {
      status: "OK",
      token,
      reseller: { id: reseller.id, name: reseller.name, phone: reseller.phone }
    });
  }

  // Require authentication below this line
  const user = await authenticateRequest(request, env);
  if (!user) {
    return sendError(request, env, 401, "Authentication required.");
  }

  const isAdmin = user.role === "admin";
  const isDeviceOrAdmin = user.role === "admin" || user.role === "device";

  // Device sync queue routes (Android Kotlin app -> Cloudflare D1)
  if (path === "/api/device/orders" && method === "GET") {
    if (!isDeviceOrAdmin) return sendError(request, env, 403, "Device or admin access required.");
    if (!hasD1(env)) return jsonResponse(request, env, { status: "OK", orders: [] });
    const { results } = await env.DB.prepare(
      "SELECT * FROM orders WHERE status = 'queued' ORDER BY created_at ASC LIMIT 50"
    ).all();
    return jsonResponse(request, env, { status: "OK", orders: results || [] });
  }

  if (path === "/api/device/sync" && method === "POST") {
    if (!isDeviceOrAdmin) return sendError(request, env, 403, "Device or admin access required.");
    if (!hasD1(env)) return sendError(request, env, 503, "D1 database not bound.");
    const body = await readJson(request);
    const deviceId = String(body.device_id || user.deviceId || "redmi-14c").slice(0, 80);
    const items = Array.isArray(body.orders) ? body.orders.slice(0, 100) : [];
    let synced = 0;
    let duplicates = 0;
    let failed = 0;

    for (const item of items) {
      try {
        const transId = String(item.trans_id || "").trim().toUpperCase();
        if (!transId) {
          failed += 1;
          continue;
        }
        const msisdn = normalizePhone(item.customer_phone);
        const amount = Number(item.amount || 0);
        if (!Number.isFinite(amount) || amount <= 0) {
          failed += 1;
          continue;
        }
        const matched = item.offer_id
          ? await env.DB.prepare("SELECT * FROM offers WHERE id = ? LIMIT 1").bind(Number(item.offer_id)).first()
          : await matchOfferByAmount(env, amount);

        const validStatus = ["queued", "dialing", "fulfilled", "failed", "manual_review"].includes(item.status)
          ? item.status
          : "queued";
        const validChannel = ["ussd_single_shot", "accessibility_fallback", "aggregator_route_b", "manual"].includes(item.channel)
          ? item.channel
          : "ussd_single_shot";

        const itemSim = SINGLE_SIM_SLOT;
        const settingsMap = await loadSettingsMap(env);
        const execLine = String(item.execution_line || formatExecutionLine(settingsMap, itemSim)).slice(0, 120);

        const claimed = await claimTransId(env, transId, `sms:${deviceId}`);
        if (!claimed) {
          // Allow existing queued/dialing orders to advance status instead of dropping progression as a duplicate
          const existing = await env.DB.prepare("SELECT id, status, sync_state FROM orders WHERE trans_id = ? LIMIT 1")
            .bind(transId)
            .first();
          if (
            existing &&
            ["queued", "dialing"].includes(existing.status) &&
            ["dialing", "fulfilled", "failed", "manual_review"].includes(validStatus) &&
            validStatus !== existing.status
          ) {
            await env.DB.prepare(
              `UPDATE orders
               SET status = ?, channel = ?, sim_slot = ?, execution_line = ?, last_error = ?,
                   sync_state = 'synced', source_device = ?, updated_at = datetime('now')
               WHERE id = ?`
            )
              .bind(
                validStatus,
                validChannel,
                itemSim,
                execLine,
                item.last_error ? String(item.last_error).slice(0, 300) : null,
                deviceId,
                existing.id
              )
              .run();
            synced += 1;
            await logSyncEvent(env, {
              transId,
              deviceId,
              direction: "device_to_d1",
              syncState: "synced",
              executionLine: execLine,
              message: `Order ${transId} transitioned ${existing.status} -> ${validStatus} via ${execLine}${item.last_error ? ` (${String(item.last_error).slice(0, 120)})` : ""}`
            });
            continue;
          }
          duplicates += 1;
          await logSyncEvent(env, {
            transId,
            deviceId,
            direction: "device_to_d1",
            syncState: "duplicate_ignored",
            executionLine: execLine,
            message: `Duplicate TransID ${transId} blocked by dedup_transids (C2B/SMS)`
          });
          continue;
        }

        const res = await env.DB.prepare(
          `INSERT OR IGNORE INTO orders
           (order_reference, trans_id, offer_id, offer_name, category, customer_phone, customer_name, amount, agent_kes, sim_slot, ussd_code, status, channel, sync_state, last_error, source_device, execution_line)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'synced', ?, ?, ?)`
        )
          .bind(
            `DEV-${transId}`,
            transId,
            matched ? matched.id : null,
            String(item.offer_name || (matched ? matched.name : `Amount KSh ${amount}`)).slice(0, 120),
            matched ? matched.category : "data",
            msisdn,
            item.customer_name ? String(item.customer_name).slice(0, 120) : null,
            amount,
            matched ? matched.agent_kes : Number(item.agent_kes || 0),
            itemSim,
            item.ussd_code || (matched ? expandUssd(matched.ussd_code, msisdn) : null),
            validStatus,
            validChannel,
            item.last_error ? String(item.last_error).slice(0, 300) : null,
            deviceId,
            execLine
          )
          .run();

        if (res.meta?.changes) {
          synced += 1;
          await logSyncEvent(env, {
            transId,
            deviceId,
            direction: "device_to_d1",
            syncState: "synced",
            executionLine: execLine,
            message: `Synced offline SMS order ${transId} via ${execLine}`
          });
        } else {
          duplicates += 1;
          await logSyncEvent(env, {
            transId,
            deviceId,
            direction: "device_to_d1",
            syncState: "duplicate_ignored",
            executionLine: execLine,
            message: `Duplicate TransID ${transId} skipped`
          });
        }
      } catch {
        failed += 1;
      }
    }

    return jsonResponse(request, env, { status: "OK", synced, duplicates, failed, device_id: deviceId });
  }

  // Explicit Queue-to-SIM-1 status transition endpoint (Queued -> Dispatching/dialing -> Fulfilled/Failed)
  if (path === "/api/device/orders/status" && method === "POST") {
    if (!isDeviceOrAdmin) return sendError(request, env, 403, "Device or admin access required.");
    if (!hasD1(env)) return sendError(request, env, 503, "D1 database not bound.");
    const body = await readJson(request);
    const transId = String(body.trans_id || "").trim().toUpperCase();
    const orderId = body.order_id !== undefined && body.order_id !== null ? Number(body.order_id) : null;
    const nextStatus = String(body.status || "").trim().toLowerCase();
    if (!["queued", "dialing", "fulfilled", "failed", "manual_review"].includes(nextStatus)) {
      return sendError(request, env, 400, "Invalid order status.");
    }
    const existing = transId
      ? await env.DB.prepare("SELECT * FROM orders WHERE trans_id = ? LIMIT 1").bind(transId).first()
      : (orderId ? await env.DB.prepare("SELECT * FROM orders WHERE id = ? LIMIT 1").bind(orderId).first() : null);
    if (!existing) return sendError(request, env, 404, "Order not found.");

    const allowedTransitions = {
      queued: ["queued", "dialing", "fulfilled", "failed", "manual_review"],
      dialing: ["dialing", "fulfilled", "failed", "manual_review", "queued"],
      failed: ["failed", "queued", "dialing", "fulfilled"],
      manual_review: ["manual_review", "queued", "dialing", "fulfilled", "failed"],
      fulfilled: ["fulfilled"]
    };
    if (!(allowedTransitions[existing.status] || []).includes(nextStatus)) {
      return jsonResponse(request, env, { status: "OK", order: existing, unchanged: true });
    }

    const validChannel = ["ussd_single_shot", "accessibility_fallback", "aggregator_route_b", "manual"].includes(body.channel)
      ? body.channel
      : (existing.channel || "ussd_single_shot");
    const settingsMap = await loadSettingsMap(env);
    const execLine = String(body.execution_line || existing.execution_line || formatExecutionLine(settingsMap, SINGLE_SIM_SLOT)).slice(0, 120);
    const deviceId = String(body.device_id || user.deviceId || "redmi-14c").slice(0, 80);
    const lastError = nextStatus === "fulfilled"
      ? null
      : (body.last_error !== undefined && body.last_error !== null ? String(body.last_error).slice(0, 300) : existing.last_error);

    await env.DB.prepare(
      `UPDATE orders
       SET status = ?, channel = ?, sim_slot = ?, execution_line = ?, last_error = ?,
           sync_state = 'synced', source_device = ?, updated_at = datetime('now')
       WHERE id = ?`
    )
      .bind(nextStatus, validChannel, SINGLE_SIM_SLOT, execLine, lastError, deviceId, existing.id)
      .run();

    const responseText = body.response_text ? String(body.response_text).trim().slice(0, 220) : "";
    const detailSuffix = lastError ? ` (${lastError.slice(0, 120)})` : (responseText ? ` (${responseText.slice(0, 120)})` : "");

    await logSyncEvent(env, {
      transId: existing.trans_id,
      deviceId,
      direction: "device_to_d1",
      syncState: "synced",
      executionLine: execLine,
      message: `Dispatch ${existing.trans_id}: ${existing.status} -> ${nextStatus} via ${execLine}${detailSuffix}`
    });

    const updated = await env.DB.prepare("SELECT * FROM orders WHERE id = ? LIMIT 1").bind(existing.id).first();
    return jsonResponse(request, env, { status: "OK", order: updated });
  }

  // Persist live *144# / SMS airtime balance snapshot to D1
  if (path === "/api/device/airtime" && method === "POST") {
    if (!isDeviceOrAdmin) return sendError(request, env, 403, "Device or admin access required.");
    if (!hasD1(env)) return sendError(request, env, 503, "D1 database not bound.");
    const body = await readJson(request);
    const bal = Number(body.balance_kes);
    if (!Number.isFinite(bal) || bal < 0 || bal > 10000000) {
      return sendError(request, env, 400, "Provide a valid non-negative balance_kes.");
    }
    const checkedAt = body.checked_at ? String(body.checked_at).slice(0, 64) : new Date().toISOString();
    const source = String(body.source || "ussd_144").slice(0, 40);
    await setSetting(env, "airtime_balance_kes", bal.toFixed(2));
    await setSetting(env, "airtime_last_checked_at", checkedAt);
    await setSetting(env, "airtime_last_source", source);
    await logSyncEvent(env, {
      deviceId: String(body.device_id || user.deviceId || "redmi-14c").slice(0, 80),
      direction: "device_to_d1",
      syncState: "synced",
      executionLine: formatExecutionLine(null, SINGLE_SIM_SLOT),
      message: `Airtime balance updated: KSh ${bal.toFixed(2)} (${source})`
    });
    return jsonResponse(request, env, {
      status: "OK",
      airtime_balance_kes: Number(bal.toFixed(2)),
      airtime_last_checked_at: checkedAt,
      source
    });
  }

  // Reseller profile
  if (path === "/api/resellers/me" && method === "GET") {
    if (user.role !== "reseller") return sendError(request, env, 403, "Reseller access required.");
    const reseller = await env.DB.prepare("SELECT id, name, phone, status, created_at FROM resellers WHERE id = ? LIMIT 1")
      .bind(user.resellerId)
      .first();
    if (!reseller) return sendError(request, env, 404, "Reseller account not found.");
    return jsonResponse(request, env, { status: "OK", reseller });
  }

  // Offers (available to admin & reseller — reads directly from D1, NEVER wipes/re-seeds)
  if (path === "/api/offers" && method === "GET") {
    const category = url.searchParams.get("category");
    const windowFilter = url.searchParams.get("window");
    const dbCheck = await checkD1Live(env);
    if (!dbCheck.d1) {
      return jsonResponse(request, env, {
        ok: false,
        status: "ERROR",
        d1: false,
        binding: "DB",
        error: dbCheck.error,
        offers: []
      }, 503);
    }
    const clauses = [];
    const params = [];
    if (category && category !== "all") {
      clauses.push("category = ?");
      params.push(category);
    }
    if (windowFilter && windowFilter !== "all") {
      clauses.push("time_window = ?");
      params.push(windowFilter);
    }
    const whereSql = clauses.length ? `WHERE ${clauses.join(" AND ")}` : "";
    const { results } = await env.DB.prepare(`SELECT * FROM offers ${whereSql} ORDER BY category ASC, price ASC`).bind(...params).all();
    const offers = (results || []).map((row) => ({ ...row, active: row.active === 1 || row.active === true }));
    return jsonResponse(request, env, { ok: true, status: "OK", d1: true, binding: "DB", count: offers.length, offers });
  }

  // Admin-only routes
  if (!isAdmin) {
    return sendError(request, env, 403, "Administrator access required.");
  }

  if (path === "/api/admin/me" && method === "GET") {
    return jsonResponse(request, env, {
      status: "OK",
      role: "admin",
      phone: user.phone,
      enterprise: getEnterpriseName(env),
      till: getMpesaTill(env),
      shortcode: getMpesaShortcode(env)
    });
  }

  if (path === "/api/admin/settings" && method === "GET") {
    const settings = await loadSettingsMap(env);
    return jsonResponse(request, env, { status: "OK", settings });
  }

  if (path === "/api/admin/settings" && method === "PATCH") {
    if (!hasD1(env)) return sendError(request, env, 503, "D1 database not bound.");
    const body = await readJson(request);
    const allowedBool = ["master_enabled", "accessibility_fallback_enabled", "aggregator_route_b_enabled", "sms_auto_parse_enabled"];
    const allowedNum = ["wake_lock_seconds", "max_retries"];

    for (const key of allowedBool) {
      if (typeof body[key] === "boolean") {
        await setSetting(env, key, body[key] ? "true" : "false");
      }
    }
    for (const key of allowedNum) {
      if (body[key] !== undefined && Number.isFinite(Number(body[key]))) {
        await setSetting(env, key, Number(body[key]));
      }
    }
    if (body.airtime_balance_kes !== undefined && body.airtime_balance_kes !== null) {
      const bal = Number(body.airtime_balance_kes);
      if (Number.isFinite(bal) && bal >= 0 && bal <= 10000000) {
        await setSetting(env, "airtime_balance_kes", bal.toFixed(2));
        await setSetting(env, "airtime_last_checked_at", new Date().toISOString());
      }
    }
    // Single-SIM lock: always persist SIM 1 (sub-1, 0181678731) to D1
    await setSetting(env, "active_sim_data", SINGLE_SIM_SLOT);
    await setSetting(env, "active_sim_tunukiwa", SINGLE_SIM_SLOT);
    await setSetting(env, "ussd_execution_line_sim", SINGLE_SIM_SLOT);
    await setSetting(env, "ussd_execution_line_sub_id", SINGLE_SIM_SUB_ID);
    await setSetting(env, "ussd_execution_line_label", SINGLE_SIM_LABEL);

    const settings = await loadSettingsMap(env);
    await logSyncEvent(env, {
      deviceId: "admin-console",
      direction: "admin_action",
      syncState: "synced",
      executionLine: formatExecutionLine(settings),
      message: `Updated settings (SIM 1 locked): ${Object.keys(body).join(", ")}`
    });
    return jsonResponse(request, env, { status: "OK", settings });
  }

  if (path === "/api/admin/daraja-check" && method === "GET") {
    const daraja = await checkDarajaLive(env, true);
    return jsonResponse(request, env, {
      ok: daraja.ok,
      status: daraja.ok ? "OK" : "ERROR",
      configured: daraja.configured,
      daraja_configured: daraja.configured,
      daraja_base_url: daraja.baseUrl,
      oauth_url: daraja.oauthUrl,
      daraja_ok: daraja.ok,
      daraja_status: daraja.status,
      daraja_message: daraja.message,
      message: daraja.message
    }, daraja.ok ? 200 : 400);
  }

  if (path === "/api/admin/overview" && method === "GET") {
    const dbCheck = await checkD1Live(env);
    const settings = await loadSettingsMap(env);
    let summary = {
      total_orders: 0,
      fulfilled: 0,
      queued: 0,
      dialing: 0,
      failed: 0,
      manual_review: 0,
      revenue_kes: 0,
      agent_cost_kes: 0,
      profit_kes: 0,
      airtime_used_today_kes: 0,
      synced_count: 0,
      local_pending: 0
    };
    let recentOrders = [];
    let offerCount = 0;
    let dbError = dbCheck.error || null;
    if (dbCheck.d1) {
      try {
        const agg = await env.DB.prepare(
          `SELECT
             COUNT(*) AS total_orders,
             SUM(CASE WHEN status = 'fulfilled' THEN 1 ELSE 0 END) AS fulfilled,
             SUM(CASE WHEN status = 'queued' THEN 1 ELSE 0 END) AS queued,
             SUM(CASE WHEN status = 'dialing' THEN 1 ELSE 0 END) AS dialing,
             SUM(CASE WHEN status = 'failed' THEN 1 ELSE 0 END) AS failed,
             SUM(CASE WHEN status = 'manual_review' THEN 1 ELSE 0 END) AS manual_review,
             SUM(CASE WHEN status = 'fulfilled' THEN amount ELSE 0 END) AS revenue_kes,
             SUM(CASE WHEN status = 'fulfilled' THEN agent_kes ELSE 0 END) AS agent_cost_kes,
             SUM(CASE WHEN sync_state = 'synced' THEN 1 ELSE 0 END) AS synced_count,
             SUM(CASE WHEN sync_state IN ('local_only', 'pending_sync') THEN 1 ELSE 0 END) AS local_pending
           FROM orders`
        ).first();
        const todayEat = getEatDateKey();
        const todayRow = await env.DB.prepare(
          `SELECT COALESCE(SUM(agent_kes), 0) AS used_today
           FROM orders
           WHERE status = 'fulfilled'
             AND date(datetime(created_at, '+3 hours')) = ?`
        )
          .bind(todayEat)
          .first();
        if (agg) {
          const rev = Number(agg.revenue_kes || 0);
          const cost = Number(agg.agent_cost_kes || 0);
          summary = {
            total_orders: Number(agg.total_orders || 0),
            fulfilled: Number(agg.fulfilled || 0),
            queued: Number(agg.queued || 0),
            dialing: Number(agg.dialing || 0),
            failed: Number(agg.failed || 0),
            manual_review: Number(agg.manual_review || 0),
            revenue_kes: rev,
            agent_cost_kes: cost,
            profit_kes: Math.max(0, rev - cost),
            airtime_used_today_kes: Number(todayRow?.used_today || 0),
            synced_count: Number(agg.synced_count || 0),
            local_pending: Number(agg.local_pending || 0)
          };
        }
        const { results } = await env.DB.prepare("SELECT * FROM orders ORDER BY created_at DESC LIMIT 8").all();
        recentOrders = results || [];
        const oc = await env.DB.prepare("SELECT COUNT(*) AS cnt FROM offers").first();
        if (oc) offerCount = Number(oc.cnt || 0);
      } catch (err) {
        dbError = String(err && err.message ? err.message : err).slice(0, 300);
      }
    }
    const daraja = await checkDarajaLive(env, url.searchParams.get("refresh") === "1");
    const ok = dbCheck.d1 && !dbError;
    return jsonResponse(request, env, {
      ok,
      status: ok ? "OK" : "ERROR",
      d1: dbCheck.d1,
      d1_bound: dbCheck.d1,
      d1_connected: ok,
      binding: "DB",
      database: "scanfordzion_db",
      ...(dbError ? { error: dbError } : {}),
      enterprise: settings.enterprise_name,
      till: settings.mpesa_till,
      shortcode: settings.mpesa_shortcode,
      dialing_line: settings.dialing_line_phone || "0181678731",
      active_window: getCurrentEatWindow(),
      daraja_configured: daraja.configured,
      daraja_base_url: daraja.baseUrl,
      daraja_ok: daraja.ok,
      daraja_status: daraja.status,
      daraja_message: daraja.message,
      passkey_configured: Boolean(getMpesaPasskey(env)),
      offer_count: offerCount,
      settings,
      summary,
      recent_orders: recentOrders
    });
  }

  // Orders ledger
  if (path === "/api/orders" && method === "GET") {
    if (!hasD1(env)) return jsonResponse(request, env, { status: "OK", orders: [] });
    const statusFilter = url.searchParams.get("status");
    const syncFilter = url.searchParams.get("sync_state");
    const q = (url.searchParams.get("q") || "").trim();
    const clauses = [];
    const params = [];
    if (statusFilter && statusFilter !== "all") {
      clauses.push("status = ?");
      params.push(statusFilter);
    }
    if (syncFilter && syncFilter !== "all") {
      clauses.push("sync_state = ?");
      params.push(syncFilter);
    }
    if (q) {
      const like = `%${q}%`;
      clauses.push("(trans_id LIKE ? OR customer_phone LIKE ? OR offer_name LIKE ? OR order_reference LIKE ?)");
      params.push(like, like, like, like);
    }
    const whereSql = clauses.length ? `WHERE ${clauses.join(" AND ")}` : "";
    const { results } = await env.DB.prepare(`SELECT * FROM orders ${whereSql} ORDER BY created_at DESC LIMIT 200`).bind(...params).all();
    return jsonResponse(request, env, { status: "OK", orders: results || [] });
  }

  // Quick BF Dial / Manual Order
  if (path === "/api/orders" && method === "POST") {
    if (!hasD1(env)) return sendError(request, env, 503, "D1 database not bound.");
    const body = await readJson(request);
    let msisdn;
    try {
      msisdn = normalizePhone(body.customer_phone);
    } catch (err) {
      return sendError(request, env, 400, err.message);
    }
    const offer = await env.DB.prepare("SELECT * FROM offers WHERE id = ? LIMIT 1").bind(Number(body.offer_id)).first();
    if (!offer) return sendError(request, env, 404, "Selected offer not found.");
    const transId = String(body.trans_id || `QBF${Date.now().toString(36).toUpperCase()}`).trim().toUpperCase();
    const expanded = expandUssd(offer.ussd_code, msisdn);
    const settings = await loadSettingsMap(env);
    const execSim = SINGLE_SIM_SLOT;
    const execLine = String(body.execution_line || formatExecutionLine(settings, execSim)).slice(0, 120);
    await claimTransId(env, transId, "admin_quick_bf");
    const res = await env.DB.prepare(
      `INSERT INTO orders
       (order_reference, trans_id, offer_id, offer_name, category, customer_phone, customer_name, amount, agent_kes, sim_slot, ussd_code, status, channel, sync_state, source_device, execution_line)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'queued', 'ussd_single_shot', 'synced', 'admin_quick_bf', ?)`
    )
      .bind(
        `SZE-${transId}`,
        transId,
        offer.id,
        offer.name,
        offer.category,
        msisdn,
        body.customer_name ? String(body.customer_name).trim().slice(0, 100) : null,
        offer.price,
        offer.agent_kes,
        execSim,
        expanded,
        execLine
      )
      .run();
    await logSyncEvent(env, {
      transId,
      deviceId: "admin-console",
      direction: "admin_action",
      syncState: "synced",
      executionLine: execLine,
      message: `Queued Quick BF ${offer.name} -> ${msisdn} via ${execLine}`
    });
    const created = await env.DB.prepare("SELECT * FROM orders WHERE id = ? LIMIT 1").bind(res.meta?.last_row_id).first();
    return jsonResponse(request, env, { status: "OK", order: created, ussd: expanded, execution_line: execLine }, 201);
  }

  const retryMatch = path.match(/^\/api\/orders\/(\d+)\/retry$/);
  if (retryMatch && method === "PATCH") {
    if (!hasD1(env)) return sendError(request, env, 503, "D1 database not bound.");
    const id = Number(retryMatch[1]);
    const existing = await env.DB.prepare("SELECT * FROM orders WHERE id = ? LIMIT 1").bind(id).first();
    if (!existing) return sendError(request, env, 404, "Order not found.");
    await env.DB.prepare(
      "UPDATE orders SET status = 'queued', retry_count = retry_count + 1, last_error = NULL, updated_at = datetime('now') WHERE id = ?"
    )
      .bind(id)
      .run();
    await logSyncEvent(env, {
      transId: existing.trans_id,
      deviceId: "admin-console",
      direction: "admin_action",
      syncState: "synced",
      message: `Queued manual retry for ${existing.trans_id}`
    });
    const updated = await env.DB.prepare("SELECT * FROM orders WHERE id = ? LIMIT 1").bind(id).first();
    return jsonResponse(request, env, { status: "OK", order: updated });
  }

  if ((path === "/api/admin/offers/export" || path === "/api/offers/export") && method === "GET") {
    if (!hasD1(env)) return sendError(request, env, 503, "D1 database not bound.");
    const format = (url.searchParams.get("format") || "json").toLowerCase();
    const { results } = await env.DB.prepare("SELECT * FROM offers ORDER BY category ASC, price ASC").all();
    const offers = (results || []).map((row) => ({
      id: row.id,
      code: row.code,
      name: row.name,
      category: row.category,
      price: Number(row.price),
      agent_kes: Number(row.agent_kes),
      ussd_code: row.ussd_code,
      time_window: row.time_window,
      sim_slot: Number(row.sim_slot || 1),
      validity: row.validity,
      retry_limit: Number(row.retry_limit ?? 2),
      active: row.active === 1 || row.active === true
    }));

    if (format === "csv") {
      const headers = ["code", "name", "category", "price", "agent_kes", "ussd_code", "time_window", "sim_slot", "validity", "retry_limit", "active"];
      const lines = [
        headers.join(","),
        ...offers.map((o) => headers.map((h) => csvEscapeCell(o[h])).join(","))
      ];
      return new Response(lines.join("\n"), {
        status: 200,
        headers: {
          "Content-Type": "text/csv; charset=utf-8",
          "Content-Disposition": 'attachment; filename="scanfordzion-offers.csv"',
          ...getCorsHeaders(request, env)
        }
      });
    }

    return new Response(
      JSON.stringify({
        status: "OK",
        enterprise: getEnterpriseName(env),
        till: getMpesaTill(env),
        shortcode: getMpesaShortcode(env),
        count: offers.length,
        offers
      }, null, 2),
      {
        status: 200,
        headers: {
          "Content-Type": "application/json; charset=utf-8",
          "Content-Disposition": 'attachment; filename="scanfordzion-offers.json"',
          ...getCorsHeaders(request, env)
        }
      }
    );
  }

  if (path === "/api/admin/offers/import" && method === "POST") {
    if (!hasD1(env)) return sendError(request, env, 503, "D1 database not bound.");
    const contentType = (request.headers.get("content-type") || "").toLowerCase();
    let list;
    let importFormat = "json";

    if (contentType.includes("text/csv")) {
      const rawCsv = await request.text();
      list = parseCsvRows(rawCsv);
      importFormat = "csv";
    } else {
      const body = await readJson(request);
      if (body && typeof body.csv === "string" && body.csv.trim()) {
        list = parseCsvRows(body.csv);
        importFormat = "csv";
      } else {
        list = Array.isArray(body) ? body : body.offers;
      }
    }

    if (!Array.isArray(list) || list.length === 0 || list.length > 200) {
      return sendError(request, env, 400, "Provide 1 to 200 offers as JSON array or CSV.");
    }
    const validated = [];
    const activeKeys = new Set();
    for (let i = 0; i < list.length; i += 1) {
      let item;
      try {
        item = validateOfferInput(list[i], i + 1);
      } catch (err) {
        return sendError(request, env, 400, err.message);
      }
      if (item.active) {
        const key = `${item.price}|${item.time_window}`;
        if (activeKeys.has(key)) {
          return sendError(request, env, 409, `Duplicate active price/window (${item.price} KES · ${item.time_window}) in import.`);
        }
        activeKeys.add(key);
      }
      validated.push({
        ...item,
        retry_limit: Math.max(0, Math.min(5, Number(list[i]?.retry_limit ?? 2) || 2))
      });
    }

    const statements = validated.map((item) =>
      env.DB.prepare(
        `INSERT INTO offers (code, name, category, price, agent_kes, ussd_code, time_window, sim_slot, validity, retry_limit, active, approval_status, updated_at)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'approved', datetime('now'))
         ON CONFLICT(code) DO UPDATE SET
           name = excluded.name,
           category = excluded.category,
           price = excluded.price,
           agent_kes = excluded.agent_kes,
           ussd_code = excluded.ussd_code,
           time_window = excluded.time_window,
           sim_slot = excluded.sim_slot,
           validity = excluded.validity,
           retry_limit = excluded.retry_limit,
           active = excluded.active,
           updated_at = datetime('now')`
      ).bind(
        item.code,
        item.name,
        item.category,
        item.price,
        item.agent_kes,
        item.ussd_code,
        item.time_window,
        item.sim_slot,
        item.validity,
        item.retry_limit,
        item.active ? 1 : 0
      )
    );
    await env.DB.batch(statements);
    await logSyncEvent(env, {
      deviceId: "admin-console",
      direction: "admin_action",
      syncState: "synced",
      message: `Imported ${validated.length} offers via ${importFormat.toUpperCase()} (BF template normalized)`
    });
    const { results } = await env.DB.prepare("SELECT * FROM offers ORDER BY category ASC, price ASC").all();
    return jsonResponse(request, env, {
      status: "OK",
      format: importFormat,
      imported: validated.length,
      offers: (results || []).map((row) => ({ ...row, active: row.active === 1 || row.active === true }))
    });
  }

  if (path === "/api/admin/offers/reset-seed" && method === "POST") {
    if (!hasD1(env)) return sendError(request, env, 503, "D1 database not bound.");
    const statements = BINGWA_OFFERS.map((item) =>
      env.DB.prepare(
        `INSERT INTO offers (code, name, category, price, agent_kes, ussd_code, time_window, sim_slot, validity, active, approval_status, updated_at)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'approved', datetime('now'))
         ON CONFLICT(code) DO UPDATE SET
           name = excluded.name,
           category = excluded.category,
           price = excluded.price,
           agent_kes = excluded.agent_kes,
           ussd_code = excluded.ussd_code,
           time_window = excluded.time_window,
           sim_slot = excluded.sim_slot,
           validity = excluded.validity,
           active = excluded.active,
           updated_at = datetime('now')`
      ).bind(
        item.code,
        item.name,
        item.category,
        item.price,
        item.agent_kes,
        item.ussd_code,
        item.time_window,
        item.sim_slot,
        item.validity,
        item.active ? 1 : 0
      )
    );
    await env.DB.batch(statements);
    const { results } = await env.DB.prepare("SELECT * FROM offers ORDER BY category ASC, price ASC").all();
    return jsonResponse(request, env, {
      status: "OK",
      offers: (results || []).map((row) => ({ ...row, active: row.active === 1 || row.active === true }))
    });
  }

  if (path === "/api/admin/offers" && method === "POST") {
    if (!hasD1(env)) return sendError(request, env, 503, "D1 database not bound.");
    const body = await readJson(request);
    let item;
    try {
      item = validateOfferInput(body, 1);
    } catch (err) {
      return sendError(request, env, 400, err.message);
    }
    const retryLimit = Math.max(0, Math.min(5, Number(body.retry_limit ?? 2) || 2));
    try {
      const res = await env.DB.prepare(
        `INSERT INTO offers (code, name, category, price, agent_kes, ussd_code, time_window, sim_slot, validity, active, approval_status, retry_limit)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'approved', ?)`
      )
        .bind(item.code, item.name, item.category, item.price, item.agent_kes, item.ussd_code, item.time_window, item.sim_slot, item.validity, item.active ? 1 : 0, retryLimit)
        .run();
      const created = await env.DB.prepare("SELECT * FROM offers WHERE id = ? LIMIT 1").bind(res.meta?.last_row_id).first();
      return jsonResponse(request, env, { status: "OK", offer: { ...created, active: created.active === 1 } }, 201);
    } catch {
      return sendError(request, env, 409, "Offer code or active price/window already exists.");
    }
  }

  if (path === "/api/admin/offers/transfer" && method === "POST") {
    if (!hasD1(env)) return sendError(request, env, 503, "D1 database not bound.");
    const body = await readJson(request);
    const targetSim = SINGLE_SIM_SLOT;
    const category = String(body.category || "all").toLowerCase();
    const res = category !== "all" && ["data", "tunukiwa", "sms", "minutes"].includes(category)
      ? await env.DB.prepare("UPDATE offers SET sim_slot = ?, updated_at = datetime('now') WHERE category = ?").bind(targetSim, category).run()
      : await env.DB.prepare("UPDATE offers SET sim_slot = ?, updated_at = datetime('now')").bind(targetSim).run();
    const settings = await loadSettingsMap(env);
    await logSyncEvent(env, {
      deviceId: "admin-console",
      direction: "admin_action",
      syncState: "synced",
      executionLine: formatExecutionLine(settings, targetSim),
      message: `Transferred ${category} offers to SIM ${targetSim}`
    });
    const { results } = await env.DB.prepare("SELECT * FROM offers ORDER BY category ASC, price ASC").all();
    return jsonResponse(request, env, {
      status: "OK",
      updated: res.meta?.changes || 0,
      offers: (results || []).map((row) => ({ ...row, active: row.active === 1 || row.active === true }))
    });
  }

  const offerDeleteMatch = path.match(/^\/api\/admin\/offers\/(\d+)$/);
  if (offerDeleteMatch && method === "DELETE") {
    if (!hasD1(env)) return sendError(request, env, 503, "D1 database not bound.");
    const id = Number(offerDeleteMatch[1]);
    const existing = await env.DB.prepare("SELECT * FROM offers WHERE id = ? LIMIT 1").bind(id).first();
    if (!existing) return sendError(request, env, 404, "Offer not found.");
    await env.DB.prepare("DELETE FROM offers WHERE id = ?").bind(id).run();
    return jsonResponse(request, env, { status: "OK", deleted_id: id });
  }

  const offerPatchMatch = path.match(/^\/api\/admin\/offers\/(\d+)$/);
  if (offerPatchMatch && method === "PATCH") {
    if (!hasD1(env)) return sendError(request, env, 503, "D1 database not bound.");
    const id = Number(offerPatchMatch[1]);
    const body = await readJson(request);
    const existing = await env.DB.prepare("SELECT * FROM offers WHERE id = ? LIMIT 1").bind(id).first();
    if (!existing) return sendError(request, env, 404, "Offer not found.");
    const newName = typeof body.name === "string" && body.name.trim() ? body.name.trim() : existing.name;
    const newPrice = body.price !== undefined ? Number(body.price) : existing.price;
    const newAgent = body.agent_kes !== undefined ? Number(body.agent_kes) : existing.agent_kes;
    const newWindow = ["12am-7pm", "7pm-11pm", "all_day"].includes(body.time_window) ? body.time_window : existing.time_window;
    const newSim = SINGLE_SIM_SLOT;
    const newActive = typeof body.active === "boolean" ? (body.active ? 1 : 0) : existing.active;
    const newUssd = typeof body.ussd_code === "string" && body.ussd_code.trim() ? normalizeUssdTemplate(body.ussd_code) : existing.ussd_code;
    const newRetry = body.retry_limit !== undefined ? Math.max(0, Math.min(5, Number(body.retry_limit) || 0)) : Number(existing.retry_limit ?? 2);

    if (!Number.isFinite(newPrice) || newPrice <= 0 || !Number.isFinite(newAgent) || newAgent < 0) {
      return sendError(request, env, 400, "Invalid price or agent KES value.");
    }
    try {
      await env.DB.prepare(
        `UPDATE offers
         SET name = ?, price = ?, agent_kes = ?, time_window = ?, sim_slot = ?, ussd_code = ?, active = ?, retry_limit = ?, updated_at = datetime('now')
         WHERE id = ?`
      )
        .bind(newName, newPrice, newAgent, newWindow, newSim, newUssd, newActive, newRetry, id)
        .run();
    } catch {
      return sendError(request, env, 409, "Another active offer already uses this price and time window.");
    }
    const updated = await env.DB.prepare("SELECT * FROM offers WHERE id = ? LIMIT 1").bind(id).first();
    return jsonResponse(request, env, { status: "OK", offer: { ...updated, active: updated.active === 1 } });
  }

  const offerActiveMatch = path.match(/^\/api\/admin\/offers\/(\d+)\/active$/);
  if (offerActiveMatch && method === "PATCH") {
    if (!hasD1(env)) return sendError(request, env, 503, "D1 database not bound.");
    const id = Number(offerActiveMatch[1]);
    const body = await readJson(request);
    if (typeof body.active !== "boolean") return sendError(request, env, 400, "active must be a boolean.");
    await env.DB.prepare("UPDATE offers SET active = ?, updated_at = datetime('now') WHERE id = ?")
      .bind(body.active ? 1 : 0, id)
      .run();
    const updated = await env.DB.prepare("SELECT * FROM offers WHERE id = ? LIMIT 1").bind(id).first();
    if (!updated) return sendError(request, env, 404, "Offer not found.");
    return jsonResponse(request, env, { status: "OK", offer: { ...updated, active: updated.active === 1 } });
  }

  // Stats & Clients (always includes Mon-Sun EAT + hourly + 7-day buckets + airtime_used_today_kes)
  if (path === "/api/admin/stats" && method === "GET") {
    const emptyMonSun = getCurrentEatWeekMonSun();
    const emptyDaily7 = [];
    for (let i = 6; i >= 0; i -= 1) {
      const dayKey = getEatDateKey(new Date(Date.now() - i * 86400000));
      emptyDaily7.push({ day: dayKey, label: dayKey.slice(5), orders: 0, fulfilled: 0, revenue_kes: 0, profit_kes: 0 });
    }
    const emptyHourly = [];
    for (let h = 0; h < 24; h += 2) {
      emptyHourly.push({ bucket: h, label: `${String(h).padStart(2, "0")}:00`, orders: 0, fulfilled: 0, revenue_kes: 0, profit_kes: 0 });
    }
    if (!hasD1(env)) {
      return jsonResponse(request, env, {
        ok: false,
        status: "OK",
        d1: false,
        binding: "DB",
        by_category: [],
        daily: [],
        daily_7: emptyDaily7,
        weekly_mon_sun: emptyMonSun,
        hourly: emptyHourly,
        airtime_used_today_kes: 0
      });
    }

    const eatToday = getEatDateKey(new Date());
    const { results: byCategory } = await env.DB.prepare(
      `SELECT category,
              COUNT(*) AS orders,
              SUM(CASE WHEN status = 'fulfilled' THEN 1 ELSE 0 END) AS fulfilled,
              SUM(CASE WHEN status = 'fulfilled' THEN amount ELSE 0 END) AS revenue_kes,
              SUM(CASE WHEN status = 'fulfilled' THEN agent_kes ELSE 0 END) AS agent_kes
       FROM orders GROUP BY category ORDER BY revenue_kes DESC`
    ).all();
    const { results: daily } = await env.DB.prepare(
      `SELECT date(created_at, '+3 hours') AS day,
              COUNT(*) AS orders,
              SUM(CASE WHEN status = 'fulfilled' THEN 1 ELSE 0 END) AS fulfilled,
              SUM(CASE WHEN status = 'fulfilled' THEN amount ELSE 0 END) AS revenue_kes,
              SUM(CASE WHEN status = 'fulfilled' THEN agent_kes ELSE 0 END) AS agent_kes,
              SUM(CASE WHEN status = 'fulfilled' THEN (amount - agent_kes) ELSE 0 END) AS profit_kes
       FROM orders GROUP BY day ORDER BY day DESC LIMIT 21`
    ).all();
    const { results: hourlyRows } = await env.DB.prepare(
      `SELECT CAST(strftime('%H', datetime(created_at, '+3 hours')) AS INTEGER) AS eat_hour,
              COUNT(*) AS orders,
              SUM(CASE WHEN status = 'fulfilled' THEN 1 ELSE 0 END) AS fulfilled,
              SUM(CASE WHEN status = 'fulfilled' THEN amount ELSE 0 END) AS revenue_kes,
              SUM(CASE WHEN status = 'fulfilled' THEN (amount - agent_kes) ELSE 0 END) AS profit_kes
       FROM orders WHERE date(created_at, '+3 hours') = ?
       GROUP BY eat_hour`
    ).bind(eatToday).all();

    const dayMap = new Map((daily || []).map((r) => [r.day, r]));
    const weeklyMonSun = emptyMonSun.map((slot) => {
      const hit = dayMap.get(slot.day);
      return hit
        ? {
            day: slot.day,
            label: slot.label,
            orders: Number(hit.orders || 0),
            fulfilled: Number(hit.fulfilled || 0),
            revenue_kes: Number(hit.revenue_kes || 0),
            profit_kes: Number(hit.profit_kes || 0)
          }
        : slot;
    });
    const daily7 = emptyDaily7.map((slot) => {
      const hit = dayMap.get(slot.day);
      return hit
        ? {
            day: slot.day,
            label: slot.label,
            orders: Number(hit.orders || 0),
            fulfilled: Number(hit.fulfilled || 0),
            revenue_kes: Number(hit.revenue_kes || 0),
            profit_kes: Number(hit.profit_kes || 0)
          }
        : slot;
    });
    for (const r of hourlyRows || []) {
      const idx = Math.floor(Number(r.eat_hour || 0) / 2);
      if (emptyHourly[idx]) {
        emptyHourly[idx].orders += Number(r.orders || 0);
        emptyHourly[idx].fulfilled += Number(r.fulfilled || 0);
        emptyHourly[idx].revenue_kes += Number(r.revenue_kes || 0);
        emptyHourly[idx].profit_kes += Number(r.profit_kes || 0);
      }
    }
    const todayHit = dayMap.get(eatToday);
    const airtimeUsedToday = todayHit ? Number(todayHit.agent_kes || 0) : 0;

    return jsonResponse(request, env, {
      ok: true,
      status: "OK",
      d1: true,
      binding: "DB",
      by_category: byCategory || [],
      daily: (daily || []).reverse(),
      daily_7: daily7,
      weekly_mon_sun: weeklyMonSun,
      hourly: emptyHourly,
      airtime_used_today_kes: airtimeUsedToday
    });
  }

  if (path === "/api/admin/clients" && method === "GET") {
    if (!hasD1(env)) return jsonResponse(request, env, { status: "OK", clients: [] });
    const { results } = await env.DB.prepare(
      `SELECT customer_phone AS phone,
              MAX(customer_name) AS name,
              COUNT(*) AS order_count,
              SUM(CASE WHEN status = 'fulfilled' THEN amount ELSE 0 END) AS total_kes,
              MAX(offer_name) AS last_offer,
              MAX(created_at) AS last_seen
       FROM orders GROUP BY customer_phone ORDER BY total_kes DESC, last_seen DESC LIMIT 100`
    ).all();
    return jsonResponse(request, env, { status: "OK", clients: results || [] });
  }

  if (path === "/api/admin/sync-logs" && method === "GET") {
    if (!hasD1(env)) return jsonResponse(request, env, { status: "OK", logs: [] });
    const { results } = await env.DB.prepare("SELECT * FROM sync_logs ORDER BY created_at DESC LIMIT 50").all();
    return jsonResponse(request, env, { status: "OK", logs: results || [] });
  }

  if (path === "/api/admin/resellers" && method === "GET") {
    if (!hasD1(env)) return jsonResponse(request, env, { status: "OK", resellers: [] });
    const { results } = await env.DB.prepare("SELECT id, name, phone, status, created_at FROM resellers ORDER BY created_at DESC").all();
    return jsonResponse(request, env, { status: "OK", resellers: results || [] });
  }

  const resellerStatusMatch = path.match(/^\/api\/admin\/resellers\/(\d+)\/status$/);
  if (resellerStatusMatch && method === "PATCH") {
    if (!hasD1(env)) return sendError(request, env, 503, "D1 database not bound.");
    const id = Number(resellerStatusMatch[1]);
    const body = await readJson(request);
    const status = body.status === "approved" ? "active" : body.status;
    if (!["active", "pending", "suspended"].includes(status)) {
      return sendError(request, env, 400, "Invalid reseller status.");
    }
    await env.DB.prepare("UPDATE resellers SET status = ? WHERE id = ?").bind(status, id).run();
    const reseller = await env.DB.prepare("SELECT id, name, phone, status, created_at FROM resellers WHERE id = ? LIMIT 1").bind(id).first();
    if (!reseller) return sendError(request, env, 404, "Reseller not found.");
    return jsonResponse(request, env, { status: "OK", reseller });
  }

  return sendError(request, env, 404, "API endpoint not found.");
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);

    if (url.pathname.startsWith("/api/") || url.pathname === "/health") {
      try {
        return await handleApi(request, env, url);
      } catch (err) {
        const msg = String(err && err.message ? err.message : "Internal worker error.").slice(0, 240);
        return jsonResponse(request, env, { ok: false, status: "ERROR", message: msg }, 500);
      }
    }

    if (!env || !env.ASSETS || typeof env.ASSETS.fetch !== "function") {
      return jsonResponse(
        request,
        env,
        {
          ok: false,
          status: "ERROR",
          message: "Static assets binding ASSETS is not configured. Check wrangler.jsonc / wrangler.toml [assets]."
        },
        503
      );
    }

    if (url.pathname === "/logo.png" || url.pathname === "/app-logo.png") {
      const logoUrl = new URL("/app-logo.png", url.origin);
      const assetRes = await env.ASSETS.fetch(new Request(logoUrl.toString(), request));
      return new Response(assetRes.body, {
        status: assetRes.status,
        headers: {
          "Content-Type": "image/png",
          "Cache-Control": "public, max-age=86400"
        }
      });
    }

    if (url.pathname === "/" || url.pathname === "/admin" || url.pathname === "/admin.html" || url.pathname === "/index.html") {
      const htmlUrl = new URL("/admin.html", url.origin);
      const htmlRes = await env.ASSETS.fetch(new Request(htmlUrl.toString(), request));
      return new Response(htmlRes.body, {
        status: htmlRes.status,
        headers: {
          "Content-Type": "text/html; charset=utf-8",
          "Cache-Control": "no-store, must-revalidate"
        }
      });
    }

    return env.ASSETS.fetch(request);
  }
};
