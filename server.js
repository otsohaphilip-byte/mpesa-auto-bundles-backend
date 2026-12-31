// Local Node/Express preview server mirroring the Cloudflare Worker API (`src/worker.js`)
// for Scanford Zion Enterprise (Till 1731432, Shortcode 1260696).
// Production Cloudflare Workers deployment uses `wrangler.toml` + `src/worker.js` + D1 binding `DB`.

const express = require("express");
const crypto = require("crypto");
const fs = require("fs");
const path = require("path");
const jwt = require("jsonwebtoken");
require("dotenv").config();

const app = express();
app.use(express.json({ limit: "120kb" }));
app.use(express.text({ type: "text/csv", limit: "120kb" }));

function getEnvString(...keys) {
  for (const key of keys) {
    const val = process.env[key];
    if (typeof val === "string" && val.trim()) return val.trim();
  }
  return "";
}

function getDarajaConsumerKey() {
  return getEnvString("CONSUMER_KEY", "DARAJA_CONSUMER_KEY");
}

function getDarajaConsumerSecret() {
  return getEnvString("CONSUMER_SECRET", "DARAJA_CONSUMER_SECRET");
}

function getMpesaPasskey() {
  return getEnvString("PASSKEY", "DARAJA_PASSKEY", "MPESA_PASSKEY");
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
  return String(msg || fallback)
    .replace(/\[[^\]]*\]\([^)]*\)/g, DARAJA_OAUTH_URL)
    .replace(/Invalid URL:[^\n]*/gi, `OAuth failed against ${DARAJA_OAUTH_URL}`)
    .slice(0, 200);
}

function isDarajaConfigured() {
  return Boolean(getDarajaConsumerKey() && getDarajaConsumerSecret());
}

// Ephemeral in-memory signing secret fallback for unconfigured local preview only.
const EPHEMERAL_JWT_SECRET = crypto.randomBytes(32).toString("base64");
function getJwtSecret() {
  return getEnvString("JWT_SECRET") || EPHEMERAL_JWT_SECRET;
}

const SESSION_COOKIE_NAME = "sze_session";
const SESSION_TTL_SECONDS = 604800; // 7 days

