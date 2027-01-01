// Cloudflare Worker entrypoint for Scanford Zion Enterprise (Till 1731432, Shortcode 1260696)
// Uses pure Web-standard APIs (fetch, Request, Response, URL, crypto.subtle) + Cloudflare D1 binding `DB`.
// Zero Node.js fs/listen dependencies and zero hardcoded secrets.

import { DEFAULT_SETTINGS } from "./offers-data.js";

let ephemeralSecretKey = null;

function getEphemeralSecretKey() {
  if (!ephemeralSecretKey) {
    const bytes = new Uint8Array(32);
    crypto.getRandomValues(bytes);
    ephemeralSecretKey = btoa(String.fromCharCode(...bytes));
  }
  return ephemeralSecretKey;
}

let textEncoder = null;
let textDecoder = null;

function getTextEncoder() {
  if (!textEncoder) textEncoder = new TextEncoder();
  return textEncoder;
}

function getTextDecoder() {
  if (!textDecoder) textDecoder = new TextDecoder();
  return textDecoder;
}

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

function normalizeDarajaBaseUrl(rawValue) {
  const raw = String(rawValue || "").trim();
  if (!raw) return "https://sandbox.safaricom.co.ke";
  const mdMatch = raw.match(/https?:\/\/[^\s"'<>\]\)]+/i);
  const candidate = (mdMatch ? mdMatch[0] : raw.replace(/^[\[\(<"'\s]+|[\]\)>"'\s]+$/g, "")).replace(/\/+$/, "");
  const withProto = /^https?:\/\//i.test(candidate) ? candidate : `https://${candidate}`;
  let parsed;
  try {
    parsed = new URL(withProto);
  } catch {
    throw new Error("Invalid DARAJA_BASE_URL format. Use https://api.safaricom.co.ke or https://sandbox.safaricom.co.ke.");
  }
  if (parsed.protocol !== "https:") {
    throw new Error("DARAJA_BASE_URL must use https://.");
  }
  const host = parsed.hostname.toLowerCase();
  if (host !== "safaricom.co.ke" && !host.endsWith(".safaricom.co.ke")) {
    throw new Error(`Unexpected Daraja host (${host}). Use https://api.safaricom.co.ke or https://sandbox.safaricom.co.ke.`);
  }
  return parsed.origin;
}

function getDarajaBaseUrl(env) {
  return normalizeDarajaBaseUrl(getEnvString(env, "DARAJA_BASE_URL"));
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
  } else if (origin === "null" || (origin && origin.startsWith("file://"))) {
    // Android WebView bundled asset dashboard (file://) sends Origin: null.
    // Safe without credentials because auth strictly uses Authorization: Bearer headers.
    headers["Access-Control-Allow-Origin"] = "*";
  }
  return headers;
}

const SESSION_COOKIE_NAME = "sze_session";

function buildSessionCookie(token, maxAgeSeconds = 2592000) {
  return `${SESSION_COOKIE_NAME}=${encodeURIComponent(token)}; HttpOnly; Secure; SameSite=Lax; Path=/; Max-Age=${maxAgeSeconds}`;
}

function buildClearSessionCookie() {
  return `${SESSION_COOKIE_NAME}=; HttpOnly; Secure; SameSite=Lax; Path=/; Max-Age=0`;
}

function readCookieValue(request, name) {
  const raw = request.headers.get("Cookie") || "";
  if (!raw) return "";
  const pairs = raw.split(";");
  for (const pair of pairs) {
    const idx = pair.indexOf("=");
    if (idx === -1) continue;
    const key = pair.slice(0, idx).trim();
    if (key === name) {
      try {
        return decodeURIComponent(pair.slice(idx + 1).trim());
      } catch {
        return pair.slice(idx + 1).trim();
      }
    }
  }
  return "";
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
  const enc = getTextEncoder();
  const aBytes = enc.encode(String(a || ""));
  const bBytes = enc.encode(String(b || ""));
  const maxLen = Math.max(aBytes.length, bBytes.length);
  let diff = aBytes.length ^ bBytes.length;
  for (let i = 0; i < maxLen; i += 1) {
    diff |= (aBytes[i] || 0) ^ (bBytes[i] || 0);
  }
  return diff === 0;
}

function getSigningSecret(env) {
  // Always prefer configured Wrangler secret; ephemeral random key only prevents boot crash in unconfigured dev.
  return getEnvString(env, "JWT_SECRET") || getEphemeralSecretKey();
}

async function importHmacKey(secret) {
  return crypto.subtle.importKey(
    "raw",
    getTextEncoder().encode(secret),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign", "verify"]
  );
}

async function signJwt(payload, env, ttlSeconds = 43200) {
  const enc = getTextEncoder();
  const now = Math.floor(Date.now() / 1000);
  const header = base64UrlEncode(enc.encode(JSON.stringify({ alg: "HS256", typ: "JWT" })));
  const body = base64UrlEncode(
    enc.encode(JSON.stringify({ ...payload, iat: now, exp: now + ttlSeconds }))
  );
  const key = await importHmacKey(getSigningSecret(env));
  const sig = await crypto.subtle.sign("HMAC", key, enc.encode(`${header}.${body}`));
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
    getTextEncoder().encode(`${header}.${body}`)
  );
  if (!valid) return null;
  const claims = JSON.parse(getTextDecoder().decode(base64UrlDecode(body)));
  const now = Math.floor(Date.now() / 1000);
  if (claims.exp && claims.exp < now) return null;
  return claims;
}

async function hashPassword(password) {
  const salt = new Uint8Array(16);
  crypto.getRandomValues(salt);
  const keyMaterial = await crypto.subtle.importKey(
    "raw",
    getTextEncoder().encode(String(password)),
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
    getTextEncoder().encode(String(password)),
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

function normalizeKenyanPhone(msisdn) {
  const digits = String(msisdn || "").replace(/[\s\-+()]/g, "");
  if (/^2547\d{8}$/.test(digits)) {
    return "07" + digits.slice(4);
  }
  if (/^2541\d{8}$/.test(digits)) {
    return "01" + digits.slice(4);
  }
  if (/^0[71]\d{8}$/.test(digits)) {
    return digits;
  }
  return "";
}

function formatLocalPhone(msisdn) {
  return normalizeKenyanPhone(msisdn);
}

function getCurrentEatWindow() {
  // Africa/Nairobi is UTC+3 (no DST).
  const eatHour = (new Date().getUTCHours() + 3) % 24;
  return eatHour >= 19 && eatHour < 23 ? "7pm-11pm" : "12am-7pm";
}

function normalizeUssdTemplate(template) {
  return String(template || "")
    .replace(/\s+/g, "")
    .replace(/\{(?:PHONE|MSISDN)\}/gi, "BF");
}

function expandUssd(template, msisdn) {
  const rawTpl = normalizeUssdTemplate(template);
  if (!rawTpl) return "";
  const local = normalizeKenyanPhone(msisdn);
  if (!local) return "";
  return rawTpl.replace(/BF/gi, local).replace(/\s+/g, "");
}

function classifyUssdErrorOrConfirmation(text) {
  const s = String(text || "").trim().toLowerCase();
  if (!s) return "unconfirmed";
  const failPatterns = [
    "invalid choice",
    "invalid input",
    "invalid selection",
    "invalid mmi",
    "invalid code",
    "silent code=-1",
    "code=-1",
    "code = -1",
    "connection problem",
    "insufficient",
    "not enough airtime",
    "unable to process",
    "try again later",
    "timed out",
    "timeout",
    "wrong option",
    "service unavailable",
    "system busy"
  ];
  if (failPatterns.some((p) => s.includes(p))) return "failed";
  const confirmPatterns = [
    "confirmed",
    "successfully",
    "successful",
    "has been sent",
    "you have purchased",
    "you have bought",
    "activated",
    "request processed",
    "thank you"
  ];
  if (confirmPatterns.some((p) => s.includes(p))) return "confirmed";
  return "unconfirmed";
}

function enforceStrictFulfillmentStatus(rawStatus, channel, ussdResponse, lastError) {
  const status = ["queued", "dialing", "fulfilled", "failed", "manual_review"].includes(rawStatus)
    ? rawStatus
    : "manual_review";
  if (status !== "fulfilled") {
    const errText = `${ussdResponse || ""} ${lastError || ""}`.trim().toLowerCase();
    if (errText.includes("code=-1") || errText.includes("silent code=-1") || channel === "action_call_fallback") {
      return status === "failed" ? "manual_review" : status;
    }
    return status;
  }
  // Never accept unconfirmed fallback, silent code=-1, empty responses, or carrier error responses as Fulfilled
  if (channel === "action_call_fallback") return "manual_review";
  const combinedErr = `${ussdResponse || ""} ${lastError || ""}`.trim().toLowerCase();
  if (combinedErr.includes("code=-1") || combinedErr.includes("silent code=-1") || combinedErr.includes("code = -1")) {
    return "manual_review";
  }
  const errCheck = classifyUssdErrorOrConfirmation(lastError);
  if (errCheck === "failed") return "failed";
  const respStr = String(ussdResponse || "").trim();
  if (!respStr) {
    return channel === "manual" ? "fulfilled" : "manual_review";
  }
  const respCheck = classifyUssdErrorOrConfirmation(respStr);
  if (respCheck === "failed") return "failed";
  if (respCheck === "unconfirmed") return "manual_review";
  return "fulfilled";
}

function parseMpesaSmsText(rawBody) {
  const body = String(rawBody || "").trim();
  if (!body) return null;
  const transMatch = body.match(/\b([A-Z0-9]{10})\s+Confirmed\.?(?=\s*on\b|\s|$)/i);
  if (!transMatch) return null;
  const amountMatch = body.match(/(?:PM|AM|[\s.,:])?KSH\.?\s*([0-9,]+(?:\.[0-9]{1,2})?)/i);
  if (!amountMatch) return null;
  const phoneMatch = body.match(/((?:\+?254|0)[\s-]*[17](?:[\s-]*\d){8})/);
  if (!phoneMatch) return null;

  const trans_id = transMatch[1].toUpperCase();
  const amount = Number(amountMatch[1].replace(/,/g, ""));
  if (!Number.isFinite(amount) || amount <= 0) return null;
  const raw_msisdn = phoneMatch[1].replace(/\D/g, "");
  const ussd_phone = normalizeKenyanPhone(raw_msisdn);
  let customer_phone = raw_msisdn;
  try {
    customer_phone = normalizePhone(raw_msisdn);
  } catch {
    // retain raw digits if unexpected format
  }

  let customer_name = null;
  // Format A (compact Till receipt): "received from 254768196361 JOHN DOE on 31/12/26..."
  const nameAfterPhone = body.match(/from\s+(?:\+?254|0)[\s-]*[17](?:[\s-]*\d){8}\s+([A-Za-z][A-Za-z\s.'-]{1,60}?)(?=\s+(?:on|New|Account|at)\b|\.|,|$)/i);
  // Format B (classic M-Pesa): "received from JOHN DOE 0712345678..."
  const nameBeforePhone = body.match(/from\s+([A-Za-z][A-Za-z\s.'-]{1,60}?)\s+(?:\+?254|0)[\s-]*[17](?:[\s-]*\d){8}/i);
  const picked = (nameAfterPhone && nameAfterPhone[1]) || (nameBeforePhone && nameBeforePhone[1]);
  if (picked) {
    customer_name = picked.replace(/\s+/g, " ").trim().slice(0, 120) || null;
  }

  return {
    trans_id,
    amount,
    raw_msisdn,
    customer_phone,
    ussd_phone,
    customer_name
  };
}

function validateOfferInput(raw, fallbackIndex = 1) {
  const name = String(raw?.name || "").trim();
  const category = String(raw?.category || "").trim().toLowerCase();
  const agentPrice = Number(raw?.agent_price ?? raw?.bingwa_price_kes ?? raw?.price);
  const safaricomPrice = Number(raw?.safaricom_price ?? raw?.safaricom_price_kes ?? raw?.agent_kes ?? 0);
  const timeWindow = String(raw?.time_window || "all_day").trim();
  const simSlot = 1;
  const validity = String(raw?.validity || "").trim().slice(0, 80);
  const ussdCode = normalizeUssdTemplate(raw?.ussd_code || "");
  const active = raw?.active === undefined ? true : Boolean(raw.active);
  const code = String(raw?.code || `BF_${category.toUpperCase()}_${agentPrice}_${fallbackIndex}`)
    .trim()
    .toUpperCase()
    .replace(/[^A-Z0-9_]/g, "_")
    .slice(0, 64);

  if (!name || name.length > 120) throw new Error(`Row ${fallbackIndex}: offer name is required.`);
  if (!["data", "tunukiwa", "sms", "minutes"].includes(category)) {
    throw new Error(`Row ${fallbackIndex}: category must be data, tunukiwa, sms, or minutes.`);
  }
  if (!Number.isFinite(agentPrice) || agentPrice <= 0 || agentPrice > 1000000) {
    throw new Error(`Row ${fallbackIndex}: agent_price must be a positive number.`);
  }
  if (!Number.isFinite(safaricomPrice) || safaricomPrice < 0 || safaricomPrice > 1000000) {
    throw new Error(`Row ${fallbackIndex}: safaricom_price must be zero or positive.`);
  }
  if (!["12am-7pm", "7pm-11pm", "all_day"].includes(timeWindow)) {
    throw new Error(`Row ${fallbackIndex}: time_window must be 12am-7pm, 7pm-11pm, or all_day.`);
  }
  if (!ussdCode || !/^[*0-9#]+$/.test(ussdCode.replaceAll("BF", ""))) {
    throw new Error(`Row ${fallbackIndex}: ussd_code must contain only *, #, digits, and BF.`);
  }

  return {
    code,
    name,
    category,
    agent_price: agentPrice,
    safaricom_price: safaricomPrice,
    price: agentPrice,
    agent_kes: safaricomPrice,
    ussd_code: ussdCode,
    time_window: timeWindow,
    sim: simSlot,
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

async function authenticateRequest(request, env) {
  const auth = request.headers.get("Authorization") || "";
  let token = auth.startsWith("Bearer ") ? auth.slice(7).trim() : "";
  if (!token) {
    token = readCookieValue(request, SESSION_COOKIE_NAME);
  }
  if (!token) return null;

  const deviceSyncToken = getDeviceSyncToken(env);
  if (deviceSyncToken && timingSafeEqual(token, deviceSyncToken)) {
    return { role: "device", deviceId: request.headers.get("X-Device-Id") || "redmi-14c" };
  }

  return verifyJwt(token, env);
}

function hasD1(env) {
  return Boolean(env && env.DB && typeof env.DB.prepare === "function");
}

let coreTablesReady = false;
async function ensureCoreTables(env) {
  if (coreTablesReady || !hasD1(env)) return;
  const ddlStatements = [
    `CREATE TABLE IF NOT EXISTS admin_settings (
       key TEXT PRIMARY KEY,
       value TEXT NOT NULL,
       updated_at TEXT NOT NULL DEFAULT (datetime('now'))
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
     )`,
    `CREATE TABLE IF NOT EXISTS offers (
       id INTEGER PRIMARY KEY AUTOINCREMENT,
       code TEXT NOT NULL UNIQUE,
       name TEXT NOT NULL,
       category TEXT NOT NULL,
       agent_price REAL NOT NULL,
       safaricom_price REAL NOT NULL DEFAULT 0,
       ussd_code TEXT NOT NULL,
       time_window TEXT NOT NULL DEFAULT 'all_day',
       sim INTEGER NOT NULL DEFAULT 1,
       validity TEXT NOT NULL DEFAULT '',
       active INTEGER NOT NULL DEFAULT 1,
       approval_status TEXT NOT NULL DEFAULT 'approved',
       retry_limit INTEGER NOT NULL DEFAULT 2,
       reseller_id INTEGER,
       created_at TEXT NOT NULL DEFAULT (datetime('now')),
       updated_at TEXT NOT NULL DEFAULT (datetime('now'))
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
    `CREATE TABLE IF NOT EXISTS orders (
       id INTEGER PRIMARY KEY AUTOINCREMENT,
       order_reference TEXT NOT NULL UNIQUE,
       trans_id TEXT UNIQUE,
       offer_id INTEGER,
       offer_name TEXT NOT NULL,
       category TEXT NOT NULL DEFAULT 'data',
       customer_phone TEXT NOT NULL,
       customer_name TEXT,
       amount REAL NOT NULL,
       agent_kes REAL NOT NULL DEFAULT 0,
       sim_slot INTEGER NOT NULL DEFAULT 1,
       ussd_code TEXT,
       status TEXT NOT NULL DEFAULT 'queued',
       channel TEXT NOT NULL DEFAULT 'ussd_single_shot',
       sync_state TEXT NOT NULL DEFAULT 'synced',
       retry_count INTEGER NOT NULL DEFAULT 0,
       last_error TEXT,
       source_device TEXT,
       execution_line TEXT,
       ussd_response TEXT,
       created_at TEXT NOT NULL DEFAULT (datetime('now')),
       updated_at TEXT NOT NULL DEFAULT (datetime('now'))
     )`,
    `CREATE TABLE IF NOT EXISTS sync_logs (
       id INTEGER PRIMARY KEY AUTOINCREMENT,
       trans_id TEXT,
       device_id TEXT NOT NULL,
       direction TEXT NOT NULL,
       sync_state TEXT NOT NULL,
       message TEXT,
       execution_line TEXT,
       created_at TEXT NOT NULL DEFAULT (datetime('now'))
     )`,
    `CREATE TABLE IF NOT EXISTS dedup_keys (
       trans_id TEXT PRIMARY KEY,
       source TEXT NOT NULL DEFAULT 'unknown',
       amount REAL,
       customer_phone TEXT,
       first_seen_at TEXT NOT NULL DEFAULT (datetime('now')),
       last_seen_at TEXT NOT NULL DEFAULT (datetime('now')),
       hit_count INTEGER NOT NULL DEFAULT 1
     )`,
    `CREATE TABLE IF NOT EXISTS dedup_transids (
       trans_id TEXT PRIMARY KEY,
       source TEXT NOT NULL DEFAULT 'unknown',
       created_at TEXT NOT NULL DEFAULT (datetime('now'))
     )`
  ];
  await env.DB.batch(ddlStatements.map((sql) => env.DB.prepare(sql)));
  coreTablesReady = true;
  dedupTableReady = true;
}

async function checkD1Status(env) {
  if (!hasD1(env)) {
    return { bound: false, connected: false, binding: "DB", database_name: "scanfordzion_db", error: "env.DB binding missing" };
  }
  try {
    await env.DB.prepare("SELECT 1 AS ok").first();
    await ensureCoreTables(env);
    return { bound: true, connected: true, binding: "DB", database_name: "scanfordzion_db", error: null };
  } catch (err) {
    return {
      bound: true,
      connected: false,
      binding: "DB",
      database_name: "scanfordzion_db",
      error: String(err?.message || "D1 query probe failed").slice(0, 180)
    };
  }
}

let dedupTableReady = false;
async function ensureDedupTable(env) {
  if (dedupTableReady || !hasD1(env)) return;
  try {
    await env.DB.prepare(
      `CREATE TABLE IF NOT EXISTS dedup_keys (
         trans_id TEXT PRIMARY KEY,
         source TEXT NOT NULL DEFAULT 'unknown',
         amount REAL,
         customer_phone TEXT,
         first_seen_at TEXT NOT NULL DEFAULT (datetime('now')),
         last_seen_at TEXT NOT NULL DEFAULT (datetime('now')),
         hit_count INTEGER NOT NULL DEFAULT 1
       )`
    ).run();
    dedupTableReady = true;
  } catch {
    // Non-fatal if D1 schema is read-only or pending migration
  }
}

async function claimDedupKey(env, { transId, source, amount = null, customerPhone = null }) {
  if (!hasD1(env) || !transId) return true;
  await ensureDedupTable(env);
  try {
    const cleanId = String(transId).trim().toUpperCase();
    const res = await env.DB.prepare(
      "INSERT OR IGNORE INTO dedup_keys (trans_id, source, amount, customer_phone) VALUES (?, ?, ?, ?)"
    )
      .bind(cleanId, String(source || "unknown"), amount, customerPhone)
      .run();
    if (res.meta?.changes) return true;
    await env.DB.prepare(
      "UPDATE dedup_keys SET last_seen_at = datetime('now'), hit_count = hit_count + 1 WHERE trans_id = ?"
    )
      .bind(cleanId)
      .run();
    return false;
  } catch {
    // Fall back to orders/c2b_confirmations UNIQUE(trans_id) constraints
    return true;
  }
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

function formatExecutionLine(settings, overrideSim = null) {
  const sim = 1;
  const subId = String(settings?.ussd_execution_line_sub_id || `sub-${sim}`).trim();
  const dialingMsisdn = String(settings?.dialing_msisdn || "0181678731").trim();
  const label = String(settings?.ussd_execution_line_label || `Safaricom KE · ${dialingMsisdn} (SIM ${sim})`).trim();
  return `SIM ${sim} · ${dialingMsisdn} · ${subId} · ${label}`.slice(0, 140);
}

async function loadSettingsMap(env) {
  const out = {
    ...DEFAULT_SETTINGS,
    enterprise_name: getEnterpriseName(env),
    mpesa_till: getMpesaTill(env),
    mpesa_shortcode: getMpesaShortcode(env)
  };
  if (!hasD1(env)) return out;
  const { results } = await env.DB.prepare("SELECT key, value FROM admin_settings").all();
  for (const row of results || []) {
    if (row.key === "admin_password_hash" || row.key === "admin_phone_override") continue;
    if (["master_enabled", "accessibility_fallback_enabled", "aggregator_route_b_enabled", "sms_auto_parse_enabled", "visible_ussd_dialing"].includes(row.key)) {
      out[row.key] = row.value === "true";
    } else if (["preferred_sim_slot", "active_sim_data", "active_sim_tunukiwa", "ussd_execution_line_sim", "wake_lock_seconds", "max_retries", "retry_delay_seconds", "airtime_balance_kes"].includes(row.key)) {
      const n = Number(row.value);
      out[row.key] = Number.isFinite(n) ? n : null;
    } else {
      out[row.key] = row.value;
    }
  }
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
    throw new Error("Daraja credentials (CONSUMER_KEY / CONSUMER_SECRET) are not configured in Worker secrets.");
  }
  const credentials = btoa(`${key}:${secret}`);
  const baseUrl = getDarajaBaseUrl(env);
  const oauthUrl = `${baseUrl}/oauth/v1/generate?grant_type=client_credentials`;
  const response = await fetch(oauthUrl, {
    method: "GET",
    headers: { Authorization: `Basic ${credentials}` }
  });
  const data = await response.json().catch(() => ({}));
  if (!response.ok || !data.access_token) {
    const detail = data.errorMessage || data.error_description || data.error || "Unable to obtain Daraja access token.";
    throw new Error(`Daraja HTTP ${response.status}: ${detail}`);
  }
  return {
    access_token: data.access_token,
    expires_in: data.expires_in || "3599",
    environment: baseUrl.includes("sandbox") ? "sandbox" : "production",
    oauth_url: oauthUrl
  };
}

let offerSchemaCache = null;
async function getOfferSchema(env) {
  if (offerSchemaCache) return offerSchemaCache;
  if (!hasD1(env)) {
    return { priceCol: "agent_price", safaricomCol: "safaricom_price", simCol: "sim", hasApproval: true, hasRetryLimit: true, hasValidity: true, hasActive: true, cols: new Set() };
  }
  const { results } = await env.DB.prepare("PRAGMA table_info(offers)").all();
  const cols = new Set((results || []).map((r) => String(r.name || "").toLowerCase()));
  offerSchemaCache = {
    priceCol: cols.has("agent_price") ? "agent_price" : "price",
    safaricomCol: cols.has("safaricom_price") ? "safaricom_price" : "agent_kes",
    simCol: cols.has("sim") ? "sim" : "sim_slot",
    hasApproval: cols.has("approval_status"),
    hasRetryLimit: cols.has("retry_limit"),
    hasValidity: cols.has("validity"),
    hasActive: cols.has("active"),
    cols
  };
  return offerSchemaCache;
}

function mapOfferRow(row) {
  if (!row) return null;
  const agentPrice = Number(row.agent_price ?? row.bingwa_price_kes ?? row.price ?? 0);
  const safaricomPrice = Number(row.safaricom_price ?? row.safaricom_price_kes ?? row.agent_kes ?? 0);
  const simVal = 1;
  const activeVal = row.active === undefined ? true : (row.active === 1 || row.active === true || row.active === "1");
  return {
    id: row.id,
    code: String(row.code || "").trim(),
    name: String(row.name || "").trim(),
    category: String(row.category || "data").trim().toLowerCase(),
    agent_price: agentPrice,
    safaricom_price: safaricomPrice,
    bingwa_price_kes: agentPrice,
    safaricom_price_kes: safaricomPrice,
    price: agentPrice,
    agent_kes: safaricomPrice,
    ussd_code: normalizeUssdTemplate(row.ussd_code || ""),
    time_window: String(row.time_window || "all_day").trim(),
    sim: simVal,
    sim_slot: simVal,
    validity: String(row.validity || "").trim(),
    retry_limit: Math.max(0, Math.min(5, Number(row.retry_limit ?? 2))),
    active: activeVal,
    approval_status: row.approval_status || "approved"
  };
}

async function matchOfferByAmount(env, amount) {
  if (!hasD1(env)) return null;
  const s = await getOfferSchema(env);
  const activeWindow = getCurrentEatWindow();
  const activeCond = s.hasActive ? "active = 1" : "1 = 1";
  const approvalCond = s.hasApproval ? "AND approval_status = 'approved'" : "";
  const row = await env.DB.prepare(
    `SELECT * FROM offers
     WHERE ${activeCond} ${approvalCond} AND ABS(${s.priceCol} - ?) < 0.01
       AND (time_window = ? OR time_window = 'all_day')
     ORDER BY CASE WHEN time_window = ? THEN 0 ELSE 1 END
     LIMIT 1`
  )
    .bind(Number(amount), activeWindow, activeWindow)
    .first();
  if (row) return mapOfferRow(row);
  // Fallback ignoring window if exact unique amount matches an active offer (primary agent_price)
  const anyRow = await env.DB.prepare(
    `SELECT * FROM offers WHERE ${activeCond} ${approvalCond} AND ABS(${s.priceCol} - ?) < 0.01 LIMIT 1`
  )
    .bind(Number(amount))
    .first();
  if (anyRow) return mapOfferRow(anyRow);
  // Secondary match against safaricom_price when > 0 and no primary agent_price match exists
  const secRow = await env.DB.prepare(
    `SELECT * FROM offers
     WHERE ${activeCond} ${approvalCond} AND COALESCE(${s.safaricomCol}, 0) > 0 AND ABS(${s.safaricomCol} - ?) < 0.01
     ORDER BY CASE WHEN time_window = ? THEN 0 WHEN time_window = 'all_day' THEN 1 ELSE 2 END
     LIMIT 1`
  )
    .bind(Number(amount), activeWindow)
    .first();
  return secRow ? mapOfferRow(secRow) : null;
}

async function handleApi(request, env, url) {
  const path = url.pathname;
  const method = request.method;

  if (method === "OPTIONS") {
    return new Response(null, { status: 204, headers: getCorsHeaders(request, env) });
  }

  // Health
  if (path === "/health" && method === "GET") {
    const d1 = await checkD1Status(env);
    let masterEnabled = true;
    let schemaReady = false;
    if (d1.connected) {
      try {
        const val = await getSetting(env, "master_enabled");
        if (val !== null) masterEnabled = val === "true";
        schemaReady = true;
      } catch {
        // schema may not be migrated yet
      }
    }
    return jsonResponse(request, env, {
      status: "OK",
      enterprise: getEnterpriseName(env),
      till: getMpesaTill(env),
      shortcode: getMpesaShortcode(env),
      d1_bound: d1.bound,
      d1_connected: d1.connected,
      d1_binding: d1.binding,
      d1_database: d1.database_name,
      d1_schema_ready: schemaReady,
      d1_error: d1.error,
      storage_layer: d1.connected ? "d1_connected" : d1.bound ? "d1_bound_error" : "no_d1",
      master_enabled: masterEnabled,
      active_window: getCurrentEatWindow(),
      daraja_configured: isDarajaConfigured(env),
      passkey_configured: Boolean(getMpesaPasskey(env)),
      jwt_configured: Boolean(getEnvString(env, "JWT_SECRET"))
    });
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
      { "Set-Cookie": buildSessionCookie(token) }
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
      { "Set-Cookie": buildSessionCookie(token) }
    );
  }

  if (path === "/api/admin/logout" && method === "POST") {
    return jsonResponse(
      request,
      env,
      { status: "OK", message: "Signed out." },
      200,
      { "Set-Cookie": buildClearSessionCookie() }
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

      // Persistent Path A/B TransID deduplication in D1
      const isNewDedup = await claimDedupKey(env, { transId, source: "daraja_c2b", amount, customerPhone: msisdn });

      // Idempotent insert by unique trans_id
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

      if (!isNewDedup || !insertC2b.meta?.changes) {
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
      const execLine = formatExecutionLine(settings, matched ? matched.sim_slot : settings.ussd_execution_line_sim);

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
          matched ? matched.sim_slot : 1,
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
  if (path === "/api/device/offers" && method === "GET") {
    if (!isDeviceOrAdmin) return sendError(request, env, 403, "Device or admin access required.");
    if (!hasD1(env)) return sendError(request, env, 503, "D1 database not bound.");
    const s = await getOfferSchema(env);
    const { results } = await env.DB.prepare(
      `SELECT * FROM offers ORDER BY category ASC, ${s.priceCol} ASC`
    ).all();
    return jsonResponse(request, env, {
      status: "OK",
      source: "d1",
      d1_database: "scanfordzion_db",
      offers: (results || []).map(mapOfferRow)
    });
  }

  if (path === "/api/device/orders" && method === "GET") {
    if (!isDeviceOrAdmin) return sendError(request, env, 403, "Device or admin access required.");
    if (!hasD1(env)) return jsonResponse(request, env, { status: "OK", orders: [] });
    const { results } = await env.DB.prepare(
      "SELECT * FROM orders WHERE status = 'queued' ORDER BY created_at ASC LIMIT 50"
    ).all();
    return jsonResponse(request, env, { status: "OK", orders: results || [] });
  }

  if (path === "/api/device/airtime" && method === "GET") {
    if (!isDeviceOrAdmin) return sendError(request, env, 403, "Device or admin access required.");
    const settings = await loadSettingsMap(env);
    return jsonResponse(request, env, {
      status: "OK",
      airtime_balance_kes: typeof settings.airtime_balance_kes === "number" ? settings.airtime_balance_kes : null,
      airtime_last_checked_at: settings.airtime_last_checked_at || null,
      airtime_balance_source: settings.airtime_balance_source || null
    });
  }

  if (path === "/api/device/airtime" && method === "POST") {
    if (!isDeviceOrAdmin) return sendError(request, env, 403, "Device or admin access required.");
    if (!hasD1(env)) return sendError(request, env, 503, "D1 database not bound.");
    const body = await readJson(request);
    const bal = Number(body.balance_kes);
    if (!Number.isFinite(bal) || bal < 0 || bal > 10000000) {
      return sendError(request, env, 400, "Enter a valid non-negative airtime balance.");
    }
    const incomingIso = typeof body.checked_at === "string" && Number.isFinite(Date.parse(body.checked_at))
      ? new Date(Date.parse(body.checked_at)).toISOString()
      : new Date().toISOString();
    const incomingSource = String(body.source || "ussd_144").trim().slice(0, 40);
    const existingTsRaw = await getSetting(env, "airtime_last_checked_at");
    const existingMs = existingTsRaw ? Date.parse(existingTsRaw) || 0 : 0;
    const incomingMs = Date.parse(incomingIso) || 0;

    if (incomingMs >= existingMs || existingMs === 0) {
      const normalizedBal = bal.toFixed(2);
      await setSetting(env, "airtime_balance_kes", normalizedBal);
      await setSetting(env, "airtime_last_checked_at", incomingIso);
      await setSetting(env, "airtime_balance_source", incomingSource);
      await logSyncEvent(env, {
        deviceId: String(body.device_id || user.deviceId || "android-app").slice(0, 80),
        direction: "device_to_d1",
        syncState: "synced",
        message: `Airtime balance updated to KSh ${normalizedBal} (${incomingSource})`
      });
      return jsonResponse(request, env, {
        status: "OK",
        airtime_balance_kes: Number(normalizedBal),
        airtime_last_checked_at: incomingIso,
        airtime_balance_source: incomingSource,
        updated: true
      });
    }

    const currentBalRaw = await getSetting(env, "airtime_balance_kes");
    const currentSrc = await getSetting(env, "airtime_balance_source");
    return jsonResponse(request, env, {
      status: "OK",
      airtime_balance_kes: currentBalRaw !== null && Number.isFinite(Number(currentBalRaw)) ? Number(currentBalRaw) : null,
      airtime_last_checked_at: existingTsRaw,
      airtime_balance_source: currentSrc || null,
      updated: false
    });
  }

  if (path === "/api/device/orders/status" && method === "POST") {
    if (!isDeviceOrAdmin) return sendError(request, env, 403, "Device or admin access required.");
    if (!hasD1(env)) return sendError(request, env, 503, "D1 database not bound.");
    const body = await readJson(request);
    const transId = String(body.trans_id || "").trim().toUpperCase();
    if (!transId) return sendError(request, env, 400, "trans_id is required.");

    const validChannel = ["ussd_single_shot", "accessibility_fallback", "aggregator_route_b", "action_call_fallback", "manual"].includes(body.channel)
      ? body.channel
      : "accessibility_fallback";
    const dbChannel = validChannel === "action_call_fallback" ? "ussd_single_shot" : validChannel;
    const responseText = body.response_text || body.ussd_response ? String(body.response_text || body.ussd_response).slice(0, 400) : "";
    const rawError = body.last_error ? String(body.last_error).slice(0, 300) : "";
    const validStatus = enforceStrictFulfillmentStatus(body.status, validChannel, responseText, rawError);
    const storedError = validStatus === "fulfilled"
      ? null
      : (rawError || responseText || (validStatus === "manual_review" ? "Unconfirmed USSD session — needs review" : null));
    const settingsMap = await loadSettingsMap(env);
    const execLine = String(body.execution_line || formatExecutionLine(settingsMap, 1)).slice(0, 140);
    const deviceId = String(body.device_id || user.deviceId || "redmi-14c").slice(0, 80);

    let result;
    try {
      result = await env.DB.prepare(
        `UPDATE orders
         SET status = CASE
               WHEN status = 'fulfilled' AND ? = 'dialing' THEN status
               ELSE ?
             END,
             channel = ?,
             last_error = ?,
             ussd_response = COALESCE(NULLIF(?, ''), ussd_response),
             execution_line = COALESCE(?, execution_line),
             sync_state = 'synced',
             updated_at = datetime('now')
         WHERE trans_id = ?`
      )
        .bind(validStatus, validStatus, dbChannel, storedError, responseText, execLine, transId)
        .run();
    } catch {
      result = await env.DB.prepare(
        `UPDATE orders
         SET status = CASE
               WHEN status = 'fulfilled' AND ? = 'dialing' THEN status
               ELSE ?
             END,
             channel = ?,
             last_error = ?,
             execution_line = COALESCE(?, execution_line),
             sync_state = 'synced',
             updated_at = datetime('now')
         WHERE trans_id = ?`
      )
        .bind(validStatus, validStatus, dbChannel, storedError, execLine, transId)
        .run();
    }

    await logSyncEvent(env, {
      transId,
      deviceId,
      direction: "device_to_d1",
      syncState: validStatus === "failed" ? "failed" : validStatus === "manual_review" ? "pending_sync" : "synced",
      executionLine: execLine,
      message: `Status update ${transId} -> ${validStatus}${storedError ? `: ${storedError}` : ""}`
    });

    return jsonResponse(request, env, {
      status: "OK",
      trans_id: transId,
      order_status: validStatus,
      updated: Number(result?.meta?.changes || 0)
    });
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
    const syncedIds = [];
    const rejectedIds = [];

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
          rejectedIds.push(transId);
          continue;
        }
        const matchedRow = item.offer_id
          ? await env.DB.prepare("SELECT * FROM offers WHERE id = ? LIMIT 1").bind(Number(item.offer_id)).first()
          : null;
        const matched = matchedRow ? mapOfferRow(matchedRow) : await matchOfferByAmount(env, amount);

        const validChannel = ["ussd_single_shot", "accessibility_fallback", "aggregator_route_b", "action_call_fallback", "manual"].includes(item.channel)
          ? item.channel
          : "ussd_single_shot";
        const ussdResponse = item.ussd_response ? String(item.ussd_response).slice(0, 400) : "";
        const rawError = item.last_error ? String(item.last_error).slice(0, 300) : "";
        const validStatus = enforceStrictFulfillmentStatus(item.status, validChannel, ussdResponse, rawError);
        const dbChannel = validChannel === "action_call_fallback" ? "ussd_single_shot" : validChannel;

        const itemSim = 1;
        const settingsMap = await loadSettingsMap(env);
        const execLine = String(item.execution_line || formatExecutionLine(settingsMap, itemSim)).slice(0, 120);

        const isNewDedup = await claimDedupKey(env, { transId, source: `device_${deviceId}`, amount, customerPhone: msisdn });
        const ussdDial = item.ussd_code
          ? expandUssd(item.ussd_code, msisdn)
          : (matched ? expandUssd(matched.ussd_code, msisdn) : null);
        const storedError = validStatus === "fulfilled"
          ? null
          : (rawError || ussdResponse || (validStatus === "manual_review" ? "Unconfirmed USSD session — needs review" : null));

        let res;
        try {
          res = await env.DB.prepare(
            `INSERT OR IGNORE INTO orders
             (order_reference, trans_id, offer_id, offer_name, category, customer_phone, customer_name, amount, agent_kes, sim_slot, ussd_code, status, channel, sync_state, last_error, source_device, execution_line, ussd_response)
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'synced', ?, ?, ?, ?)`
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
              matched ? matched.safaricom_price : Number(item.safaricom_price ?? item.safaricom_price_kes ?? item.agent_kes ?? 0),
              itemSim,
              ussdDial || null,
              validStatus,
              dbChannel,
              storedError,
              deviceId,
              execLine,
              ussdResponse || null
            )
            .run();
        } catch {
          res = await env.DB.prepare(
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
              matched ? matched.safaricom_price : Number(item.safaricom_price ?? item.safaricom_price_kes ?? item.agent_kes ?? 0),
              itemSim,
              ussdDial || null,
              validStatus,
              dbChannel,
              storedError,
              deviceId,
              execLine
            )
            .run();
        }

        if (isNewDedup && res.meta?.changes) {
          synced += 1;
          syncedIds.push(transId);
          await logSyncEvent(env, {
            transId,
            deviceId,
            direction: "device_to_d1",
            syncState: validStatus === "failed" ? "failed" : validStatus === "manual_review" ? "pending_sync" : "synced",
            executionLine: execLine,
            message: `Synced order ${transId} (${validStatus}) via ${execLine}`
          });
        } else {
          if (["fulfilled", "failed", "dialing", "manual_review"].includes(validStatus)) {
            try {
              await env.DB.prepare(
                `UPDATE orders
                 SET status = CASE
                       WHEN status = 'fulfilled' AND ? = 'fulfilled' THEN status
                       WHEN status = 'fulfilled' AND ? IN ('failed', 'manual_review') THEN ?
                       ELSE ?
                     END,
                     channel = ?,
                     last_error = ?,
                     ussd_response = COALESCE(NULLIF(?, ''), ussd_response),
                     ussd_code = COALESCE(?, ussd_code),
                     execution_line = COALESCE(?, execution_line),
                     sync_state = 'synced',
                     updated_at = datetime('now')
                 WHERE trans_id = ?`
              )
                .bind(
                  validStatus,
                  validStatus,
                  validStatus,
                  validStatus,
                  dbChannel,
                  storedError,
                  ussdResponse,
                  ussdDial || null,
                  execLine,
                  transId
                )
                .run();
            } catch {
              await env.DB.prepare(
                `UPDATE orders
                 SET status = CASE
                       WHEN status = 'fulfilled' AND ? = 'fulfilled' THEN status
                       WHEN status = 'fulfilled' AND ? IN ('failed', 'manual_review') THEN ?
                       ELSE ?
                     END,
                     channel = ?,
                     last_error = ?,
                     ussd_code = COALESCE(?, ussd_code),
                     execution_line = COALESCE(?, execution_line),
                     sync_state = 'synced',
                     updated_at = datetime('now')
                 WHERE trans_id = ?`
              )
                .bind(
                  validStatus,
                  validStatus,
                  validStatus,
                  validStatus,
                  dbChannel,
                  storedError,
                  ussdDial || null,
                  execLine,
                  transId
                )
                .run();
            }
          }
          duplicates += 1;
          syncedIds.push(transId);
          await logSyncEvent(env, {
            transId,
            deviceId,
            direction: "device_to_d1",
            syncState: "duplicate_ignored",
            executionLine: execLine,
            message: `Duplicate TransID ${transId} deduped (strict status: ${validStatus})`
          });
        }
      } catch {
        failed += 1;
        if (item?.trans_id) rejectedIds.push(String(item.trans_id).trim().toUpperCase());
      }
    }

    return jsonResponse(request, env, { status: "OK", synced, duplicates, failed, synced_ids: syncedIds, rejected_ids: rejectedIds, device_id: deviceId });
  }

  // Raw M-Pesa SMS intake endpoint (compact Till receipt parser + D1 TransID dedup)
  if (path === "/api/device/sms-intake" && method === "POST") {
    if (!isDeviceOrAdmin) return sendError(request, env, 403, "Device or admin access required.");
    if (!hasD1(env)) return sendError(request, env, 503, "D1 database not bound.");
    const body = await readJson(request);
    const parsed = parseMpesaSmsText(body.sms_body || body.text || "");
    if (!parsed) return sendError(request, env, 400, "Could not parse valid M-Pesa receipt SMS.");
    const isNew = await claimDedupKey(env, {
      transId: parsed.trans_id,
      source: "sms_intake",
      amount: parsed.amount,
      customerPhone: parsed.customer_phone
    });
    if (!isNew) {
      return jsonResponse(request, env, { status: "OK", duplicate: true, parsed });
    }
    const matched = await matchOfferByAmount(env, parsed.amount);
    const settingsMap = await loadSettingsMap(env);
    const execSim = 1;
    const execLine = formatExecutionLine(settingsMap, execSim);
    const ussdExpanded = matched ? expandUssd(matched.ussd_code, parsed.ussd_phone) : null;
    await env.DB.prepare(
      `INSERT OR IGNORE INTO orders
       (order_reference, trans_id, offer_id, offer_name, category, customer_phone, customer_name, amount, agent_kes, sim_slot, ussd_code, status, channel, sync_state, source_device, execution_line)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'ussd_single_shot', 'synced', 'sms_intake', ?)`
    )
      .bind(
        `SMS-${parsed.trans_id}`,
        parsed.trans_id,
        matched ? matched.id : null,
        matched ? matched.name : `Unmatched KSh ${parsed.amount}`,
        matched ? matched.category : "data",
        parsed.customer_phone,
        parsed.customer_name,
        parsed.amount,
        matched ? matched.agent_kes : 0,
        execSim,
        ussdExpanded,
        matched ? "queued" : "manual_review",
        execLine
      )
      .run();
    return jsonResponse(request, env, { status: "OK", duplicate: false, parsed, matched_offer: matched ? matched.name : null, ussd: ussdExpanded }, 201);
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

  // Offers (available to admin & reseller) — strictly from D1 scanfordzion_db
  if (path === "/api/offers" && method === "GET") {
    const category = url.searchParams.get("category");
    const windowFilter = url.searchParams.get("window");
    if (!hasD1(env)) {
      return jsonResponse(request, env, {
        status: "OK",
        d1_bound: false,
        source: "none",
        offers: []
      });
    }
    const s = await getOfferSchema(env);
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
    const { results } = await env.DB.prepare(`SELECT * FROM offers ${whereSql} ORDER BY category ASC, ${s.priceCol} ASC`).bind(...params).all();
    return jsonResponse(request, env, {
      status: "OK",
      d1_bound: true,
      d1_database: "scanfordzion_db",
      source: "d1",
      offers: (results || []).map(mapOfferRow)
    });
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
    const allowedBool = ["master_enabled", "accessibility_fallback_enabled", "aggregator_route_b_enabled", "sms_auto_parse_enabled", "visible_ussd_dialing"];
    const allowedNum = ["preferred_sim_slot", "active_sim_data", "active_sim_tunukiwa", "ussd_execution_line_sim", "wake_lock_seconds", "max_retries", "retry_delay_seconds"];
    const allowedStr = ["dialing_msisdn", "ussd_execution_line_sub_id", "ussd_execution_line_label"];

    for (const key of allowedBool) {
      if (typeof body[key] === "boolean") {
        await setSetting(env, key, body[key] ? "true" : "false");
      }
    }
    for (const key of allowedNum) {
      if (body[key] !== undefined && Number.isFinite(Number(body[key]))) {
        let val = Number(body[key]);
        if (["preferred_sim_slot", "active_sim_data", "active_sim_tunukiwa", "ussd_execution_line_sim"].includes(key)) val = 1;
        else if (key === "wake_lock_seconds") val = Math.max(10, Math.min(60, Math.round(val)));
        else if (key === "max_retries") val = Math.max(0, Math.min(5, Math.round(val)));
        else if (key === "retry_delay_seconds") val = Math.max(2, Math.min(30, Math.round(val)));
        await setSetting(env, key, val);
      }
    }
    for (const key of allowedStr) {
      if (typeof body[key] === "string" && body[key].trim()) {
        await setSetting(env, key, body[key].trim().slice(0, 80));
      }
    }
    const settings = await loadSettingsMap(env);
    await logSyncEvent(env, {
      deviceId: "admin-console",
      direction: "admin_action",
      syncState: "synced",
      executionLine: formatExecutionLine(settings),
      message: `Updated settings: ${Object.keys(body).join(", ")}`
    });
    return jsonResponse(request, env, { status: "OK", settings });
  }

  if (path === "/api/admin/daraja-check" && method === "GET") {
    try {
      const tokenInfo = await getDarajaAccessToken(env);
      return jsonResponse(request, env, {
        status: "OK",
        token_status: "active",
        environment: tokenInfo.environment,
        expires_in: tokenInfo.expires_in,
        oauth_url: tokenInfo.oauth_url,
        message: `Daraja OAuth token active (${tokenInfo.environment}, expires in ${tokenInfo.expires_in}s).`
      });
    } catch (err) {
      return sendError(request, env, 400, err.message);
    }
  }

  if (path === "/api/admin/orders/clear" && method === "POST") {
    if (!hasD1(env)) return sendError(request, env, 503, "D1 database not bound.");
    const body = await readJson(request);
    const scope = String(body?.scope || "").trim().toLowerCase();
    let sql = "";
    let label = "";
    if (scope === "queued") {
      sql = "DELETE FROM orders WHERE status IN ('queued', 'dialing')";
      label = "queued/pending";
    } else if (scope === "failed_review") {
      sql = "DELETE FROM orders WHERE status IN ('failed', 'manual_review')";
      label = "failed/needs review";
    } else {
      return sendError(request, env, 400, "Invalid clear scope. Use 'queued' or 'failed_review'.");
    }
    const result = await env.DB.prepare(sql).run();
    const removed = Number(result?.meta?.changes || 0);
    await logSyncEvent(env, {
      deviceId: "admin-console",
      direction: "admin_action",
      syncState: "synced",
      message: `Cleared ${removed} ${label} order row(s) from D1`
    });
    return jsonResponse(request, env, { status: "OK", scope, removed });
  }

  if (path === "/api/admin/overview" && method === "GET") {
    const d1 = await checkD1Status(env);
    const settings = await loadSettingsMap(env);
    let summary = { total_orders: 0, fulfilled: 0, queued: 0, failed: 0, manual_review: 0, revenue_kes: 0, agent_cost_kes: 0, airtime_used_today_kes: 0, profit_kes: 0, synced_count: 0, local_pending: 0 };
    let recentOrders = [];
    let offerCount = 0;
    if (d1.connected) {
      const agg = await env.DB.prepare(
        `SELECT
           COUNT(*) AS total_orders,
           SUM(CASE WHEN status = 'fulfilled' THEN 1 ELSE 0 END) AS fulfilled,
           SUM(CASE WHEN status = 'queued' THEN 1 ELSE 0 END) AS queued,
           SUM(CASE WHEN status = 'failed' THEN 1 ELSE 0 END) AS failed,
           SUM(CASE WHEN status = 'manual_review' THEN 1 ELSE 0 END) AS manual_review,
           SUM(CASE WHEN status = 'fulfilled' THEN amount ELSE 0 END) AS revenue_kes,
           SUM(CASE WHEN status = 'fulfilled' THEN agent_kes ELSE 0 END) AS agent_cost_kes,
           SUM(CASE WHEN status = 'fulfilled'
                      AND channel != 'action_call_fallback'
                      AND COALESCE(trans_id, '') NOT LIKE 'TEST_%'
                      AND COALESCE(source_device, '') NOT IN ('local_preview', 'seed', 'test')
                      AND LOWER(COALESCE(last_error, '')) NOT LIKE '%invalid choice%'
                      AND LOWER(COALESCE(last_error, '')) NOT LIKE '%code=-1%'
                      AND LOWER(COALESCE(last_error, '')) NOT LIKE '%silent code=-1%'
                      AND date(created_at, '+3 hours') = date('now', '+3 hours')
                 THEN COALESCE(agent_kes, 0) ELSE 0 END) AS airtime_used_today_kes,
           SUM(CASE WHEN sync_state = 'synced' THEN 1 ELSE 0 END) AS synced_count,
           SUM(CASE WHEN sync_state IN ('local_only', 'pending_sync') THEN 1 ELSE 0 END) AS local_pending
         FROM orders`
      ).first();
      if (agg) {
        const rev = Number(agg.revenue_kes || 0);
        const cost = Number(agg.agent_cost_kes || 0);
        summary = {
          total_orders: Number(agg.total_orders || 0),
          fulfilled: Number(agg.fulfilled || 0),
          queued: Number(agg.queued || 0),
          failed: Number(agg.failed || 0),
          manual_review: Number(agg.manual_review || 0),
          revenue_kes: rev,
          agent_cost_kes: cost,
          airtime_used_today_kes: Number(agg.airtime_used_today_kes || 0),
          profit_kes: Math.max(0, rev - cost),
          synced_count: Number(agg.synced_count || 0),
          local_pending: Number(agg.local_pending || 0)
        };
      }
      const { results } = await env.DB.prepare("SELECT * FROM orders ORDER BY created_at DESC LIMIT 8").all();
      recentOrders = results || [];
      const oc = await env.DB.prepare("SELECT COUNT(*) AS cnt FROM offers").first();
      if (oc) offerCount = Number(oc.cnt || 0);
    }
    return jsonResponse(request, env, {
      status: "OK",
      enterprise: settings.enterprise_name,
      till: settings.mpesa_till,
      shortcode: settings.mpesa_shortcode,
      active_window: getCurrentEatWindow(),
      d1_bound: d1.bound,
      d1_connected: d1.connected,
      d1_binding: d1.binding,
      d1_database: d1.database_name,
      d1_error: d1.error,
      storage_layer: d1.connected ? "d1_connected" : d1.bound ? "d1_bound_error" : "no_d1",
      daraja_configured: isDarajaConfigured(env),
      passkey_configured: Boolean(getMpesaPasskey(env)),
      offer_count: offerCount,
      airtime_balance_kes: typeof settings.airtime_balance_kes === "number" ? settings.airtime_balance_kes : null,
      airtime_last_checked_at: settings.airtime_last_checked_at || null,
      airtime_balance_source: settings.airtime_balance_source || null,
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
    const localDialPhone = normalizeKenyanPhone(body.customer_phone);
    if (!localDialPhone) {
      return sendError(request, env, 400, "Enter a valid Kenyan phone number (2547..., 2541..., 07..., or 01...).");
    }
    let msisdn;
    try {
      msisdn = normalizePhone(localDialPhone);
    } catch (err) {
      return sendError(request, env, 400, err.message);
    }
    const offerRow = await env.DB.prepare("SELECT * FROM offers WHERE id = ? LIMIT 1").bind(Number(body.offer_id)).first();
    if (!offerRow) return sendError(request, env, 404, "Selected offer not found.");
    const offer = mapOfferRow(offerRow);
    const transId = String(body.trans_id || `QBF${Date.now().toString(36).toUpperCase()}`).trim().toUpperCase();
    const expanded = expandUssd(offer.ussd_code, localDialPhone);
    if (!expanded || /\bBF\b/.test(expanded)) {
      return sendError(request, env, 400, "Could not expand BF USSD code with customer MSISDN.");
    }
    const settings = await loadSettingsMap(env);
    const execSim = 1;
    const execLine = String(body.execution_line || formatExecutionLine(settings, execSim)).slice(0, 120);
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
        offer.agent_price,
        offer.safaricom_price,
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

  if (path === "/api/admin/offers/import" && method === "POST") {
    if (!hasD1(env)) return sendError(request, env, 503, "D1 database not bound.");
    const s = await getOfferSchema(env);
    const body = await readJson(request);
    const list = Array.isArray(body) ? body : body.offers;
    if (!Array.isArray(list) || list.length === 0 || list.length > 200) {
      return sendError(request, env, 400, "Provide a JSON array containing 1 to 200 offers.");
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
        const key = `${item.agent_price}|${item.time_window}`;
        if (activeKeys.has(key)) {
          return sendError(request, env, 409, `Duplicate active agent_price/window (${item.agent_price} KES · ${item.time_window}) in import.`);
        }
        activeKeys.add(key);
      }
      validated.push(item);
    }

    const cols = ["code", "name", "category", s.priceCol, s.safaricomCol, "ussd_code", "time_window", s.simCol];
    const updates = [
      "name = excluded.name",
      "category = excluded.category",
      `${s.priceCol} = excluded.${s.priceCol}`,
      `${s.safaricomCol} = excluded.${s.safaricomCol}`,
      "ussd_code = excluded.ussd_code",
      "time_window = excluded.time_window",
      `${s.simCol} = excluded.${s.simCol}`
    ];
    if (s.hasValidity) { cols.push("validity"); updates.push("validity = excluded.validity"); }
    if (s.hasActive) { cols.push("active"); updates.push("active = excluded.active"); }
    if (s.hasRetryLimit) { cols.push("retry_limit"); updates.push("retry_limit = excluded.retry_limit"); }
    if (s.hasApproval) { cols.push("approval_status"); }
    const placeholders = cols.map(() => "?").join(", ");

    const statements = validated.map((item) => {
      const vals = [item.code, item.name, item.category, item.agent_price, item.safaricom_price, item.ussd_code, item.time_window, item.sim];
      if (s.hasValidity) vals.push(item.validity);
      if (s.hasActive) vals.push(item.active ? 1 : 0);
      if (s.hasRetryLimit) vals.push(Math.max(0, Math.min(5, Number(item.retry_limit ?? 2))));
      if (s.hasApproval) vals.push("approved");
      return env.DB.prepare(
        `INSERT INTO offers (${cols.join(", ")}) VALUES (${placeholders})
         ON CONFLICT(code) DO UPDATE SET ${updates.join(", ")}`
      ).bind(...vals);
    });
    await env.DB.batch(statements);
    await logSyncEvent(env, {
      deviceId: "admin-console",
      direction: "admin_action",
      syncState: "synced",
      message: `Imported ${validated.length} offers into D1 (BF kept verbatim)`
    });
    const { results } = await env.DB.prepare(`SELECT * FROM offers ORDER BY category ASC, ${s.priceCol} ASC`).all();
    return jsonResponse(request, env, {
      status: "OK",
      imported: validated.length,
      offers: (results || []).map(mapOfferRow)
    });
  }

  if (path === "/api/admin/offers/reset-seed" && method === "POST") {
    return sendError(
      request,
      env,
      410,
      "Seed reset is permanently disabled. Cloudflare D1 (scanfordzion_db) is the single source of truth."
    );
  }

  if (path === "/api/admin/offers" && method === "POST") {
    if (!hasD1(env)) return sendError(request, env, 503, "D1 database not bound.");
    const s = await getOfferSchema(env);
    const body = await readJson(request);
    let item;
    try {
      item = validateOfferInput(body, 1);
    } catch (err) {
      return sendError(request, env, 400, err.message);
    }
    const retryLimit = Math.max(0, Math.min(5, Number(body.retry_limit ?? 2) || 2));
    const cols = ["code", "name", "category", s.priceCol, s.safaricomCol, "ussd_code", "time_window", s.simCol];
    const vals = [item.code, item.name, item.category, item.agent_price, item.safaricom_price, item.ussd_code, item.time_window, item.sim];
    if (s.hasValidity) { cols.push("validity"); vals.push(item.validity); }
    if (s.hasActive) { cols.push("active"); vals.push(item.active ? 1 : 0); }
    if (s.hasApproval) { cols.push("approval_status"); vals.push("approved"); }
    if (s.hasRetryLimit) { cols.push("retry_limit"); vals.push(retryLimit); }
    try {
      const res = await env.DB.prepare(
        `INSERT INTO offers (${cols.join(", ")}) VALUES (${cols.map(() => "?").join(", ")})`
      )
        .bind(...vals)
        .run();
      const created = await env.DB.prepare("SELECT * FROM offers WHERE id = ? LIMIT 1").bind(res.meta?.last_row_id).first();
      return jsonResponse(request, env, { status: "OK", offer: mapOfferRow(created) }, 201);
    } catch {
      return sendError(request, env, 409, "Offer code or active price/window already exists.");
    }
  }

  if (path === "/api/admin/offers/transfer" && method === "POST") {
    if (!hasD1(env)) return sendError(request, env, 503, "D1 database not bound.");
    const s = await getOfferSchema(env);
    const body = await readJson(request);
    const targetSim = 1;
    const category = String(body.category || "all").toLowerCase();
    const res = category !== "all" && ["data", "tunukiwa", "sms", "minutes"].includes(category)
      ? await env.DB.prepare(`UPDATE offers SET ${s.simCol} = ?, updated_at = datetime('now') WHERE category = ?`).bind(targetSim, category).run()
      : await env.DB.prepare(`UPDATE offers SET ${s.simCol} = ?, updated_at = datetime('now')`).bind(targetSim).run();
    const settings = await loadSettingsMap(env);
    await logSyncEvent(env, {
      deviceId: "admin-console",
      direction: "admin_action",
      syncState: "synced",
      executionLine: formatExecutionLine(settings, targetSim),
      message: `Transferred ${category} offers to SIM ${targetSim}`
    });
    const { results } = await env.DB.prepare(`SELECT * FROM offers ORDER BY category ASC, ${s.priceCol} ASC`).all();
    return jsonResponse(request, env, {
      status: "OK",
      updated: res.meta?.changes || 0,
      offers: (results || []).map(mapOfferRow)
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
    const s = await getOfferSchema(env);
    const id = Number(offerPatchMatch[1]);
    const body = await readJson(request);
    const existingRow = await env.DB.prepare("SELECT * FROM offers WHERE id = ? LIMIT 1").bind(id).first();
    if (!existingRow) return sendError(request, env, 404, "Offer not found.");
    const existing = mapOfferRow(existingRow);
    const newName = typeof body.name === "string" && body.name.trim() ? body.name.trim() : existing.name;
    const rawAgentPrice = body.agent_price ?? body.bingwa_price_kes ?? body.price;
    const rawSafaricomPrice = body.safaricom_price ?? body.safaricom_price_kes ?? body.agent_kes;
    const newAgentPrice = rawAgentPrice !== undefined ? Number(rawAgentPrice) : existing.agent_price;
    const newSafaricomPrice = rawSafaricomPrice !== undefined ? Number(rawSafaricomPrice) : existing.safaricom_price;
    const newWindow = ["12am-7pm", "7pm-11pm", "all_day"].includes(body.time_window) ? body.time_window : existing.time_window;
    const rawSim = body.sim ?? body.sim_slot;
    const newSim = Number(rawSim) === 2 ? 2 : Number(rawSim) === 1 ? 1 : existing.sim;
    const newActive = typeof body.active === "boolean" ? (body.active ? 1 : 0) : (existing.active ? 1 : 0);
    const newUssd = typeof body.ussd_code === "string" && body.ussd_code.trim() ? normalizeUssdTemplate(body.ussd_code) : existing.ussd_code;
    const newRetry = body.retry_limit !== undefined ? Math.max(0, Math.min(5, Number(body.retry_limit) || 0)) : existing.retry_limit;

    if (!Number.isFinite(newAgentPrice) || newAgentPrice <= 0 || !Number.isFinite(newSafaricomPrice) || newSafaricomPrice < 0) {
      return sendError(request, env, 400, "Invalid agent_price or safaricom_price value.");
    }
    if (!newUssd || !/^[*0-9#]+$/.test(newUssd.replaceAll("BF", ""))) {
      return sendError(request, env, 400, "ussd_code must contain only *, #, digits, and BF.");
    }
    const setClauses = [
      "name = ?",
      `${s.priceCol} = ?`,
      `${s.safaricomCol} = ?`,
      "time_window = ?",
      `${s.simCol} = ?`,
      "ussd_code = ?"
    ];
    const bindVals = [newName, newAgentPrice, newSafaricomPrice, newWindow, newSim, newUssd];
    if (s.hasActive) { setClauses.push("active = ?"); bindVals.push(newActive); }
    if (s.hasRetryLimit) { setClauses.push("retry_limit = ?"); bindVals.push(newRetry); }
    if (s.cols.has("updated_at")) setClauses.push("updated_at = datetime('now')");
    bindVals.push(id);
    try {
      await env.DB.prepare(`UPDATE offers SET ${setClauses.join(", ")} WHERE id = ?`).bind(...bindVals).run();
    } catch {
      return sendError(request, env, 409, "Another active offer already uses this price and time window.");
    }
    const updated = await env.DB.prepare("SELECT * FROM offers WHERE id = ? LIMIT 1").bind(id).first();
    return jsonResponse(request, env, { status: "OK", offer: mapOfferRow(updated) });
  }

  const offerActiveMatch = path.match(/^\/api\/admin\/offers\/(\d+)\/active$/);
  if (offerActiveMatch && method === "PATCH") {
    if (!hasD1(env)) return sendError(request, env, 503, "D1 database not bound.");
    const s = await getOfferSchema(env);
    const id = Number(offerActiveMatch[1]);
    const body = await readJson(request);
    if (typeof body.active !== "boolean") return sendError(request, env, 400, "active must be a boolean.");
    const setClause = s.cols.has("updated_at") ? "active = ?, updated_at = datetime('now')" : "active = ?";
    await env.DB.prepare(`UPDATE offers SET ${setClause} WHERE id = ?`)
      .bind(body.active ? 1 : 0, id)
      .run();
    const updated = await env.DB.prepare("SELECT * FROM offers WHERE id = ? LIMIT 1").bind(id).first();
    if (!updated) return sendError(request, env, 404, "Offer not found.");
    return jsonResponse(request, env, { status: "OK", offer: mapOfferRow(updated) });
  }

  // Stats & Clients (includes strict EAT Mon-Sun weekly_eat bar graph buckets)
  if (path === "/api/admin/stats" && method === "GET") {
    const eatNow = new Date(Date.now() + 3 * 3600 * 1000);
    const eatDay = eatNow.getUTCDay(); // 0=Sun..6=Sat
    const mondayOffset = eatDay === 0 ? -6 : 1 - eatDay;
    const eatMonday = new Date(Date.UTC(eatNow.getUTCFullYear(), eatNow.getUTCMonth(), eatNow.getUTCDate() + mondayOffset));
    const dayLabels = ["Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"];
    const emptyWeeklyEat = dayLabels.map((lbl, idx) => {
      const dt = new Date(eatMonday.getTime() + idx * 86400000);
      const dayKey = dt.toISOString().slice(0, 10);
      return { day: dayKey, label: lbl, orders: 0, fulfilled: 0, sales_kes: 0, revenue_kes: 0, profit_kes: 0 };
    });

    const emptyDaily7 = [];
    for (let i = 6; i >= 0; i -= 1) {
      const dt = new Date(eatNow.getTime() - i * 86400000);
      const dayKey = dt.toISOString().slice(0, 10);
      emptyDaily7.push({ day: dayKey, label: dayKey.slice(5), orders: 0, fulfilled: 0, revenue_kes: 0, profit_kes: 0 });
    }
    const emptyHourly = [];
    for (let h = 0; h < 24; h += 2) {
      emptyHourly.push({ bucket: h, label: `${String(h).padStart(2, "0")}:00`, orders: 0, fulfilled: 0, revenue_kes: 0, profit_kes: 0 });
    }
    if (!hasD1(env)) {
      return jsonResponse(request, env, { status: "OK", by_category: [], daily: [], daily_7: emptyDaily7, hourly: emptyHourly, weekly_eat: emptyWeeklyEat });
    }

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
              SUM(CASE WHEN status = 'fulfilled' THEN (amount - agent_kes) ELSE 0 END) AS profit_kes
       FROM orders
       WHERE COALESCE(trans_id, '') NOT LIKE 'TEST_%'
         AND COALESCE(source_device, '') NOT IN ('local_preview', 'seed', 'test')
       GROUP BY day ORDER BY day DESC LIMIT 14`
    ).all();
    const { results: weeklyRows } = await env.DB.prepare(
      `SELECT date(created_at, '+3 hours') AS day,
              COUNT(*) AS fulfilled,
              SUM(amount) AS sales_kes,
              SUM(amount - agent_kes) AS profit_kes
       FROM orders
       WHERE status = 'fulfilled'
         AND COALESCE(trans_id, '') NOT LIKE 'TEST_%'
         AND COALESCE(source_device, '') NOT IN ('local_preview', 'seed', 'test')
         AND date(created_at, '+3 hours') >= ?
         AND date(created_at, '+3 hours') <= ?
       GROUP BY day`
    ).bind(emptyWeeklyEat[0].day, emptyWeeklyEat[6].day).all();
    const { results: hourlyRows } = await env.DB.prepare(
      `SELECT CAST(strftime('%H', datetime(created_at, '+3 hours')) AS INTEGER) AS eat_hour,
              COUNT(*) AS orders,
              SUM(CASE WHEN status = 'fulfilled' THEN 1 ELSE 0 END) AS fulfilled,
              SUM(CASE WHEN status = 'fulfilled' THEN amount ELSE 0 END) AS revenue_kes,
              SUM(CASE WHEN status = 'fulfilled' THEN (amount - agent_kes) ELSE 0 END) AS profit_kes
       FROM orders WHERE date(created_at, '+3 hours') = date('now', '+3 hours')
       GROUP BY eat_hour`
    ).all();

    const weekMap = new Map((weeklyRows || []).map((r) => [r.day, r]));
    const weeklyEat = emptyWeeklyEat.map((slot) => {
      const hit = weekMap.get(slot.day);
      return hit
        ? {
            day: slot.day,
            label: slot.label,
            orders: Number(hit.fulfilled || 0),
            fulfilled: Number(hit.fulfilled || 0),
            sales_kes: Number(hit.sales_kes || 0),
            revenue_kes: Number(hit.sales_kes || 0),
            profit_kes: Number(hit.profit_kes || 0)
          }
        : slot;
    });

    const dayMap = new Map((daily || []).map((r) => [r.day, r]));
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
    return jsonResponse(request, env, {
      status: "OK",
      by_category: byCategory || [],
      daily: (daily || []).reverse(),
      daily_7: daily7,
      hourly: emptyHourly,
      weekly_eat: weeklyEat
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
  async fetch(request, env, ctx) {
    const url = new URL(request.url);

    if (url.pathname.startsWith("/api/") || url.pathname === "/health") {
      try {
        return await handleApi(request, env, url);
      } catch (err) {
        return sendError(request, env, 500, "Internal worker error.");
      }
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

    if (url.pathname === "/" || url.pathname === "/admin" || url.pathname === "/admin.html") {
      const htmlUrl = new URL("/admin.html", url.origin);
      return env.ASSETS.fetch(new Request(htmlUrl.toString(), request));
    }

    return env.ASSETS.fetch(request);
  }
};
