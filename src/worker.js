// Cloudflare Worker entrypoint for Scanford Zion Enterprise (Till 1731432, Shortcode 1260696)
// Uses pure Web-standard APIs (fetch, Request, Response, URL, crypto.subtle) + Cloudflare D1 binding `DB`.
// Zero Node.js fs/listen dependencies and zero hardcoded secrets.

import { BINGWA_OFFERS, DEFAULT_SETTINGS } from "./offers-data.js";

// Lazily initialized inside request handlers (Cloudflare Workers forbids crypto.getRandomValues in global scope).
let ephemeralSecretKey = null;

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

function getDarajaBaseUrl(env) {
  return (getEnvString(env, "DARAJA_BASE_URL") || "https://sandbox.safaricom.co.ke").replace(/\/+$/, "");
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
const ADMIN_SESSION_TTL_SECONDS = 604800; // 7 days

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

function parseCookies(request) {
  const raw = request.headers.get("Cookie") || "";
  const out = {};
  for (const part of raw.split(";")) {
    const idx = part.indexOf("=");
    if (idx === -1) continue;
    const key = part.slice(0, idx).trim();
    const val = part.slice(idx + 1).trim();
    if (key) out[key] = decodeURIComponent(val);
  }
  return out;
}

function buildSessionCookie(token, maxAgeSeconds = ADMIN_SESSION_TTL_SECONDS) {
  return `${SESSION_COOKIE_NAME}=${encodeURIComponent(token)}; Path=/; Max-Age=${maxAgeSeconds}; HttpOnly; Secure; SameSite=None; Partitioned`;
}

function buildClearSessionCookie() {
  return `${SESSION_COOKIE_NAME}=; Path=/; Max-Age=0; HttpOnly; Secure; SameSite=None; Partitioned`;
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
  // Always prefer configured Wrangler secret; lazy ephemeral key only prevents crash in unconfigured dev.
  const configured = getEnvString(env, "JWT_SECRET");
  if (configured) return configured;
  if (!ephemeralSecretKey) {
    const bytes = new Uint8Array(32);
    crypto.getRandomValues(bytes);
    ephemeralSecretKey = btoa(String.fromCharCode(...bytes));
  }
  return ephemeralSecretKey;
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

async function signJwt(payload, env, ttlSeconds = ADMIN_SESSION_TTL_SECONDS) {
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
    const rest = digits.slice(3);
    if (/^[17]\d{8}$/.test(rest)) return "0" + rest;
  }
  if (/^[17]\d{8}$/.test(digits)) return "0" + digits;
  return digits;
}

function getEatDateKey(rawInput = null) {
  const d = rawInput
    ? new Date(String(rawInput).includes("T") ? rawInput : String(rawInput).replace(" ", "T") + "Z")
    : new Date();
  if (Number.isNaN(d.getTime())) return null;
  const eat = new Date(d.getTime() + 3 * 3600000);
  return eat.toISOString().slice(0, 10);
}

function getEatWeekMonSun() {
  const nowEat = new Date(Date.now() + 3 * 3600000);
  const dow = nowEat.getUTCDay(); // 0=Sun, 1=Mon, ..., 6=Sat
  const offsetFromMon = (dow + 6) % 7;
  const monUtcMs = Date.UTC(nowEat.getUTCFullYear(), nowEat.getUTCMonth(), nowEat.getUTCDate() - offsetFromMon);
  const labels = ["Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"];
  return labels.map((label, idx) => {
    const dayKey = new Date(monUtcMs + idx * 86400000).toISOString().slice(0, 10);
    return { day: dayKey, label, orders: 0, fulfilled: 0, revenue_kes: 0, agent_kes: 0, profit_kes: 0 };
  });
}

function getCurrentEatWindow() {
  // Africa/Nairobi is UTC+3 (no DST).
  const eatHour = (new Date().getUTCHours() + 3) % 24;
  return eatHour >= 19 && eatHour < 23 ? "7pm-11pm" : "12am-7pm";
}

function normalizeUssdTemplate(template) {
  return String(template || "*180*5*2*BF*1*1#").trim().replaceAll("{PHONE}", "BF");
}

function expandUssd(template, _msisdn) {
  return normalizeUssdTemplate(template);
}

const USSD_ERROR_PATTERNS = [
  "invalid choice",
  "invalid option",
  "invalid input",
  "invalid number",
  "invalid code",
  "invalid msisdn",
  "incorrect",
  "unknown application",
  "connection problem",
  "mmi code",
  "not allowed",
  "not registered",
  "unsuccessful",
  "unable to process",
  "cannot process",
  "service unavailable",
  "insufficient",
  "not enough",
  "try again",
  "failed",
  "error",
  "blocked",
  "suspended",
  "expired",
  "cancelled",
  "canceled"
];

const USSD_UNCONFIRMED_PATTERNS = [
  "silent code=",
  "call launched",
  "visible sim ",
  "enter phone",
  "enter number",
  "enter msisdn",
  "enter amount",
  "reply with",
  "select option",
  "choose an option",
  "no confirmation"
];

function enforceUssdFulfillmentGuard(requestedStatus, ussdResponse, lastError) {
  if (requestedStatus !== "fulfilled") return requestedStatus;
  const resp = String(ussdResponse || "").trim();
  const err = String(lastError || "").trim();
  if (!resp && err) return "failed";
  if (!resp) return "manual_review";
  const lower = `${resp}\n${err}`.toLowerCase();
  if (USSD_ERROR_PATTERNS.some((p) => lower.includes(p))) return "failed";
  if (USSD_UNCONFIRMED_PATTERNS.some((p) => lower.includes(p))) return "manual_review";
  if (/^\s*1[.)]\s+\S+/m.test(resp)) return "manual_review";
  return "fulfilled";
}

function formatOfferExportRow(row) {
  return {
    category: String(row.category || "data").toUpperCase(),
    name: String(row.name || ""),
    agent_price_kes: Number(row.price),
    safaricom_price_kes: Number(row.agent_kes || 0),
    ussd_template: String(row.ussd_code || "")
  };
}