function parseCookies(req) {
  const raw = req.headers.cookie || "";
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

function setSessionCookie(req, res, token, maxAgeSeconds = SESSION_TTL_SECONDS) {
  const proto = String(req.headers["x-forwarded-proto"] || req.protocol || "http").split(",")[0].trim().toLowerCase();
  const isHttps = proto === "https" || req.secure;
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
  res.setHeader("Set-Cookie", parts.join("; "));
}

// Strict CORS: never send wildcard '*' on authenticated endpoints.
app.use((req, res, next) => {
  const origin = req.headers.origin;
  const allowedOrigin = process.env.ALLOWED_ORIGIN || "";
  if (origin && allowedOrigin && origin === allowedOrigin) {
    res.header("Access-Control-Allow-Origin", allowedOrigin);
    res.header("Access-Control-Allow-Credentials", "true");
    res.header("Vary", "Origin");
  }
  res.header("Access-Control-Allow-Methods", "GET, POST, PATCH, DELETE, OPTIONS");
  res.header("Access-Control-Allow-Headers", "Content-Type, Authorization, X-Device-Id, X-Requested-With");
  if (req.method === "OPTIONS") return res.sendStatus(204);
  next();
});

// In-memory store for local preview (production uses Cloudflare D1 via src/worker.js).
const store = {
  settings: {},
  adminPhoneOverride: null,
  adminPasswordHash: null,
  offers: [],
  orders: [],
  dedupTransIds: new Set(), // dual C2B + SMS TransID deduplication
  c2bConfirmations: new Map(), // trans_id -> payload (strict idempotency)
  syncLogs: [],
  resellers: [],
  nextOrderId: 1,
  nextOfferId: 32,
  nextResellerId: 1,
  nextLogId: 1
};

let _darajaCache = { checkedAt: 0, ok: false, status: "unconfigured", message: "" };

function getEatDateKey(input = new Date()) {
  const ms = input instanceof Date ? input.getTime() : new Date(input).getTime();
  return new Date(ms + 3 * 3600 * 1000).toISOString().slice(0, 10);
}

function getCurrentEatWeekMonSun() {
  const nowEat = new Date(Date.now() + 3 * 3600 * 1000);
  const dow = nowEat.getUTCDay(); // 0=Sun..6=Sat
  const offsetToMon = dow === 0 ? -6 : 1 - dow;
  const mon = new Date(Date.UTC(nowEat.getUTCFullYear(), nowEat.getUTCMonth(), nowEat.getUTCDate() + offsetToMon));
  const labels = ["Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"];
  return labels.map((label, idx) => {
    const dt = new Date(mon.getTime() + idx * 86400000);
    return { day: dt.toISOString().slice(0, 10), label };
  });
}

async function checkDarajaLive(forceRefresh = false) {
  const key = getDarajaConsumerKey();
  const secret = getDarajaConsumerSecret();
  const baseUrl = getDarajaBaseUrl();
  const oauthUrl = getDarajaOAuthUrl();
  if (!key || !secret) {
    return {
      configured: false,
      baseUrl,
      oauthUrl,
      ok: false,
      status: "unconfigured",
      message: "CONSUMER_KEY / CONSUMER_SECRET not set in environment"
    };
  }
  const now = Date.now();
  if (!forceRefresh && _darajaCache.checkedAt && _darajaCache.baseUrl === baseUrl && now - _darajaCache.checkedAt < 5 * 60 * 1000) {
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
    const creds = Buffer.from(`${key}:${secret}`).toString("base64");
    const response = await fetch(DARAJA_OAUTH_URL, {
      headers: { Authorization: `Basic ${creds}` }
    });
    const data = await response.json().catch(() => ({}));
    if (!response.ok || !data.access_token) {
      throw new Error(cleanErrorMessage(data.errorMessage || data.error || `Daraja OAuth HTTP ${response.status}`));
    }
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

function claimTransId(transId) {
  const clean = String(transId || "").trim().toUpperCase();
  if (!clean) return false;
  if (store.dedupTransIds.has(clean)) return false;
  store.dedupTransIds.add(clean);
  return true;
}

function timingSafeEqualStr(a, b) {
  const bufA = Buffer.from(String(a || ""), "utf8");
  const bufB = Buffer.from(String(b || ""), "utf8");
  const max = Math.max(bufA.length, bufB.length);
  const padA = Buffer.alloc(max);
  const padB = Buffer.alloc(max);
  bufA.copy(padA);
  bufB.copy(padB);
  return crypto.timingSafeEqual(padA, padB) && bufA.length === bufB.length;
}

function hashPassword(password) {
  const salt = crypto.randomBytes(16).toString("hex");
  const hash = crypto.scryptSync(String(password), salt, 32).toString("hex");
  return `scrypt$${salt}$${hash}`;
}

function verifyPassword(password, storedHash) {
  const parts = String(storedHash || "").split("$");
  if (parts.length !== 3 || parts[0] !== "scrypt") return false;
  const derived = crypto.scryptSync(String(password), parts[1], 32).toString("hex");
  return timingSafeEqualStr(derived, parts[2]);
}

function normalizePhone(phone) {
  let digits = String(phone || "").replace(/\D/g, "");
  if (digits.startsWith("0")) digits = digits.slice(1);
  else if (digits.startsWith("254")) digits = digits.slice(3);
  if (!/^[17]\d{8}$/.test(digits)) {
    throw new Error("Enter a valid Kenyan mobile number.");
  }
  return "254" + digits;
}

function normalizeUssdTemplate(template) {
  return String(template || "*180*1*1*BF#").trim().replaceAll("{PHONE}", "BF");
}

function expandUssd(template, msisdn) {
  const digits = String(msisdn || "").replace(/\D/g, "");
  const local = digits.startsWith("254") && digits.length === 12 ? "0" + digits.slice(3) : digits;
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
    active,
    approval_status: "approved"
  };
}

function getCurrentEatWindow() {
  const eatHour = (new Date().getUTCHours() + 3) % 24;
  return eatHour >= 19 && eatHour < 23 ? "7pm-11pm" : "12am-7pm";
}

function sendError(res, status, message) {
  return res.status(status).json({ status: "ERROR", message });
}

function formatExecutionLine(_overrideSim = null) {
  return `SIM ${SINGLE_SIM_SLOT} · ${SINGLE_SIM_SUB_ID} · ${SINGLE_SIM_LABEL}`.slice(0, 120);
}

function logSync(transId, deviceId, direction, syncState, message, executionLine = null) {
  store.syncLogs.unshift({
    id: store.nextLogId++,
    trans_id: transId || null,
    device_id: deviceId || "local-preview",
    direction,
    sync_state: syncState,
    execution_line: executionLine || formatExecutionLine(),
    message: String(message || "").slice(0, 400),
    created_at: new Date().toISOString()
  });
  if (store.syncLogs.length > 200) store.syncLogs.length = 200;
}

function matchOfferByAmount(amount) {
  const win = getCurrentEatWindow();
  const num = Number(amount);
  const active = store.offers.filter((o) => o.active && o.approval_status === "approved" && Math.abs(o.price - num) < 0.01);
  return (
    active.find((o) => o.time_window === win) ||
    active.find((o) => o.time_window === "all_day") ||
    active[0] ||
    null
  );
}

function isSafeCookieOrigin(req) {
  if (["GET", "HEAD", "OPTIONS"].includes(req.method)) return true;
  if (req.headers["x-requested-with"] === "ScanfordZion") return true;
  const origin = req.headers.origin || "";
  if (!origin) return false;
  const host = req.get("host") || "";
  if (host && (origin === `http://${host}` || origin === `https://${host}`)) return true;
  const allowed = process.env.ALLOWED_ORIGIN || "";
  return Boolean(allowed && origin === allowed);
}

function authenticate(req, res, next) {
  const auth = req.headers.authorization || "";
  let token = "";
  if (auth.startsWith("Bearer ")) {
    token = auth.slice(7).trim();
    if (!token) return sendError(res, 401, "Authentication required.");
    if (process.env.DEVICE_SYNC_TOKEN && process.env.DEVICE_SYNC_TOKEN.trim() && timingSafeEqualStr(token, process.env.DEVICE_SYNC_TOKEN.trim())) {
      req.user = { role: "device", deviceId: req.headers["x-device-id"] || "redmi-14c" };
      return next();
    }
  } else {
    const cookies = parseCookies(req);
    token = cookies[SESSION_COOKIE_NAME] || "";
    if (!token) return sendError(res, 401, "Authentication required.");
    if (!isSafeCookieOrigin(req)) return sendError(res, 403, "Invalid request origin.");
  }

  try {
    req.user = jwt.verify(token, getJwtSecret());
    next();
  } catch {
    return sendError(res, 401, "Invalid or expired token.");
  }
}

function requireAdmin(req, res, next) {
  if (!req.user || req.user.role !== "admin") return sendError(res, 403, "Administrator access required.");
  next();
}

function requireDeviceOrAdmin(req, res, next) {
  if (!req.user || !["admin", "device"].includes(req.user.role)) return sendError(res, 403, "Device or admin access required.");
  next();
}

// Static assets & UI routes
app.get(["/", "/admin", "/admin.html"], (_req, res) => {
  res.sendFile(path.join(__dirname, "admin.html"));
});

app.get(["/logo.png", "/app-logo.png"], (_req, res) => {
  const logoPath = path.join(__dirname, "public", "app-logo.png");
  if (fs.existsSync(logoPath)) {
    res.type("image/png");
    res.set("Cache-Control", "public, max-age=86400");
    return res.sendFile(logoPath);
  }
  return res.status(404).end();
});

app.get(["/health", "/api/status", "/api/health"], async (req, res) => {
  const daraja = await checkDarajaLive(req.query.refresh === "1");
  res.json({
    ok: true,
    status: "OK",
    d1: false,
    d1_bound: false,
    d1_connected: false,
    binding: "DB",
    database: "scanfordzion_db",
    mode: "local_preview",
    error: "Local preview server uses in-memory storage (production Worker binds env.DB -> scanfordzion_db).",
    enterprise: store.settings.enterprise_name,
    till: store.settings.mpesa_till,
    shortcode: store.settings.mpesa_shortcode,
    dialing_line: store.settings.dialing_line_phone || "0181678731",
    offer_count: store.offers.length,
    master_enabled: Boolean(store.settings.master_enabled),
    airtime_balance_kes: typeof store.settings.airtime_balance_kes === "number" ? store.settings.airtime_balance_kes : null,
    airtime_last_checked_at: store.settings.airtime_last_checked_at || null,
    active_window: getCurrentEatWindow(),
    daraja_configured: daraja.configured,
    daraja_ok: daraja.ok,
    daraja_status: daraja.status,
    daraja_message: daraja.message,
    passkey_configured: Boolean(getMpesaPasskey()),
    jwt_configured: Boolean(getEnvString("JWT_SECRET"))
  });
});

// First-run bootstrap (when ADMIN_PASSWORD env secret is unset)
app.get("/api/admin/bootstrap-status", (_req, res) => {
  const envConfigured = Boolean(process.env.ADMIN_PHONE && process.env.ADMIN_PASSWORD);
  const claimed = Boolean(store.adminPasswordHash);
  res.json({
    status: "OK",
    env_configured: envConfigured,
    needs_bootstrap: !envConfigured && !claimed,
    d1_bound: false,
    enterprise: store.settings.enterprise_name,
    till: store.settings.mpesa_till,
    shortcode: store.settings.mpesa_shortcode
  });
});

app.post("/api/admin/bootstrap", (req, res) => {
  if (process.env.ADMIN_PHONE && process.env.ADMIN_PASSWORD) {
    return sendError(res, 403, "Admin credentials are already configured via environment secrets.");
  }
  if (store.adminPasswordHash) {
    return sendError(res, 409, "Admin account has already been claimed.");
  }
  const { phone, password } = req.body || {};
  if (!phone || !password || String(password).length < 8) {
    return sendError(res, 400, "Enter a valid Kenyan phone number and password (min 8 chars).");
  }
  let normalized;
  try {
    normalized = normalizePhone(phone);
  } catch (err) {
    return sendError(res, 400, err.message);
  }
  store.adminPhoneOverride = normalized;
  store.adminPasswordHash = hashPassword(password);
  const token = jwt.sign({ role: "admin", phone: normalized }, getJwtSecret(), { expiresIn: SESSION_TTL_SECONDS });
  setSessionCookie(req, res, token);
  logSync(null, "local-preview", "admin_action", "synced", "Claimed initial admin password");
  res.status(201).json({ status: "OK", role: "admin", phone: normalized, token });
});

app.post("/api/admin/login", (req, res) => {
  const rawPhone = String(req.body?.phone || "").trim();
  const password = String(req.body?.password || "");
  if (!rawPhone || !password) return sendError(res, 400, "Phone number and password are required.");

  let authorized = false;
  let resolvedPhone = rawPhone;

  if (process.env.ADMIN_PHONE && process.env.ADMIN_PASSWORD) {
    let phoneOk = timingSafeEqualStr(rawPhone, process.env.ADMIN_PHONE);
    if (!phoneOk) {
      try {
        phoneOk = timingSafeEqualStr(normalizePhone(rawPhone), normalizePhone(process.env.ADMIN_PHONE));
      } catch {
        phoneOk = false;
      }
    }
    if (phoneOk && timingSafeEqualStr(password, process.env.ADMIN_PASSWORD)) {
      authorized = true;
      resolvedPhone = process.env.ADMIN_PHONE;
    }
  } else if (store.adminPhoneOverride && store.adminPasswordHash) {
    let normalized = rawPhone;
    try {
      normalized = normalizePhone(rawPhone);
    } catch {
      // keep raw
    }
    if (timingSafeEqualStr(normalized, store.adminPhoneOverride) && verifyPassword(password, store.adminPasswordHash)) {
      authorized = true;
      resolvedPhone = store.adminPhoneOverride;
    }
  }

  if (!authorized) return sendError(res, 401, "Invalid administrator credentials.");
  const token = jwt.sign({ role: "admin", phone: resolvedPhone }, getJwtSecret(), { expiresIn: SESSION_TTL_SECONDS });
  setSessionCookie(req, res, token);
  res.json({ status: "OK", role: "admin", phone: resolvedPhone, token });
});

app.post("/api/admin/logout", (req, res) => {
  setSessionCookie(req, res, "", 0);
  res.json({ status: "OK", logged_out: true });
});

// Daraja C2B public callbacks with TransID idempotency
app.post("/api/mpesa/validation", (req, res) => {
  const amount = Number(req.body?.TransAmount || 0);
  if (amount <= 0) return res.json({ ResultCode: "C2B00013", ResultDesc: "Invalid Amount" });
  res.json({ ResultCode: 0, ResultDesc: "Accepted" });
});

app.post("/api/mpesa/confirmation", (req, res) => {
  const payload = req.body || {};
  const transId = String(payload.TransID || "").trim().toUpperCase();
  const amount = Number(payload.TransAmount || 0);
  if (!transId || !Number.isFinite(amount) || amount <= 0) {
    return res.status(400).json({ ResultCode: 1, ResultDesc: "Invalid confirmation payload" });
  }
  if (!claimTransId(transId) || store.c2bConfirmations.has(transId)) {
    logSync(transId, "safaricom-daraja", "daraja_c2b", "duplicate_ignored", `Duplicate C2B/SMS TransID ignored for ${transId}`);
    return res.json({ ResultCode: 0, ResultDesc: "Duplicate already processed" });
  }
  store.c2bConfirmations.set(transId, payload);
  let msisdn = String(payload.MSISDN || "").trim();
  try {
    msisdn = normalizePhone(msisdn);
  } catch {
    // keep masked
  }
  const matched = matchOfferByAmount(amount);
  const customerName = [payload.FirstName, payload.MiddleName, payload.LastName].filter(Boolean).join(" ").trim() || null;
  const execLine = formatExecutionLine(matched ? matched.sim_slot : store.settings.ussd_execution_line_sim);
  store.orders.unshift({
    id: store.nextOrderId++,
    order_reference: `SZE-${transId}`,
    trans_id: transId,
    offer_id: matched ? matched.id : null,
    offer_name: matched ? matched.name : `Unmatched KSh ${amount}`,
    category: matched ? matched.category : "data",
    customer_phone: msisdn,
    customer_name: customerName,
    amount,
    agent_kes: matched ? matched.agent_kes : 0,
    sim_slot: SINGLE_SIM_SLOT,
    ussd_code: matched && /^254[17]\d{8}$/.test(msisdn) ? expandUssd(matched.ussd_code, msisdn) : null,
    status: matched ? "queued" : "manual_review",
    channel: "ussd_single_shot",
    sync_state: "synced",
    execution_line: execLine,
    retry_count: 0,
    last_error: null,
    source_device: "daraja_c2b",
    created_at: new Date().toISOString(),
    updated_at: new Date().toISOString()
  });
  logSync(transId, "safaricom-daraja", "daraja_c2b", "synced", matched ? `Matched ${matched.name}` : "Queued for manual review", execLine);
  res.json({ ResultCode: 0, ResultDesc: "Confirmation received" });
});

// Reseller auth
app.post("/api/resellers/register", (req, res) => {
  const { name, phone, password } = req.body || {};
  if (!name || !phone || !password || String(password).length < 6) {
    return sendError(res, 400, "Name, phone number and password (min 6 chars) are required.");
  }
  let normalized;
  try {
    normalized = normalizePhone(phone);
  } catch (err) {
    return sendError(res, 400, err.message);
  }
  if (store.resellers.some((r) => r.phone === normalized)) {
    return sendError(res, 409, "A reseller with this phone number already exists.");
  }
  store.resellers.unshift({
    id: store.nextResellerId++,
    name: String(name).trim(),
    phone: normalized,
    status: "pending",
    password_hash: hashPassword(password),
    created_at: new Date().toISOString()
  });
  res.status(201).json({ status: "OK", message: "Registration received. Await administrator approval." });
});

app.post("/api/resellers/login", (req, res) => {
  const { phone, password } = req.body || {};
  if (!phone || !password) return sendError(res, 400, "Phone number and password are required.");
  let normalized;
  try {
    normalized = normalizePhone(phone);
  } catch {
    return sendError(res, 401, "Invalid login details.");
  }
  const r = store.resellers.find((x) => x.phone === normalized);
  if (!r || !verifyPassword(password, r.password_hash)) return sendError(res, 401, "Invalid login details.");
  if (r.status !== "active") return sendError(res, 403, "Account awaiting approval or suspended.");
  const token = jwt.sign({ role: "reseller", resellerId: r.id, phone: r.phone }, getJwtSecret(), { expiresIn: "12h" });
  res.json({ status: "OK", token, reseller: { id: r.id, name: r.name, phone: r.phone } });
});

// Device sync routes
app.get("/api/device/orders", authenticate, requireDeviceOrAdmin, (_req, res) => {
  res.json({ status: "OK", orders: store.orders.filter((o) => o.status === "queued").slice(0, 50) });
});

app.post("/api/device/sync", authenticate, requireDeviceOrAdmin, (req, res) => {
  const deviceId = String(req.body?.device_id || req.user.deviceId || "redmi-14c").slice(0, 80);
  const items = Array.isArray(req.body?.orders) ? req.body.orders.slice(0, 100) : [];
  let synced = 0;
  let duplicates = 0;
  let failed = 0;

  for (const item of items) {
    try {
      const transId = String(item.trans_id || "").trim().toUpperCase();
      if (!transId) { failed += 1; continue; }
      const validStatus = ["queued", "dialing", "fulfilled", "failed", "manual_review"].includes(item.status) ? item.status : "queued";
      const validChannel = ["ussd_single_shot", "accessibility_fallback", "aggregator_route_b", "manual"].includes(item.channel) ? item.channel : "ussd_single_shot";
      const itemSim = SINGLE_SIM_SLOT;
      const execLine = String(item.execution_line || formatExecutionLine(itemSim)).slice(0, 120);
      const existing = store.orders.find((o) => o.trans_id === transId);
      if (existing) {
        if (
          ["queued", "dialing"].includes(existing.status) &&
          ["dialing", "fulfilled", "failed", "manual_review"].includes(validStatus) &&
          validStatus !== existing.status
        ) {
          const prev = existing.status;
          existing.status = validStatus;
          existing.channel = validChannel;
          existing.sim_slot = itemSim;
          existing.execution_line = execLine;
          existing.last_error = validStatus === "fulfilled" ? null : (item.last_error ? String(item.last_error).slice(0, 300) : existing.last_error);
          existing.sync_state = "synced";
          existing.source_device = deviceId;
          existing.updated_at = new Date().toISOString();
          synced += 1;
          logSync(transId, deviceId, "device_to_d1", "synced", `Order ${transId} transitioned ${prev} -> ${validStatus}`, execLine);
          continue;
        }
        duplicates += 1;
        logSync(transId, deviceId, "device_to_d1", "duplicate_ignored", `Duplicate TransID ${transId} blocked by dedup_transids (C2B/SMS)`);
        continue;
      }
      if (!claimTransId(transId)) {
        duplicates += 1;
        logSync(transId, deviceId, "device_to_d1", "duplicate_ignored", `Duplicate TransID ${transId} blocked by dedup_transids (C2B/SMS)`);
        continue;
      }
      const msisdn = normalizePhone(item.customer_phone);
      const amount = Number(item.amount || 0);
      if (!Number.isFinite(amount) || amount <= 0) { failed += 1; continue; }
      const matched = item.offer_id
        ? store.offers.find((o) => o.id === Number(item.offer_id))
        : matchOfferByAmount(amount);
      store.orders.unshift({
        id: store.nextOrderId++,
        order_reference: `DEV-${transId}`,
        trans_id: transId,
        offer_id: matched ? matched.id : null,
        offer_name: String(item.offer_name || (matched ? matched.name : `Amount KSh ${amount}`)).slice(0, 120),
        category: matched ? matched.category : "data",
        customer_phone: msisdn,
        customer_name: item.customer_name || null,
        amount,
        agent_kes: matched ? matched.agent_kes : Number(item.agent_kes || 0),
        sim_slot: itemSim,
        ussd_code: item.ussd_code || (matched ? expandUssd(matched.ussd_code, msisdn) : null),
        status: validStatus,
        channel: validChannel,
        sync_state: "synced",
        execution_line: execLine,
        retry_count: 0,
        last_error: item.last_error || null,
        source_device: deviceId,
        created_at: new Date().toISOString(),
        updated_at: new Date().toISOString()
      });
      synced += 1;
      logSync(transId, deviceId, "device_to_d1", "synced", `Synced offline SMS order ${transId}`, execLine);
    } catch {
      failed += 1;
    }
  }
  res.json({ status: "OK", synced, duplicates, failed, device_id: deviceId });
});

app.post("/api/device/orders/status", authenticate, requireDeviceOrAdmin, (req, res) => {
  const body = req.body || {};
  const transId = String(body.trans_id || "").trim().toUpperCase();
  const orderId = body.order_id !== undefined && body.order_id !== null ? Number(body.order_id) : null;
  const nextStatus = String(body.status || "").trim().toLowerCase();
  if (!["queued", "dialing", "fulfilled", "failed", "manual_review"].includes(nextStatus)) {
    return sendError(res, 400, "Invalid order status.");
  }
  const existing = transId
    ? store.orders.find((o) => o.trans_id === transId)
    : (orderId ? store.orders.find((o) => o.id === orderId) : null);
  if (!existing) return sendError(res, 404, "Order not found.");

  const prev = existing.status;
  existing.status = nextStatus;
  if (["ussd_single_shot", "accessibility_fallback", "aggregator_route_b", "manual"].includes(body.channel)) {
    existing.channel = body.channel;
  }
  existing.sim_slot = SINGLE_SIM_SLOT;
  existing.execution_line = String(body.execution_line || existing.execution_line || formatExecutionLine()).slice(0, 120);
  existing.last_error = nextStatus === "fulfilled"
    ? null
    : (body.last_error !== undefined && body.last_error !== null ? String(body.last_error).slice(0, 300) : existing.last_error);
  existing.sync_state = "synced";
  existing.source_device = String(body.device_id || req.user.deviceId || "redmi-14c").slice(0, 80);
  existing.updated_at = new Date().toISOString();
  const responseText = body.response_text !== undefined && body.response_text !== null
    ? String(body.response_text).replace(/[\r\n]+/g, " ").trim().slice(0, 220)
    : "";
  const detailSuffix = responseText ? ` | ${responseText}` : "";
  logSync(existing.trans_id, existing.source_device, "device_to_d1", "synced", `Dispatch ${existing.trans_id}: ${prev} -> ${nextStatus}${detailSuffix}`, existing.execution_line);
  res.json({ status: "OK", order: existing });
});

app.post("/api/device/airtime", authenticate, requireDeviceOrAdmin, (req, res) => {
  const bal = Number(req.body?.balance_kes);
  if (!Number.isFinite(bal) || bal < 0 || bal > 10000000) {
    return sendError(res, 400, "Provide a valid non-negative balance_kes.");
  }
  const checkedAt = req.body?.checked_at ? String(req.body.checked_at).slice(0, 64) : new Date().toISOString();
  const source = String(req.body?.source || "ussd_144").slice(0, 40);
  store.settings.airtime_balance_kes = Number(bal.toFixed(2));
  store.settings.airtime_last_checked_at = checkedAt;
  store.settings.airtime_last_source = source;
  logSync(null, String(req.body?.device_id || req.user.deviceId || "redmi-14c").slice(0, 80), "device_to_d1", "synced", `Airtime balance updated: KSh ${bal.toFixed(2)} (${source})`, formatExecutionLine());
  res.json({ status: "OK", airtime_balance_kes: store.settings.airtime_balance_kes, airtime_last_checked_at: checkedAt, source });
});

// Protected offers
app.get("/api/offers", authenticate, (req, res) => {
  const { category, window: win } = req.query;
  const offers = store.offers.filter(
    (o) => (!category || category === "all" || o.category === category) && (!win || win === "all" || o.time_window === win)
  );
  res.json({ status: "OK", offers });
});

app.get("/api/admin/me", authenticate, requireAdmin, (req, res) => {
  res.json({
    status: "OK",
    role: "admin",
    phone: req.user.phone,
    enterprise: store.settings.enterprise_name,
    till: store.settings.mpesa_till,
    shortcode: store.settings.mpesa_shortcode
  });
});

app.get("/api/admin/settings", authenticate, requireAdmin, (_req, res) => {
  res.json({ status: "OK", settings: store.settings });
});

app.patch("/api/admin/settings", authenticate, requireAdmin, (req, res) => {
  const body = req.body || {};
  ["master_enabled", "accessibility_fallback_enabled", "aggregator_route_b_enabled", "sms_auto_parse_enabled"].forEach((k) => {
    if (typeof body[k] === "boolean") store.settings[k] = body[k];
  });
  ["wake_lock_seconds", "max_retries"].forEach((k) => {
    if (body[k] !== undefined && Number.isFinite(Number(body[k]))) store.settings[k] = Number(body[k]);
  });
  if (body.airtime_balance_kes !== undefined && body.airtime_balance_kes !== null) {
    const bal = Number(body.airtime_balance_kes);
    if (Number.isFinite(bal) && bal >= 0 && bal <= 10000000) {
      store.settings.airtime_balance_kes = Number(bal.toFixed(2));
      store.settings.airtime_last_checked_at = new Date().toISOString();
    }
  }
  // Single-SIM lock: SIM 1 (sub-1, 0181678731)
  store.settings.active_sim_data = SINGLE_SIM_SLOT;
  store.settings.active_sim_tunukiwa = SINGLE_SIM_SLOT;
  store.settings.ussd_execution_line_sim = SINGLE_SIM_SLOT;
  store.settings.ussd_execution_line_sub_id = SINGLE_SIM_SUB_ID;
  store.settings.ussd_execution_line_label = SINGLE_SIM_LABEL;
  logSync(null, "admin-console", "admin_action", "synced", `Updated settings (SIM 1 locked): ${Object.keys(body).join(", ")}`, formatExecutionLine());
  res.json({ status: "OK", settings: store.settings });
});

app.get("/api/admin/daraja-check", authenticate, requireAdmin, async (_req, res) => {
  const daraja = await checkDarajaLive(true);
  res.status(daraja.ok ? 200 : 400).json({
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
  });
});

app.get("/api/admin/overview", authenticate, requireAdmin, async (req, res) => {
  const fulfilled = store.orders.filter((o) => o.status === "fulfilled");
  const revenue = fulfilled.reduce((acc, o) => acc + Number(o.amount || 0), 0);
  const cost = fulfilled.reduce((acc, o) => acc + Number(o.agent_kes || 0), 0);
  const todayEat = getEatDateKey();
  const airtimeUsedToday = fulfilled
    .filter((o) => getEatDateKey(o.created_at) === todayEat)
    .reduce((acc, o) => acc + Number(o.agent_kes || 0), 0);
  const daraja = await checkDarajaLive(req.query.refresh === "1");
  res.json({
    ok: true,
    status: "OK",
    d1: false,
    d1_bound: false,
    d1_connected: false,
    binding: "DB",
    database: "scanfordzion_db",
    mode: "local_preview",
    enterprise: store.settings.enterprise_name,
    till: store.settings.mpesa_till,
    shortcode: store.settings.mpesa_shortcode,
    dialing_line: store.settings.dialing_line_phone || "0181678731",
    active_window: getCurrentEatWindow(),
    daraja_configured: daraja.configured,
    daraja_ok: daraja.ok,
    daraja_status: daraja.status,
    daraja_message: daraja.message,
    passkey_configured: Boolean(getMpesaPasskey()),
    offer_count: store.offers.length,
    settings: store.settings,
    summary: {
      total_orders: store.orders.length,
      fulfilled: fulfilled.length,
      queued: store.orders.filter((o) => o.status === "queued").length,
      dialing: store.orders.filter((o) => o.status === "dialing").length,
      failed: store.orders.filter((o) => o.status === "failed").length,
      manual_review: store.orders.filter((o) => o.status === "manual_review").length,
      revenue_kes: revenue,
      agent_cost_kes: cost,
      profit_kes: Math.max(0, revenue - cost),
      airtime_used_today_kes: airtimeUsedToday,
      synced_count: store.orders.filter((o) => o.sync_state === "synced").length,
      local_pending: store.orders.filter((o) => ["local_only", "pending_sync"].includes(o.sync_state)).length
    },
    recent_orders: store.orders.slice(0, 8)
  });
});

app.get("/api/orders", authenticate, requireAdmin, (req, res) => {
  const { status, sync_state: syncState, q } = req.query;
  const query = String(q || "").trim().toLowerCase();
  const filtered = store.orders.filter((o) => {
    if (status && status !== "all" && o.status !== status) return false;
    if (syncState && syncState !== "all" && o.sync_state !== syncState) return false;
    if (query) {
      const hay = `${o.trans_id || ""} ${o.order_reference || ""} ${o.customer_phone || ""} ${o.offer_name || ""}`.toLowerCase();
      if (!hay.includes(query)) return false;
    }
    return true;
  });
  res.json({ status: "OK", orders: filtered.slice(0, 200) });
});

app.post("/api/orders", authenticate, requireAdmin, (req, res) => {
  const { customer_phone: rawPhone, offer_id: offerId, customer_name: customerName } = req.body || {};
  let msisdn;
  try {
    msisdn = normalizePhone(rawPhone);
  } catch (err) {
    return sendError(res, 400, err.message);
  }
  const offer = store.offers.find((o) => o.id === Number(offerId));
  if (!offer) return sendError(res, 404, "Selected offer not found.");
  const transId = String(req.body?.trans_id || `QBF${Date.now().toString(36).toUpperCase()}`).trim().toUpperCase();
  const expanded = expandUssd(offer.ussd_code, msisdn);
  const execSim = SINGLE_SIM_SLOT;
  const execLine = String(req.body?.execution_line || formatExecutionLine(execSim)).slice(0, 120);
  const order = {
    id: store.nextOrderId++,
    order_reference: `SZE-${transId}`,
    trans_id: transId,
    offer_id: offer.id,
    offer_name: offer.name,
    category: offer.category,
    customer_phone: msisdn,
    customer_name: customerName ? String(customerName).trim().slice(0, 100) : null,
    amount: offer.price,
    agent_kes: offer.agent_kes,
    sim_slot: execSim,
    ussd_code: expanded,
    status: "queued",
    channel: "ussd_single_shot",
    sync_state: "synced",
    execution_line: execLine,
    retry_count: 0,
    last_error: null,
    source_device: "admin_quick_bf",
    created_at: new Date().toISOString(),
    updated_at: new Date().toISOString()
  };
  claimTransId(transId);
  store.orders.unshift(order);
  logSync(transId, "admin-console", "admin_action", "synced", `Queued Quick BF ${offer.name} -> ${msisdn}`, execLine);
  res.status(201).json({ status: "OK", order, ussd: expanded, execution_line: execLine });
});

app.patch("/api/orders/:id/retry", authenticate, requireAdmin, (req, res) => {
  const order = store.orders.find((o) => o.id === Number(req.params.id));
  if (!order) return sendError(res, 404, "Order not found.");
  order.status = "queued";
  order.retry_count += 1;
  order.last_error = null;
  order.updated_at = new Date().toISOString();
  logSync(order.trans_id, "admin-console", "admin_action", "synced", `Manual retry queued for ${order.trans_id}`);
  res.json({ status: "OK", order });
});

function csvEscapeCell(value) {
  const str = String(value ?? "");
  if (/[",\r\n]/.test(str)) return `"${str.replaceAll('"', '""')}"`;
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
        if (text[i + 1] === '"') { cell += '"'; i += 1; } else { inQuotes = false; }
      } else { cell += ch; }
    } else if (ch === '"') {
      inQuotes = true;
    } else if (ch === ",") {
      row.push(cell.trim()); cell = "";
    } else if (ch === "\n" || ch === "\r") {
      if (ch === "\r" && text[i + 1] === "\n") i += 1;
      row.push(cell.trim());
      if (row.some((c) => c !== "")) rows.push(row);
      row = []; cell = "";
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
    headers.forEach((h, idx) => { if (h) obj[h] = cols[idx] ?? ""; });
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

app.get(["/api/admin/offers/export", "/api/offers/export"], authenticate, requireAdmin, (req, res) => {
  const format = String(req.query.format || "json").toLowerCase();
  const offers = store.offers.map((o) => ({
    id: o.id,
    code: o.code,
    name: o.name,
    category: o.category,
    price: Number(o.price),
    agent_kes: Number(o.agent_kes),
    ussd_code: o.ussd_code,
    time_window: o.time_window,
    sim_slot: Number(o.sim_slot || 1),
    validity: o.validity,
    retry_limit: Number(o.retry_limit ?? 2),
    active: Boolean(o.active)
  }));

  if (format === "csv") {
    const headers = ["code", "name", "category", "price", "agent_kes", "ussd_code", "time_window", "sim_slot", "validity", "retry_limit", "active"];
    const lines = [headers.join(","), ...offers.map((o) => headers.map((h) => csvEscapeCell(o[h])).join(","))];
    res.set("Content-Type", "text/csv; charset=utf-8");
    res.set("Content-Disposition", 'attachment; filename="scanfordzion-offers.csv"');
    return res.send(lines.join("\n"));
  }
  res.set("Content-Disposition", 'attachment; filename="scanfordzion-offers.json"');
  res.json({
    status: "OK",
    enterprise: store.settings.enterprise_name,
    till: store.settings.mpesa_till,
    shortcode: store.settings.mpesa_shortcode,
    count: offers.length,
    offers
  });
});

app.post("/api/admin/offers/import", authenticate, requireAdmin, (req, res) => {
  let list;
  let importFormat = "json";
  if (typeof req.body === "string") {
    list = parseCsvRows(req.body);
    importFormat = "csv";
  } else if (req.body && typeof req.body.csv === "string" && req.body.csv.trim()) {
    list = parseCsvRows(req.body.csv);
    importFormat = "csv";
  } else {
    list = Array.isArray(req.body) ? req.body : req.body?.offers;
  }
  if (!Array.isArray(list) || list.length === 0 || list.length > 200) {
    return sendError(res, 400, "Provide 1 to 200 offers as JSON array or CSV.");
  }
  const validated = [];
  const activeKeys = new Set();
  for (let i = 0; i < list.length; i += 1) {
    let item;
    try {
      item = validateOfferInput(list[i], i + 1);
    } catch (err) {
      return sendError(res, 400, err.message);
    }
    if (item.active) {
      const key = `${item.price}|${item.time_window}`;
      if (activeKeys.has(key)) {
        return sendError(res, 409, `Duplicate active price/window (${item.price} KES · ${item.time_window}) in import.`);
      }
      activeKeys.add(key);
    }
    validated.push({
      ...item,
      retry_limit: Math.max(0, Math.min(5, Number(list[i]?.retry_limit ?? 2) || 2))
    });
  }
  for (const item of validated) {
    const existing = store.offers.find((o) => o.code === item.code);
    if (existing) {
      Object.assign(existing, item);
    } else {
      store.offers.push({ id: store.nextOfferId++, ...item });
    }
  }
  store.offers.sort((a, b) => a.category.localeCompare(b.category) || a.price - b.price);
  logSync(null, "admin-console", "admin_action", "synced", `Imported ${validated.length} offers via ${importFormat.toUpperCase()} (BF template normalized)`);
  res.json({ status: "OK", format: importFormat, imported: validated.length, offers: store.offers });
});

app.post("/api/admin/offers/reset-seed", authenticate, requireAdmin, async (_req, res) => {
  const mod = await import("./src/offers-data.js");
  store.offers = mod.BINGWA_OFFERS.map((o) => ({ ...o }));
  store.nextOfferId = Math.max(32, ...store.offers.map((o) => o.id + 1));
  logSync(null, "admin-console", "admin_action", "synced", "Restored canonical 31 Bingwa Sokoni seed offers");
  res.json({ status: "OK", offers: store.offers });
});

app.post("/api/admin/offers", authenticate, requireAdmin, (req, res) => {
  let item;
  try {
    item = validateOfferInput(req.body || {}, store.nextOfferId);
  } catch (err) {
    return sendError(res, 400, err.message);
  }
  const retryLimit = Math.max(0, Math.min(5, Number(req.body?.retry_limit ?? 2) || 2));
  const dup = store.offers.some((o) => o.active && item.active && o.price === item.price && o.time_window === item.time_window);
  if (dup) return sendError(res, 409, "Another active offer already uses this price and time window.");
  const created = { id: store.nextOfferId++, ...item, retry_limit: retryLimit };
  store.offers.push(created);
  store.offers.sort((a, b) => a.category.localeCompare(b.category) || a.price - b.price);
  logSync(null, "admin-console", "admin_action", "synced", `Added offer ${created.name} (KSh ${created.price})`, formatExecutionLine(created.sim_slot));
  res.status(201).json({ status: "OK", offer: created });
});

app.post("/api/admin/offers/transfer", authenticate, requireAdmin, (req, res) => {
  const targetSim = SINGLE_SIM_SLOT;
  const category = String(req.body?.category || "all").toLowerCase();
  let updated = 0;
  for (const o of store.offers) {
    if (category === "all" || o.category === category) {
      o.sim_slot = targetSim;
      updated += 1;
    }
  }
  logSync(null, "admin-console", "admin_action", "synced", `Transferred ${updated} (${category}) offers to SIM ${targetSim}`, formatExecutionLine(targetSim));
  res.json({ status: "OK", updated, offers: store.offers });
});

app.delete("/api/admin/offers/:id", authenticate, requireAdmin, (req, res) => {
  const id = Number(req.params.id);
  const idx = store.offers.findIndex((o) => o.id === id);
  if (idx === -1) return sendError(res, 404, "Offer not found.");
  const [removed] = store.offers.splice(idx, 1);
  logSync(null, "admin-console", "admin_action", "synced", `Deleted offer ${removed.name}`, formatExecutionLine());
  res.json({ status: "OK", deleted_id: id });
});

app.patch("/api/admin/offers/:id", authenticate, requireAdmin, (req, res) => {
  const offer = store.offers.find((o) => o.id === Number(req.params.id));
  if (!offer) return sendError(res, 404, "Offer not found.");
  const b = req.body || {};
  const nextPrice = b.price !== undefined ? Number(b.price) : offer.price;
  const nextAgent = b.agent_kes !== undefined ? Number(b.agent_kes) : offer.agent_kes;
  const nextWindow = ["12am-7pm", "7pm-11pm", "all_day"].includes(b.time_window) ? b.time_window : offer.time_window;
  if (!Number.isFinite(nextPrice) || nextPrice <= 0 || !Number.isFinite(nextAgent) || nextAgent < 0) {
    return sendError(res, 400, "Invalid price or agent_kes value.");
  }
  const dup = store.offers.some((o) => o.id !== offer.id && o.active && o.price === nextPrice && o.time_window === nextWindow);
  if (dup) return sendError(res, 409, "Another active offer already uses this price and time window.");
  if (typeof b.name === "string" && b.name.trim()) offer.name = b.name.trim();
  offer.price = nextPrice;
  offer.agent_kes = nextAgent;
  offer.time_window = nextWindow;
  offer.sim_slot = SINGLE_SIM_SLOT;
  if (typeof b.ussd_code === "string" && b.ussd_code.trim()) offer.ussd_code = normalizeUssdTemplate(b.ussd_code);
  if (typeof b.active === "boolean") offer.active = b.active;
  if (b.retry_limit !== undefined) offer.retry_limit = Math.max(0, Math.min(5, Number(b.retry_limit) || 0));
  res.json({ status: "OK", offer });
});

app.patch("/api/admin/offers/:id/active", authenticate, requireAdmin, (req, res) => {
  const offer = store.offers.find((o) => o.id === Number(req.params.id));
  if (!offer) return sendError(res, 404, "Offer not found.");
  if (typeof req.body?.active !== "boolean") return sendError(res, 400, "active must be a boolean.");
  offer.active = req.body.active;
  res.json({ status: "OK", offer });
});

app.get("/api/admin/stats", authenticate, requireAdmin, (_req, res) => {
  const byCat = new Map();
  const byDay = new Map();
  const hourly = [];
  for (let h = 0; h < 24; h += 2) {
    hourly.push({ bucket: h, label: `${String(h).padStart(2, "0")}:00`, orders: 0, fulfilled: 0, revenue_kes: 0, profit_kes: 0 });
  }
  const todayEat = getEatDateKey();

  for (const o of store.orders) {
    const c = byCat.get(o.category) || { category: o.category, orders: 0, fulfilled: 0, revenue_kes: 0, agent_kes: 0 };
    c.orders += 1;
    if (o.status === "fulfilled") {
      c.fulfilled += 1;
      c.revenue_kes += Number(o.amount || 0);
      c.agent_kes += Number(o.agent_kes || 0);
    }
    byCat.set(o.category, c);

    const day = getEatDateKey(o.created_at);
    const d = byDay.get(day) || { day, orders: 0, fulfilled: 0, revenue_kes: 0, agent_kes: 0, profit_kes: 0 };
    d.orders += 1;
    if (o.status === "fulfilled") {
      d.fulfilled += 1;
      d.revenue_kes += Number(o.amount || 0);
      d.agent_kes += Number(o.agent_kes || 0);
      d.profit_kes += Number(o.amount || 0) - Number(o.agent_kes || 0);
    }
    byDay.set(day, d);

    if (day === todayEat) {
      const eatHour = (new Date(o.created_at).getUTCHours() + 3) % 24;
      const idx = Math.floor(eatHour / 2);
      if (hourly[idx]) {
        hourly[idx].orders += 1;
        if (o.status === "fulfilled") {
          hourly[idx].fulfilled += 1;
          hourly[idx].revenue_kes += Number(o.amount || 0);
          hourly[idx].profit_kes += Number(o.amount || 0) - Number(o.agent_kes || 0);
        }
      }
    }
  }

  const weeklyMonSun = getCurrentEatWeekMonSun().map(({ day, label }) => {
    const hit = byDay.get(day);
    return hit
      ? { ...hit, day, label }
      : { day, label, orders: 0, fulfilled: 0, revenue_kes: 0, agent_kes: 0, profit_kes: 0 };
  });

  const daily7 = [];
  for (let i = 6; i >= 0; i -= 1) {
    const dayKey = getEatDateKey(Date.now() - i * 86400000);
    const hit = byDay.get(dayKey);
    daily7.push(
      hit
        ? { ...hit, label: dayKey.slice(5) }
        : { day: dayKey, label: dayKey.slice(5), orders: 0, fulfilled: 0, revenue_kes: 0, agent_kes: 0, profit_kes: 0 }
    );
  }

  const todayHit = byDay.get(todayEat);
  res.json({
    ok: true,
    status: "OK",
    d1: false,
    binding: "DB",
    by_category: Array.from(byCat.values()),
    daily: Array.from(byDay.values()).slice(-14),
    daily_7: daily7,
    weekly_mon_sun: weeklyMonSun,
    hourly,
    airtime_used_today_kes: todayHit ? Number(todayHit.agent_kes || 0) : 0
  });
});

app.get("/api/admin/clients", authenticate, requireAdmin, (_req, res) => {
  const map = new Map();
  for (const o of store.orders) {
    const c = map.get(o.customer_phone) || {
      phone: o.customer_phone,
      name: o.customer_name || null,
      order_count: 0,
      total_kes: 0,
      last_offer: o.offer_name,
      last_seen: o.created_at
    };
    c.order_count += 1;
    if (o.status === "fulfilled") c.total_kes += Number(o.amount || 0);
    if (o.created_at > c.last_seen) {
      c.last_seen = o.created_at;
      c.last_offer = o.offer_name;
    }
    map.set(o.customer_phone, c);
  }
  res.json({ status: "OK", clients: Array.from(map.values()).slice(0, 100) });
});

app.get("/api/admin/sync-logs", authenticate, requireAdmin, (_req, res) => {
  res.json({ status: "OK", logs: store.syncLogs.slice(0, 50) });
});

app.get("/api/admin/resellers", authenticate, requireAdmin, (_req, res) => {
  res.json({
    status: "OK",
    resellers: store.resellers.map(({ password_hash, ...pub }) => pub)
  });
});

app.patch("/api/admin/resellers/:id/status", authenticate, requireAdmin, (req, res) => {
  const r = store.resellers.find((x) => x.id === Number(req.params.id));
  if (!r) return sendError(res, 404, "Reseller not found.");
  const status = req.body?.status === "approved" ? "active" : req.body?.status;
  if (!["active", "pending", "suspended"].includes(status)) return sendError(res, 400, "Invalid status.");
  r.status = status;
  const { password_hash, ...pub } = r;
  res.json({ status: "OK", reseller: pub });
});

const PORT = Number(process.env.PORT) || 3000;

async function start() {
  const mod = await import("./src/offers-data.js");
  store.offers = mod.BINGWA_OFFERS.map((o) => ({ ...o }));
  store.settings = {
    ...mod.DEFAULT_SETTINGS,
    enterprise_name: process.env.ENTERPRISE_NAME || mod.DEFAULT_SETTINGS.enterprise_name,
    mpesa_till: process.env.MPESA_TILL || mod.DEFAULT_SETTINGS.mpesa_till,
    mpesa_shortcode: process.env.MPESA_SHORTCODE || mod.DEFAULT_SETTINGS.mpesa_shortcode
  };

  app.listen(PORT, "0.0.0.0", () => {
    console.log(`Scanford Zion Enterprise Bingwa Auto running on port ${PORT}`);
  });
}

start().catch((err) => {
  console.error("Failed to start server:", err);
  process.exit(1);
});