function decorateOfferRow(row) {
  const price = Number(row.price);
  const safaricom = Number(row.agent_kes || 0);
  const ussd = String(row.ussd_code || "");
  return {
    ...row,
    price,
    agent_kes: safaricom,
    ussd_code: ussd,
    agent_price_kes: price,
    bingwa_price_kes: price,
    safaricom_price_kes: safaricom,
    ussd_template: ussd,
    active: row.active === 1 || row.active === true
  };
}

function validateOfferInput(raw, fallbackIndex = 1) {
  const name = String(raw?.name || "").trim();
  const category = String(raw?.category || "").trim().toLowerCase();
  const rawPrice = raw?.agent_price_kes ?? raw?.price ?? raw?.bingwa_price_kes ?? raw?.agent;
  const rawSafaricom = raw?.safaricom_price_kes ?? raw?.agent_kes ?? raw?.safaricom ?? 0;
  const price = Number(rawPrice);
  const agentKes = Number(rawSafaricom);
  const timeWindow = String(raw?.time_window || "all_day").trim();
  const simSlot = Number(raw?.sim_slot) === 2 ? 2 : 1;
  const validity = String(raw?.validity || "").trim().slice(0, 80);
  const rawTemplate = raw?.ussd_template ?? raw?.ussd_code ?? raw?.ussd;
  if (rawTemplate === undefined || rawTemplate === null || !String(rawTemplate).trim()) {
    throw new Error(`Row ${fallbackIndex}: ussd_template is required.`);
  }
  const ussdCode = normalizeUssdTemplate(rawTemplate);
  const active = raw?.active === undefined ? true : (raw.active === true || raw.active === 1 || String(raw.active).toLowerCase() === "true" || String(raw.active) === "1");
  const slug = name
    .toUpperCase()
    .replace(/\./g, "_")
    .replace(/[^A-Z0-9]+/g, "_")
    .replace(/^_+|_+$/g, "")
    .slice(0, 40) || String(Math.round(price));
  const code = String(raw?.code || `${category.toUpperCase()}_${slug}_${fallbackIndex}`)
    .trim()
    .toUpperCase()
    .replace(/[^A-Z0-9_]/g, "_")
    .slice(0, 64);

  if (!name || name.length > 120) throw new Error(`Row ${fallbackIndex}: offer name is required.`);
  if (!["data", "tunukiwa", "sms", "minutes"].includes(category)) {
    throw new Error(`Row ${fallbackIndex}: category must be DATA, TUNUKIWA, SMS, or MINUTES.`);
  }
  if (!Number.isFinite(price) || price <= 0 || price > 1000000) {
    throw new Error(`Row ${fallbackIndex}: agent_price_kes must be a positive number.`);
  }
  if (!Number.isFinite(agentKes) || agentKes < 0 || agentKes > 1000000) {
    throw new Error(`Row ${fallbackIndex}: safaricom_price_kes must be zero or positive.`);
  }
  if (!["12am-7pm", "7pm-11pm", "all_day"].includes(timeWindow)) {
    throw new Error(`Row ${fallbackIndex}: time_window must be 12am-7pm, 7pm-11pm, or all_day.`);
  }
  if (!/^[*0-9#]+$/.test(ussdCode.replaceAll("BF", ""))) {
    throw new Error(`Row ${fallbackIndex}: ussd_template contains unsupported characters.`);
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

function isSameOriginOrAllowed(request, env) {
  const origin = request.headers.get("Origin");
  if (!origin) return request.headers.get("X-Requested-With") === "fetch";
  const allowedOrigin = getAllowedOrigin(env);
  try {
    const reqOrigin = new URL(request.url).origin;
    return origin === reqOrigin || (Boolean(allowedOrigin) && origin === allowedOrigin);
  } catch {
    return false;
  }
}

async function authenticateRequest(request, env) {
  const auth = request.headers.get("Authorization") || "";
  if (auth.startsWith("Bearer ")) {
    const token = auth.slice(7).trim();
    if (token) {
      const deviceSyncToken = getDeviceSyncToken(env);
      if (deviceSyncToken && timingSafeEqual(token, deviceSyncToken)) {
        return { role: "device", deviceId: request.headers.get("X-Device-Id") || "redmi-14c" };
      }
      const claims = await verifyJwt(token, env);
      if (claims) return claims;
    }
  }

  // Cookie fallback keeps sessions alive across WebView reloads and transient header drops.
  const cookies = parseCookies(request);
  const cookieToken = cookies[SESSION_COOKIE_NAME];
  if (cookieToken) {
    const isMutating = ["POST", "PUT", "PATCH", "DELETE"].includes(request.method);
    if (isMutating && !isSameOriginOrAllowed(request, env)) {
      return null;
    }
    return verifyJwt(cookieToken, env);
  }

  return null;
}

function parseAirtimeBalanceKes(raw) {
  if (raw === null || raw === undefined) return null;
  if (typeof raw === "number") {
    return Number.isFinite(raw) && raw >= 0 && raw <= 10000000 ? Number(raw.toFixed(2)) : null;
  }
  const text = String(raw).trim();
  if (!text) return null;
  const dateStripped = (s) =>
    s.replace(/\b\d{1,2}[/-]\d{1,2}(?:[/-]\d{2,4})?\b/g, " ")
      .replace(/\b\d{1,2}:\d{2}(?:\s*[AP]M)?\b/gi, " ")
      .replace(/\s+/g, " ")
      .trim();
  const lines = text.replace(/\r/g, "\n").split("\n").map(dateStripped).filter(Boolean);
  const labeled = [
    /airtime(?:\s+(?:bal(?:ance)?|credit))?\s*(?:is|[:=\-])?\s*(?:ksh\.?|kes\.?)?\s*([0-9][0-9,]*(?:\.[0-9]{1,2})?)\s*(?:ksh\.?|kes\.?|\/-)?/i,
    /(?:main|prepaid|account)\s+bal(?:ance)?\s*(?:is|[:=\-])?\s*(?:ksh\.?|kes\.?)?\s*([0-9][0-9,]*(?:\.[0-9]{1,2})?)/i,
    /\bbal(?:ance)?\s*(?:is|[:=\-])?\s*(?:ksh\.?|kes\.?)?\s*([0-9][0-9,]*(?:\.[0-9]{1,2})?)/i
  ];
  const fallback = [
    /(?:ksh\.?|kes\.?)\s*([0-9][0-9,]*(?:\.[0-9]{1,2})?)/i,
    /([0-9][0-9,]*(?:\.[0-9]{1,2})?)\s*(?:ksh\.?|kes\.?|\/-)/i,
    /^([0-9][0-9,]*(?:\.[0-9]{1,2})?)$/
  ];
  const ignoreLine = /\b(okoa|m-?pesa|bonga|bundle|data|minutes|sms|expiry|valid|expires|loan|debt)\b/i;
  const mentionAirtime = /\b(airtime|main\s+bal|prepaid\s+bal|balance)\b/i;
  const parseToken = (tok) => {
    const n = Number(String(tok || "").replace(/,/g, "").trim());
    return Number.isFinite(n) && n >= 0 && n <= 10000000 ? Number(n.toFixed(2)) : null;
  };
  for (const line of lines) {
    if (!mentionAirtime.test(line)) continue;
    if (ignoreLine.test(line) && !/\bairtime\b/i.test(line)) continue;
    for (const re of labeled) {
      const m = line.match(re);
      if (m) {
        const val = parseToken(m[1]);
        if (val !== null) return val;
      }
    }
  }
  const safeFlat = lines
    .filter((l) => !(ignoreLine.test(l) && !/\bairtime\b/i.test(l)))
    .join(" ");
  for (const re of labeled) {
    const m = safeFlat.match(re);
    if (m) {
      const val = parseToken(m[1]);
      if (val !== null) return val;
    }
  }
  for (const line of lines) {
    if (ignoreLine.test(line) && !/\bairtime\b/i.test(line)) continue;
    for (const re of fallback) {
      const m = line.match(re);
      if (m) {
        const val = parseToken(m[1]);
        if (val !== null) return val;
      }
    }
  }
  return null;
}

function hasD1(env) {
  return Boolean(env && env.DB && typeof env.DB.prepare === "function");
}

let schemaInitPromise = null;

async function ensureSchema(env) {
  if (!hasD1(env)) return false;
  if (!schemaInitPromise) {
    schemaInitPromise = (async () => {
      // Pure idempotent DDL only — NEVER inserts, updates, deletes, or overwrites rows in `offers`.
      const ddl = [
        `CREATE TABLE IF NOT EXISTS admin_settings (
          key TEXT PRIMARY KEY,
          value TEXT NOT NULL,
          updated_at TEXT NOT NULL DEFAULT (datetime('now'))
        )`,
        `CREATE TABLE IF NOT EXISTS resellers (
          id INTEGER PRIMARY KEY AUTOINCREMENT,
          name TEXT NOT NULL,
          phone TEXT NOT NULL UNIQUE,
          status TEXT NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'active', 'suspended')),
          created_at TEXT NOT NULL DEFAULT (datetime('now'))
        )`,
        `CREATE TABLE IF NOT EXISTS reseller_credentials (
          id INTEGER PRIMARY KEY AUTOINCREMENT,
          reseller_id INTEGER NOT NULL UNIQUE REFERENCES resellers(id) ON DELETE CASCADE,
          password_hash TEXT NOT NULL,
          created_at TEXT NOT NULL DEFAULT (datetime('now'))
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
          approval_status TEXT NOT NULL DEFAULT 'approved' CHECK (approval_status IN ('pending', 'approved', 'rejected')),
          reseller_id INTEGER REFERENCES resellers(id) ON DELETE SET NULL,
          retry_limit INTEGER NOT NULL DEFAULT 2,
          created_at TEXT NOT NULL DEFAULT (datetime('now')),
          updated_at TEXT NOT NULL DEFAULT (datetime('now'))
        )`,
        `DROP INDEX IF EXISTS idx_offers_active_price_window`,
        `CREATE INDEX IF NOT EXISTS idx_offers_price_window_lookup ON offers(price, time_window)`,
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
          offer_id INTEGER REFERENCES offers(id) ON DELETE SET NULL,
          offer_name TEXT NOT NULL,
          category TEXT NOT NULL DEFAULT 'data',
          customer_phone TEXT NOT NULL,
          customer_name TEXT,
          amount REAL NOT NULL CHECK (amount > 0),
          agent_kes REAL NOT NULL DEFAULT 0,
          sim_slot INTEGER NOT NULL DEFAULT 1 CHECK (sim_slot IN (1, 2)),
          ussd_code TEXT,
          status TEXT NOT NULL DEFAULT 'queued' CHECK (status IN ('queued', 'dialing', 'fulfilled', 'failed', 'manual_review')),
          channel TEXT NOT NULL DEFAULT 'ussd_single_shot' CHECK (channel IN ('ussd_single_shot', 'accessibility_fallback', 'aggregator_route_b', 'manual')),
          sync_state TEXT NOT NULL DEFAULT 'synced' CHECK (sync_state IN ('local_only', 'pending_sync', 'synced', 'conflict')),
          retry_count INTEGER NOT NULL DEFAULT 0,
          last_error TEXT,
          source_device TEXT,
          execution_line TEXT,
          ussd_response TEXT,
          created_at TEXT NOT NULL DEFAULT (datetime('now')),
          updated_at TEXT NOT NULL DEFAULT (datetime('now'))
        )`,
        `CREATE INDEX IF NOT EXISTS idx_orders_status ON orders(status)`,
        `CREATE INDEX IF NOT EXISTS idx_orders_msisdn ON orders(customer_phone)`,
        `CREATE INDEX IF NOT EXISTS idx_orders_created_at ON orders(created_at DESC)`,
        `CREATE TABLE IF NOT EXISTS sync_logs (
          id INTEGER PRIMARY KEY AUTOINCREMENT,
          trans_id TEXT,
          device_id TEXT NOT NULL,
          direction TEXT NOT NULL CHECK (direction IN ('device_to_d1', 'd1_to_device', 'daraja_c2b', 'admin_action')),
          sync_state TEXT NOT NULL CHECK (sync_state IN ('synced', 'duplicate_ignored', 'failed', 'pending_sync')),
          message TEXT,
          execution_line TEXT,
          created_at TEXT NOT NULL DEFAULT (datetime('now'))
        )`,
        `CREATE INDEX IF NOT EXISTS idx_sync_logs_trans_id ON sync_logs(trans_id)`,
        `CREATE INDEX IF NOT EXISTS idx_sync_logs_created_at ON sync_logs(created_at DESC)`,
        `CREATE TABLE IF NOT EXISTS dedup_keys (
          trans_id TEXT PRIMARY KEY,
          source TEXT NOT NULL DEFAULT 'unknown',
          amount REAL,
          customer_phone TEXT,
          first_seen_at TEXT NOT NULL DEFAULT (datetime('now')),
          last_seen_at TEXT NOT NULL DEFAULT (datetime('now')),
          hit_count INTEGER NOT NULL DEFAULT 1
        )`,
        `CREATE INDEX IF NOT EXISTS idx_dedup_keys_first_seen ON dedup_keys(first_seen_at DESC)`
      ];
      for (const stmt of ddl) {
        await env.DB.prepare(stmt).run();
      }
      const additiveAlters = [
        "ALTER TABLE orders ADD COLUMN execution_line TEXT",
        "ALTER TABLE orders ADD COLUMN ussd_response TEXT",
        "ALTER TABLE sync_logs ADD COLUMN execution_line TEXT",
        "ALTER TABLE offers ADD COLUMN retry_limit INTEGER NOT NULL DEFAULT 2"
      ];
      for (const alter of additiveAlters) {
        try {
          await env.DB.prepare(alter).run();
        } catch {
          // Column already exists
        }
      }
      return true;
    })().catch((err) => {
      schemaInitPromise = null;
      throw err;
    });
  }
  return schemaInitPromise;
}

async function checkD1Connection(env) {
  if (!hasD1(env)) return false;
  try {
    await ensureSchema(env);
    const ping = await env.DB.prepare("SELECT 1 AS ok").first();
    return Boolean(ping && Number(ping.ok) === 1);
  } catch {
    return false;
  }
}

async function recordDedupKey(env, { transId, source, amount = null, customerPhone = null }) {
  if (!hasD1(env) || !transId) return true;
  try {
    await env.DB.prepare(
      `INSERT INTO dedup_keys (trans_id, source, amount, customer_phone, first_seen_at, last_seen_at, hit_count)
       VALUES (?, ?, ?, ?, datetime('now'), datetime('now'), 1)
       ON CONFLICT(trans_id) DO UPDATE SET last_seen_at = datetime('now'), hit_count = hit_count + 1`
    )
      .bind(String(transId).trim().toUpperCase(), String(source || "unknown"), amount, customerPhone)
      .run();
  } catch {
    // Non-fatal; orders.trans_id UNIQUE enforces idempotency regardless.
  }
  return true;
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
  const sim = Number(overrideSim) === 2 ? 2 : Number(overrideSim) === 1 ? 1 : Number(settings?.ussd_execution_line_sim || 1);
  const subId = String(settings?.ussd_execution_line_sub_id || `sub-${sim}`).trim();
  const defaultLabel = sim === 1 ? "0181678731 · Safaricom KE" : `Agent Line ${sim}`;
  const label = String(settings?.ussd_execution_line_label || defaultLabel).trim();
  return `SIM ${sim} · ${subId} · ${label}`.slice(0, 120);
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
    if (["master_enabled", "accessibility_fallback_enabled", "aggregator_route_b_enabled", "sms_auto_parse_enabled"].includes(row.key)) {
      out[row.key] = row.value === "true";
    } else if (["active_sim_data", "active_sim_tunukiwa", "ussd_execution_line_sim", "wake_lock_seconds", "max_retries"].includes(row.key)) {
      out[row.key] = Number(row.value);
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
    throw new Error("Daraja credentials are not configured in Worker secrets.");
  }
  const credentials = btoa(`${key}:${secret}`);
  const baseUrl = getDarajaBaseUrl(env);
  const response = await fetch(`${baseUrl}/oauth/v1/generate?grant_type=client_credentials`, {
    method: "GET",
    headers: { Authorization: `Basic ${credentials}` }
  });
  const data = await response.json().catch(() => ({}));
  if (!response.ok || !data.access_token) {
    throw new Error("Unable to obtain Daraja access token.");
  }
  return data.access_token;
}

// Matches incoming M-Pesa SMS/C2B payment against offers.price (AGENT PRICE).
// offers.agent_kes stores SAFARICOM PRICE (buy cost / airtime deducted).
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

  if (hasD1(env)) {
    try {
      await ensureSchema(env);
    } catch {
      // Allow /health and bootstrap-status to report d1_connected: false gracefully.
    }
  }

  // Health
  if (path === "/health" && method === "GET") {
    const dbBound = hasD1(env);
    const d1Connected = await checkD1Connection(env);
    let masterEnabled = true;
    if (d1Connected) {
      try {
        const val = await getSetting(env, "master_enabled");
        if (val !== null) masterEnabled = val === "true";
      } catch {
        // fallback to default
      }
    }
    return jsonResponse(request, env, {
      status: "OK",
      enterprise: getEnterpriseName(env),
      till: getMpesaTill(env),
      shortcode: getMpesaShortcode(env),
      d1_bound: dbBound,
      d1_connected: d1Connected,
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
    const dbBound = hasD1(env);
    const d1Connected = await checkD1Connection(env);
    let claimed = false;
    if (d1Connected) {
      try {
        claimed = Boolean(await getSetting(env, "admin_password_hash"));
      } catch {
        // fallback to unclaimed
      }
    }
    return jsonResponse(request, env, {
      status: "OK",
      env_configured: envConfigured,
      needs_bootstrap: !envConfigured && !claimed && d1Connected,
      d1_bound: dbBound,
      d1_connected: d1Connected,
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
    return jsonResponse(request, env, { status: "OK" }, 200, { "Set-Cookie": buildClearSessionCookie() });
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

      await recordDedupKey(env, { transId, source: "daraja_c2b", amount, customerPhone: msisdn });
      if (!insertC2b.meta?.changes) {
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
  if (path === "/api/device/orders" && method === "GET") {
    if (!isDeviceOrAdmin) return sendError(request, env, 403, "Device or admin access required.");
    if (!hasD1(env)) return jsonResponse(request, env, { status: "OK", orders: [], history_reset_epoch: null });
    const [{ results }, resetEpoch] = await Promise.all([
      env.DB.prepare("SELECT * FROM orders WHERE status = 'queued' ORDER BY created_at ASC LIMIT 50").all(),
      getSetting(env, "history_reset_epoch")
    ]);
    return jsonResponse(request, env, { status: "OK", orders: results || [], history_reset_epoch: resetEpoch || null });
  }

  if (path === "/api/device/offers" && method === "GET") {
    if (!isDeviceOrAdmin) return sendError(request, env, 403, "Device or admin access required.");
    if (!hasD1(env)) return jsonResponse(request, env, { status: "OK", offers: [], d1_connected: false, history_reset_epoch: null });
    const [{ results }, resetEpoch] = await Promise.all([
      env.DB.prepare("SELECT * FROM offers ORDER BY category ASC, price ASC, id ASC").all(),
      getSetting(env, "history_reset_epoch")
    ]);
    const offers = (results || []).map(decorateOfferRow);
    return jsonResponse(request, env, { status: "OK", offers, d1_connected: true, history_reset_epoch: resetEpoch || null });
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
        const amount = Number(item.amount || item.bingwa_price_kes || 0);
        if (!Number.isFinite(amount) || amount <= 0) {
          failed += 1;
          continue;
        }
        const matched = item.offer_id
          ? await env.DB.prepare("SELECT * FROM offers WHERE id = ? LIMIT 1").bind(Number(item.offer_id)).first()
          : await matchOfferByAmount(env, amount);

        const rawStatus = ["queued", "dialing", "fulfilled", "failed", "manual_review"].includes(item.status)
          ? item.status
          : "queued";
        const validChannel = ["ussd_single_shot", "accessibility_fallback", "aggregator_route_b", "manual"].includes(item.channel)
          ? item.channel
          : "ussd_single_shot";

        const itemSim = Number(item.sim_slot || (matched ? matched.sim_slot : 1)) === 2 ? 2 : 1;
        const settingsMap = await loadSettingsMap(env);
        const execLine = String(item.execution_line || formatExecutionLine(settingsMap, itemSim)).slice(0, 120);
        const ussdResponse = item.ussd_response ? String(item.ussd_response).slice(0, 600) : null;
        const validStatus = enforceUssdFulfillmentGuard(rawStatus, ussdResponse, item.last_error);
        const lastError = validStatus === "fulfilled"
          ? null
          : (item.last_error ? String(item.last_error).slice(0, 300) : (ussdResponse ? ussdResponse.slice(0, 300) : null));

        const res = await env.DB.prepare(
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
            matched ? matched.agent_kes : Number(item.safaricom_price_kes ?? item.agent_kes ?? 0),
            itemSim,
            item.ussd_code || (matched ? expandUssd(matched.ussd_code, msisdn) : null),
            validStatus,
            validChannel,
            lastError,
            deviceId,
            execLine,
            ussdResponse
          )
          .run();

        await recordDedupKey(env, { transId, source: deviceId || "android_sms", amount, customerPhone: msisdn });
        if (res.meta?.changes) {
          synced += 1;
          await logSyncEvent(env, {
            transId,
            deviceId,
            direction: "device_to_d1",
            syncState: "synced",
            executionLine: execLine,
            message: `Synced ${transId} [SIM ${itemSim} · ${validStatus}]${ussdResponse ? `: ${ussdResponse.slice(0, 120)}` : ""}`
          });
        } else {
          // Existing order (e.g. C2B queued -> device fulfilled/failed): update dispatch telemetry without double-delivering or regressing fulfilled status.
          const existing = await env.DB.prepare("SELECT id, status FROM orders WHERE trans_id = ? LIMIT 1").bind(transId).first();
          if (existing && (existing.status !== "fulfilled" || validStatus === "fulfilled") && ["dialing", "fulfilled", "failed", "manual_review"].includes(validStatus)) {
            await env.DB.prepare(
              `UPDATE orders
               SET status = ?, channel = ?, sim_slot = ?, execution_line = ?, ussd_response = COALESCE(?, ussd_response), last_error = ?, sync_state = 'synced', updated_at = datetime('now')
               WHERE id = ?`
            )
              .bind(validStatus, validChannel, itemSim, execLine, ussdResponse, lastError, existing.id)
              .run();
            synced += 1;
            await logSyncEvent(env, {
              transId,
              deviceId,
              direction: "device_to_d1",
              syncState: "synced",
              executionLine: execLine,
              message: `Updated ${transId} [SIM ${itemSim} · ${validStatus}]${ussdResponse ? `: ${ussdResponse.slice(0, 120)}` : ""}`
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
        }
      } catch {
        failed += 1;
      }
    }

    // Persist hardened airtime balance snapshot only when a valid numeric balance was parsed.
    let syncedBalanceKes = null;
    if (body.airtime_balance !== undefined && body.airtime_balance !== null && String(body.airtime_balance).trim() !== "") {
      const parsedBal = parseAirtimeBalanceKes(body.airtime_balance);
      if (parsedBal !== null) {
        syncedBalanceKes = parsedBal;
        await setSetting(env, "airtime_balance_kes", parsedBal.toFixed(2));
        await setSetting(env, "airtime_balance_updated_at", new Date().toISOString());
      }
    }

    const resetEpoch = await getSetting(env, "history_reset_epoch");
    return jsonResponse(request, env, {
      status: "OK",
      synced,
      duplicates,
      failed,
      device_id: deviceId,
      airtime_balance_kes: syncedBalanceKes,
      history_reset_epoch: resetEpoch || null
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

  // Offers (available to admin & reseller) — strictly from D1, never overriding with hardcoded legacy list
  if (path === "/api/offers" && method === "GET") {
    const category = url.searchParams.get("category");
    const windowFilter = url.searchParams.get("window");
    if (!hasD1(env)) {
      return jsonResponse(request, env, { status: "OK", offers: [], d1_connected: false });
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
    const { results } = await env.DB.prepare(`SELECT * FROM offers ${whereSql} ORDER BY category ASC, price ASC, id ASC`).bind(...params).all();
    const offers = (results || []).map(decorateOfferRow);
    return jsonResponse(request, env, { status: "OK", offers, d1_connected: true });
  }

  // Export active offers as a clean JSON array (device & admin)
  if (path === "/api/offers/export" && method === "GET") {
    if (!isDeviceOrAdmin) return sendError(request, env, 403, "Device or admin access required.");
    if (!hasD1(env)) return jsonResponse(request, env, []);
    const { results } = await env.DB.prepare(
      "SELECT category, name, price, agent_kes, ussd_code FROM offers WHERE active = 1 ORDER BY id ASC"
    ).all();
    return jsonResponse(request, env, (results || []).map(formatOfferExportRow));
  }

  // Admin-only routes
  if (!isAdmin) {
    return sendError(request, env, 403, "Administrator access required.");
  }

  // Atomically wipe & replace D1 offers catalog verbatim
  if (path === "/api/offers/replace" && method === "POST") {
    if (!hasD1(env)) return sendError(request, env, 503, "D1 database not bound.");
    let body;
    try {
      body = await readJson(request);
    } catch (err) {
      return sendError(request, env, 400, err.message || "Invalid JSON payload.");
    }
    const list = Array.isArray(body) ? body : body?.offers;
    if (!Array.isArray(list) || list.length === 0 || list.length > 200) {
      return sendError(request, env, 400, "Provide a JSON array containing 1 to 200 offers.");
    }
    const validated = [];
    const seenCodes = new Set();
    for (let i = 0; i < list.length; i += 1) {
      let item;
      try {
        item = validateOfferInput(list[i], i + 1);
      } catch (err) {
        return sendError(request, env, 400, err.message);
      }
      let uniqueCode = item.code;
      let suffix = 2;
      while (seenCodes.has(uniqueCode)) {
        uniqueCode = `${item.code.slice(0, 56)}_${suffix}`;
        suffix += 1;
      }
      seenCodes.add(uniqueCode);
      validated.push({ ...item, code: uniqueCode });
    }

    const statements = [
      env.DB.prepare("DELETE FROM offers"),
      ...validated.map((item) =>
        env.DB.prepare(
          `INSERT INTO offers (code, name, category, price, agent_kes, ussd_code, time_window, sim_slot, validity, active, approval_status, updated_at)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'approved', datetime('now'))`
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
      )
    ];
    await env.DB.batch(statements);
    await logSyncEvent(env, {
      deviceId: "admin-console",
      direction: "admin_action",
      syncState: "synced",
      message: `Replaced D1 offers catalog verbatim with ${validated.length} offers`
    });
    const { results } = await env.DB.prepare("SELECT * FROM offers ORDER BY id ASC").all();
    const offers = (results || []).map(decorateOfferRow);
    return jsonResponse(request, env, {
      status: "OK",
      count: offers.length,
      imported: offers.length,
      offers
    });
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
    const allowedNum = ["active_sim_data", "active_sim_tunukiwa", "ussd_execution_line_sim", "wake_lock_seconds", "max_retries"];
    const allowedStr = ["ussd_execution_line_sub_id", "ussd_execution_line_label"];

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
      await getDarajaAccessToken(env);
      return jsonResponse(request, env, { status: "OK", message: "Daraja credentials are working." });
    } catch (err) {
      return sendError(request, env, 400, err.message);
    }
  }

  if (path === "/api/admin/overview" && method === "GET") {
    const settings = await loadSettingsMap(env);
    let summary = {
      total_orders: 0,
      fulfilled: 0,
      done_count: 0,
      queued: 0,
      dialing: 0,
      failed: 0,
      failed_count: 0,
      manual_review: 0,
      pending_count: 0,
      revenue_kes: 0,
      agent_cost_kes: 0,
      profit_kes: 0,
      airtime_used_today_kes: 0,
      synced_count: 0,
      local_pending: 0
    };
    let recentOrders = [];
    let offerCount = BINGWA_OFFERS.length;
    if (hasD1(env)) {
      const todayEat = getEatDateKey();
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
           SUM(CASE WHEN status = 'fulfilled' AND substr(datetime(created_at, '+3 hours'), 1, 10) = ? THEN agent_kes ELSE 0 END) AS airtime_used_today_kes,
           SUM(CASE WHEN sync_state = 'synced' THEN 1 ELSE 0 END) AS synced_count,
           SUM(CASE WHEN sync_state IN ('local_only', 'pending_sync') THEN 1 ELSE 0 END) AS local_pending
         FROM orders`
      )
        .bind(todayEat)
        .first();
      if (agg) {
        const rev = Number(agg.revenue_kes || 0);
        const cost = Number(agg.agent_kes || 0);
        const done = Number(agg.fulfilled || 0);
        const failed = Number(agg.failed || 0);
        const queued = Number(agg.queued || 0);
        const dialing = Number(agg.dialing || 0);
        const manualReview = Number(agg.manual_review || 0);
        summary = {
          total_orders: Number(agg.total_orders || 0),
          fulfilled: done,
          done_count: done,
          queued,
          dialing,
          failed,
          failed_count: failed,
          manual_review: manualReview,
          pending_count: queued + dialing + manualReview,
          revenue_kes: rev,
          agent_cost_kes: cost,
          profit_kes: Math.max(0, rev - cost),
          airtime_used_today_kes: Number(agg.airtime_used_today_kes || 0),
          synced_count: Number(agg.synced_count || 0),
          local_pending: Number(agg.local_pending || 0)
        };
      }
      const { results } = await env.DB.prepare("SELECT * FROM orders ORDER BY created_at DESC LIMIT 8").all();
      recentOrders = results || [];
      const oc = await env.DB.prepare("SELECT COUNT(*) AS cnt FROM offers").first();
      if (oc) offerCount = Number(oc.cnt || 0);
    }
    const d1Connected = await checkD1Connection(env);
    const parsedSavedBal = parseAirtimeBalanceKes(settings.airtime_balance_kes);
    return jsonResponse(request, env, {
      status: "OK",
      enterprise: settings.enterprise_name,
      till: settings.mpesa_till,
      shortcode: settings.mpesa_shortcode,
      active_window: getCurrentEatWindow(),
      d1_bound: hasD1(env),
      d1_connected: d1Connected,
      daraja_configured: isDarajaConfigured(env),
      passkey_configured: Boolean(getMpesaPasskey(env)),
      offer_count: offerCount,
      airtime_balance_kes: parsedSavedBal,
      airtime_balance_updated_at: settings.airtime_balance_updated_at || null,
      settings,
      summary,
      recent_orders: recentOrders
    });
  }

  if (path === "/api/admin/balance" && method === "POST") {
    if (!hasD1(env)) return sendError(request, env, 503, "D1 database not bound.");
    const body = await readJson(request);
    const parsedBal = parseAirtimeBalanceKes(body.airtime_balance ?? body.balance ?? body.raw_response);
    if (parsedBal === null) {
      return sendError(request, env, 400, "Could not parse a valid airtime balance amount.");
    }
    const updatedAt = new Date().toISOString();
    await setSetting(env, "airtime_balance_kes", parsedBal.toFixed(2));
    await setSetting(env, "airtime_balance_updated_at", updatedAt);
    return jsonResponse(request, env, {
      status: "OK",
      airtime_balance_kes: parsedBal,
      airtime_balance_updated_at: updatedAt
    });
  }

  // Clean slate dispatch history & counter reset
  if (path === "/api/admin/history/reset" && method === "POST") {
    if (!hasD1(env)) return sendError(request, env, 503, "D1 database not bound.");
    const resetEpoch = new Date().toISOString();
    await env.DB.batch([
      env.DB.prepare("DELETE FROM orders"),
      env.DB.prepare("DELETE FROM sync_logs"),
      env.DB.prepare("DELETE FROM c2b_confirmations"),
      env.DB.prepare("DELETE FROM dedup_keys"),
      env.DB.prepare(
        "INSERT INTO admin_settings (key, value, updated_at) VALUES ('history_reset_epoch', ?, datetime('now')) ON CONFLICT(key) DO UPDATE SET value = excluded.value, updated_at = datetime('now')"
      ).bind(resetEpoch)
    ]);
    return jsonResponse(request, env, {
      status: "OK",
      history_reset_epoch: resetEpoch,
      cleared: true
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
    const execSim = Number(body.execution_sim || settings.ussd_execution_line_sim || offer.sim_slot) === 2 ? 2 : 1;
    const execLine = String(body.execution_line || formatExecutionLine(settings, execSim)).slice(0, 120);
    const initialStatus = ["queued", "dialing"].includes(body.initial_status) ? body.initial_status : "queued";
    const res = await env.DB.prepare(
      `INSERT INTO orders
       (order_reference, trans_id, offer_id, offer_name, category, customer_phone, customer_name, amount, agent_kes, sim_slot, ussd_code, status, channel, sync_state, source_device, execution_line)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'ussd_single_shot', 'synced', 'admin_quick_bf', ?)`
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
        initialStatus,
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

  const statusMatch = path.match(/^\/api\/orders\/(\d+)\/status$/);
  if (statusMatch && method === "PATCH") {
    if (!hasD1(env)) return sendError(request, env, 503, "D1 database not bound.");
    const id = Number(statusMatch[1]);
    const body = await readJson(request);
    const nextStatus = String(body.status || "").trim();
    if (!["queued", "dialing", "fulfilled", "failed", "manual_review"].includes(nextStatus)) {
      return sendError(request, env, 400, "Invalid order status.");
    }
    const existing = await env.DB.prepare("SELECT * FROM orders WHERE id = ? LIMIT 1").bind(id).first();
    if (!existing) return sendError(request, env, 404, "Order not found.");
    const nextChannel = ["ussd_single_shot", "accessibility_fallback", "aggregator_route_b", "manual"].includes(body.channel)
      ? body.channel
      : existing.channel;
    const nextExecLine = typeof body.execution_line === "string" && body.execution_line.trim()
      ? body.execution_line.trim().slice(0, 120)
      : existing.execution_line;
    const nextSim = Number(body.sim_slot) === 2 ? 2 : Number(body.sim_slot) === 1 ? 1 : Number(existing.sim_slot || 1);
    const nextUssdResponse = typeof body.ussd_response === "string" && body.ussd_response.trim()
      ? body.ussd_response.trim().slice(0, 600)
      : existing.ussd_response;
    const rawErr = body.last_error !== undefined ? (body.last_error ? String(body.last_error).slice(0, 300) : null) : existing.last_error;
    const guardedStatus = enforceUssdFulfillmentGuard(nextStatus, nextUssdResponse, rawErr);
    const nextErr = guardedStatus === "fulfilled"
      ? null
      : (rawErr || (nextUssdResponse ? nextUssdResponse.slice(0, 300) : null));
    const nextSyncState = guardedStatus === "fulfilled" ? "synced" : "pending_sync";
    await env.DB.prepare(
      "UPDATE orders SET status = ?, channel = ?, sim_slot = ?, execution_line = ?, ussd_response = ?, last_error = ?, sync_state = ?, updated_at = datetime('now') WHERE id = ?"
    )
      .bind(guardedStatus, nextChannel, nextSim, nextExecLine, nextUssdResponse, nextErr, nextSyncState, id)
      .run();
    await logSyncEvent(env, {
      transId: existing.trans_id,
      deviceId: String(body.device_id || "admin-console").slice(0, 80),
      direction: "admin_action",
      syncState: guardedStatus === "failed" ? "failed" : (guardedStatus === "manual_review" ? "pending_sync" : "synced"),
      executionLine: nextExecLine,
      message: `Dispatch ${existing.trans_id} [SIM ${nextSim}] -> ${guardedStatus} (${nextChannel})${nextUssdResponse ? ` | ${nextUssdResponse.slice(0, 120)}` : ""}${nextErr ? `: ${nextErr}` : ""}`
    });
    const updated = await env.DB.prepare("SELECT * FROM orders WHERE id = ? LIMIT 1").bind(id).first();
    return jsonResponse(request, env, { status: "OK", order: updated });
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
        const key = `${item.category}|${item.price}|${item.time_window}`;
        if (activeKeys.has(key)) {
          return sendError(request, env, 409, `Duplicate active ${item.category} price/window (${item.price} KES · ${item.time_window}) in import.`);
        }
        activeKeys.add(key);
      }
      validated.push(item);
    }

    const statements = validated.map((item) =>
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
    await logSyncEvent(env, {
      deviceId: "admin-console",
      direction: "admin_action",
      syncState: "synced",
      message: `Imported ${validated.length} offers (BF template normalized)`
    });
    const { results } = await env.DB.prepare("SELECT * FROM offers ORDER BY category ASC, price ASC").all();
    return jsonResponse(request, env, {
      status: "OK",
      imported: validated.length,
      offers: (results || []).map((row) => ({ ...row, active: row.active === 1 || row.active === true }))
    });
  }

  if (path === "/api/admin/offers/reset-seed" && method === "POST") {
    if (!hasD1(env)) return sendError(request, env, 503, "D1 database not bound.");
    const statements = [
      env.DB.prepare("DELETE FROM offers"),
      ...BINGWA_OFFERS.map((item) =>
        env.DB.prepare(
          `INSERT INTO offers (code, name, category, price, agent_kes, ussd_code, time_window, sim_slot, validity, active, approval_status, updated_at)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'approved', datetime('now'))`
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
      )
    ];
    await env.DB.batch(statements);
    const { results } = await env.DB.prepare("SELECT * FROM offers ORDER BY category ASC, price ASC, id ASC").all();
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
    const targetSim = Number(body.target_sim) === 2 ? 2 : 1;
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
    const newSim = Number(body.sim_slot) === 2 ? 2 : Number(body.sim_slot) === 1 ? 1 : existing.sim_slot;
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

  // Stats & Clients (strictly EAT Mon-Sun + today's 2h buckets from real orders)
  if (path === "/api/admin/stats" && method === "GET") {
    const emptyWeeklyEat = getEatWeekMonSun();
    const emptyDaily7 = [];
    for (let i = 6; i >= 0; i -= 1) {
      const dt = new Date(Date.now() + 3 * 3600000 - i * 86400000);
      const dayKey = dt.toISOString().slice(0, 10);
      emptyDaily7.push({ day: dayKey, label: dayKey.slice(5), orders: 0, fulfilled: 0, revenue_kes: 0, agent_kes: 0, profit_kes: 0 });
    }
    const emptyHourly = [];
    for (let h = 0; h < 24; h += 2) {
      emptyHourly.push({ bucket: h, label: `${String(h).padStart(2, "0")}:00`, orders: 0, fulfilled: 0, revenue_kes: 0, agent_kes: 0, profit_kes: 0 });
    }
    if (!hasD1(env)) {
      return jsonResponse(request, env, {
        status: "OK",
        today_eat: getEatDateKey(),
        airtime_used_today_kes: 0,
        by_category: [],
        daily: [],
        daily_7: emptyDaily7,
        weekly_eat: emptyWeeklyEat,
        hourly: emptyHourly
      });
    }

    const todayEat = getEatDateKey();
    const { results: byCategory } = await env.DB.prepare(
      `SELECT category,
              COUNT(*) AS orders,
              SUM(CASE WHEN status = 'fulfilled' THEN 1 ELSE 0 END) AS fulfilled,
              SUM(CASE WHEN status = 'fulfilled' THEN amount ELSE 0 END) AS revenue_kes,
              SUM(CASE WHEN status = 'fulfilled' THEN agent_kes ELSE 0 END) AS agent_kes
       FROM orders GROUP BY category ORDER BY revenue_kes DESC`
    ).all();
    const { results: daily } = await env.DB.prepare(
      `SELECT substr(datetime(created_at, '+3 hours'), 1, 10) AS day,
              COUNT(*) AS orders,
              SUM(CASE WHEN status = 'fulfilled' THEN 1 ELSE 0 END) AS fulfilled,
              SUM(CASE WHEN status = 'fulfilled' THEN amount ELSE 0 END) AS revenue_kes,
              SUM(CASE WHEN status = 'fulfilled' THEN agent_kes ELSE 0 END) AS agent_kes,
              SUM(CASE WHEN status = 'fulfilled' THEN (amount - agent_kes) ELSE 0 END) AS profit_kes
       FROM orders GROUP BY day ORDER BY day DESC LIMIT 14`
    ).all();
    const { results: hourlyRows } = await env.DB.prepare(
      `SELECT CAST(substr(datetime(created_at, '+3 hours'), 12, 2) AS INTEGER) AS eat_hour,
              COUNT(*) AS orders,
              SUM(CASE WHEN status = 'fulfilled' THEN 1 ELSE 0 END) AS fulfilled,
              SUM(CASE WHEN status = 'fulfilled' THEN amount ELSE 0 END) AS revenue_kes,
              SUM(CASE WHEN status = 'fulfilled' THEN agent_kes ELSE 0 END) AS agent_kes,
              SUM(CASE WHEN status = 'fulfilled' THEN (amount - agent_kes) ELSE 0 END) AS profit_kes
       FROM orders WHERE substr(datetime(created_at, '+3 hours'), 1, 10) = ?
       GROUP BY eat_hour`
    )
      .bind(todayEat)
      .all();

    const dayMap = new Map((daily || []).map((r) => [r.day, r]));
    const weeklyEat = emptyWeeklyEat.map((slot) => {
      const hit = dayMap.get(slot.day);
      return hit
        ? {
            day: slot.day,
            label: slot.label,
            orders: Number(hit.orders || 0),
            fulfilled: Number(hit.fulfilled || 0),
            revenue_kes: Number(hit.revenue_kes || 0),
            agent_kes: Number(hit.agent_kes || 0),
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
            agent_kes: Number(hit.agent_kes || 0),
            profit_kes: Number(hit.profit_kes || 0)
          }
        : slot;
    });
    let airtimeUsedToday = 0;
    for (const r of hourlyRows || []) {
      airtimeUsedToday += Number(r.agent_kes || 0);
      const idx = Math.floor(Number(r.eat_hour || 0) / 2);
      if (emptyHourly[idx]) {
        emptyHourly[idx].orders += Number(r.orders || 0);
        emptyHourly[idx].fulfilled += Number(r.fulfilled || 0);
        emptyHourly[idx].revenue_kes += Number(r.revenue_kes || 0);
        emptyHourly[idx].agent_kes += Number(r.agent_kes || 0);
        emptyHourly[idx].profit_kes += Number(r.profit_kes || 0);
      }
    }
    return jsonResponse(request, env, {
      status: "OK",
      today_eat: todayEat,
      airtime_used_today_kes: airtimeUsedToday,
      by_category: byCategory || [],
      daily: (daily || []).reverse(),
      daily_7: daily7,
      weekly_eat: weeklyEat,
      hourly: emptyHourly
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
