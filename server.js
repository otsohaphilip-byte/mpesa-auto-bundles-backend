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

function isDarajaConfigured() {
  return Boolean(getDarajaConsumerKey() && getDarajaConsumerSecret());
}

// Ephemeral in-memory signing secret fallback for unconfigured local preview only.
const EPHEMERAL_JWT_SECRET = crypto.randomBytes(32).toString("base64");
function getJwtSecret() {
  return getEnvString("JWT_SECRET") || EPHEMERAL_JWT_SECRET;
}

// Strict CORS: never send wildcard '*' on authenticated endpoints.
app.use((req, res, next) => {
  const origin = req.headers.origin;
  const allowedOrigin = process.env.ALLOWED_ORIGIN || "";
  if (origin && allowedOrigin && origin === allowedOrigin) {
    res.header("Access-Control-Allow-Origin", allowedOrigin);
    res.header("Vary", "Origin");
  }
  res.header("Access-Control-Allow-Methods", "GET, POST, PATCH, DELETE, OPTIONS");
  res.header("Access-Control-Allow-Headers", "Content-Type, Authorization, X-Device-Id");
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
  c2bConfirmations: new Map(), // trans_id -> payload (strict idempotency)
  syncLogs: [],
  resellers: [],
  nextOrderId: 1,
  nextOfferId: 32,
  nextResellerId: 1,
  nextLogId: 1
};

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
  return String(template || "*180*5*2*BF*1*1#").trim().replaceAll("{PHONE}", "BF");
}

function expandUssd(template, _msisdn) {
  return normalizeUssdTemplate(template);
}

const USSD_ERROR_PATTERNS = [
  "invalid choice", "invalid option", "invalid input", "invalid number", "invalid code", "invalid msisdn",
  "incorrect", "unknown application", "connection problem", "mmi code", "not allowed", "not registered",
  "unsuccessful", "unable to process", "cannot process", "service unavailable", "insufficient", "not enough",
  "try again", "failed", "error", "blocked", "suspended", "expired", "cancelled", "canceled"
];
const USSD_UNCONFIRMED_PATTERNS = [
  "silent code=", "call launched", "visible sim ", "enter phone", "enter number", "enter msisdn",
  "enter amount", "reply with", "select option", "choose an option", "no confirmation"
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

function getEatDateKey(rawInput = null) {
  const d = rawInput ? new Date(rawInput) : new Date();
  if (Number.isNaN(d.getTime())) return null;
  return new Date(d.getTime() + 3 * 3600000).toISOString().slice(0, 10);
}

function getEatWeekMonSun() {
  const nowEat = new Date(Date.now() + 3 * 3600000);
  const dow = nowEat.getUTCDay();
  const offsetFromMon = (dow + 6) % 7;
  const monUtcMs = Date.UTC(nowEat.getUTCFullYear(), nowEat.getUTCMonth(), nowEat.getUTCDate() - offsetFromMon);
  const labels = ["Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"];
  return labels.map((label, idx) => ({
    day: new Date(monUtcMs + idx * 86400000).toISOString().slice(0, 10),
    label,
    orders: 0,
    fulfilled: 0,
    revenue_kes: 0,
    agent_kes: 0,
    profit_kes: 0
  }));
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

function formatExecutionLine(overrideSim = null) {
  const sim = Number(overrideSim) === 2 ? 2 : Number(overrideSim) === 1 ? 1 : Number(store.settings.ussd_execution_line_sim || 1);
  const subId = String(store.settings.ussd_execution_line_sub_id || `sub-${sim}`).trim();
  const defaultLabel = sim === 1 ? "0181678731 · Safaricom KE" : `Agent Line ${sim}`;
  const label = String(store.settings.ussd_execution_line_label || defaultLabel).trim();
  return `SIM ${sim} · ${subId} · ${label}`.slice(0, 120);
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

function authenticate(req, res, next) {
  const auth = req.headers.authorization || "";
  if (!auth.startsWith("Bearer ")) return sendError(res, 401, "Authentication required.");
  const token = auth.slice(7).trim();
  if (!token) return sendError(res, 401, "Authentication required.");

  if (process.env.DEVICE_SYNC_TOKEN && process.env.DEVICE_SYNC_TOKEN.trim() && timingSafeEqualStr(token, process.env.DEVICE_SYNC_TOKEN.trim())) {
    req.user = { role: "device", deviceId: req.headers["x-device-id"] || "redmi-14c" };
    return next();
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

app.get("/health", (_req, res) => {
  res.json({
    status: "OK",
    enterprise: store.settings.enterprise_name,
    till: store.settings.mpesa_till,
    shortcode: store.settings.mpesa_shortcode,
    d1_bound: false,
    d1_connected: false,
    mode: "local_preview",
    master_enabled: Boolean(store.settings.master_enabled),
    active_window: getCurrentEatWindow(),
    daraja_configured: isDarajaConfigured(),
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
    d1_connected: false,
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
  const token = jwt.sign({ role: "admin", phone: normalized }, getJwtSecret(), { expiresIn: "12h" });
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
  const token = jwt.sign({ role: "admin", phone: resolvedPhone }, getJwtSecret(), { expiresIn: "7d" });
  res.json({ status: "OK", role: "admin", phone: resolvedPhone, token });
});

app.post("/api/admin/logout", (_req, res) => {
  res.json({ status: "OK" });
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
  if (store.c2bConfirmations.has(transId)) {
    logSync(transId, "safaricom-daraja", "daraja_c2b", "duplicate_ignored", `Duplicate C2B confirmation ignored for ${transId}`);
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
    sim_slot: matched ? matched.sim_slot : 1,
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
      if (store.orders.some((o) => o.trans_id === transId)) {
        duplicates += 1;
        logSync(transId, deviceId, "device_to_d1", "duplicate_ignored", `Duplicate TransID ${transId} skipped`);
        continue;
      }
      const msisdn = normalizePhone(item.customer_phone);
      const amount = Number(item.amount || item.bingwa_price_kes || 0);
      if (!Number.isFinite(amount) || amount <= 0) { failed += 1; continue; }
      const matched = item.offer_id
        ? store.offers.find((o) => o.id === Number(item.offer_id))
        : matchOfferByAmount(amount);
      const itemSim = Number(item.sim_slot || (matched ? matched.sim_slot : 1)) === 2 ? 2 : 1;
      const execLine = String(item.execution_line || formatExecutionLine(itemSim)).slice(0, 120);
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
        agent_kes: matched ? matched.agent_kes : Number(item.safaricom_price_kes ?? item.agent_kes ?? 0),
        sim_slot: itemSim,
        ussd_code: item.ussd_code || (matched ? expandUssd(matched.ussd_code, msisdn) : null),
        status: ["queued", "dialing", "fulfilled", "failed", "manual_review"].includes(item.status) ? item.status : "queued",
        channel: ["ussd_single_shot", "accessibility_fallback", "aggregator_route_b", "manual"].includes(item.channel) ? item.channel : "ussd_single_shot",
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

// Protected offers
app.get("/api/offers", authenticate, (req, res) => {
  const { category, window: win } = req.query;
  const offers = store.offers
    .filter((o) => (!category || category === "all" || o.category === category) && (!win || win === "all" || o.time_window === win))
    .map(decorateOfferRow);
  res.json({ status: "OK", offers });
});

app.get("/api/offers/export", authenticate, (_req, res) => {
  const active = store.offers.filter((o) => o.active !== false && o.active !== 0).map(formatOfferExportRow);
  res.json(active);
});

app.post("/api/offers/replace", authenticate, requireAdmin, (req, res) => {
  const list = Array.isArray(req.body) ? req.body : req.body?.offers;
  if (!Array.isArray(list) || list.length === 0 || list.length > 200) {
    return sendError(res, 400, "Provide a JSON array containing 1 to 200 offers.");
  }
  const validated = [];
  const seenCodes = new Set();
  for (let i = 0; i < list.length; i += 1) {
    let item;
    try {
      item = validateOfferInput(list[i], i + 1);
    } catch (err) {
      return sendError(res, 400, err.message);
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
  store.nextOfferId = 1;
  store.offers = validated.map((item) => ({ id: store.nextOfferId++, ...item }));
  const offers = store.offers.map(decorateOfferRow);
  logSync(null, "admin-console", "admin_action", "synced", `Replaced offers catalog verbatim with ${offers.length} offers`);
  res.json({ status: "OK", count: offers.length, imported: offers.length, offers });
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
  ["active_sim_data", "active_sim_tunukiwa", "ussd_execution_line_sim", "wake_lock_seconds", "max_retries"].forEach((k) => {
    if (body[k] !== undefined && Number.isFinite(Number(body[k]))) store.settings[k] = Number(body[k]);
  });
  ["ussd_execution_line_sub_id", "ussd_execution_line_label"].forEach((k) => {
    if (typeof body[k] === "string" && body[k].trim()) store.settings[k] = body[k].trim().slice(0, 80);
  });
  logSync(null, "admin-console", "admin_action", "synced", `Updated settings: ${Object.keys(body).join(", ")}`, formatExecutionLine());
  res.json({ status: "OK", settings: store.settings });
});

app.get("/api/admin/daraja-check", authenticate, requireAdmin, async (_req, res) => {
  const key = getDarajaConsumerKey();
  const secret = getDarajaConsumerSecret();
  if (!key || !secret) return sendError(res, 400, "Daraja credentials are not configured in environment secrets.");
  try {
    const baseUrl = (getEnvString("DARAJA_BASE_URL") || "https://sandbox.safaricom.co.ke").replace(/\/+$/, "");
    const creds = Buffer.from(`${key}:${secret}`).toString("base64");
    const response = await fetch(`${baseUrl}/oauth/v1/generate?grant_type=client_credentials`, {
      headers: { Authorization: `Basic ${creds}` }
    });
    const data = await response.json().catch(() => ({}));
    if (!response.ok || !data.access_token) throw new Error("Unable to obtain Daraja access token.");
    res.json({ status: "OK", message: "Daraja credentials are working." });
  } catch (err) {
    sendError(res, 400, err.message);
  }
});

app.get("/api/admin/overview", authenticate, requireAdmin, (_req, res) => {
  const todayEat = getEatDateKey();
  const fulfilled = store.orders.filter((o) => o.status === "fulfilled");
  const revenue = fulfilled.reduce((acc, o) => acc + Number(o.amount || 0), 0);
  const cost = fulfilled.reduce((acc, o) => acc + Number(o.agent_kes || 0), 0);
  const airtimeUsedToday = fulfilled
    .filter((o) => getEatDateKey(o.created_at) === todayEat)
    .reduce((acc, o) => acc + Number(o.agent_kes || 0), 0);
  const queuedCount = store.orders.filter((o) => o.status === "queued").length;
  const dialingCount = store.orders.filter((o) => o.status === "dialing").length;
  const failedCount = store.orders.filter((o) => o.status === "failed").length;
  const manualReviewCount = store.orders.filter((o) => o.status === "manual_review").length;
  res.json({
    status: "OK",
    enterprise: store.settings.enterprise_name,
    till: store.settings.mpesa_till,
    shortcode: store.settings.mpesa_shortcode,
    active_window: getCurrentEatWindow(),
    d1_bound: false,
    d1_connected: false,
    daraja_configured: isDarajaConfigured(),
    passkey_configured: Boolean(getMpesaPasskey()),
    offer_count: store.offers.length,
    airtime_balance_kes: store.airtimeBalanceKes ?? null,
    airtime_balance_updated_at: store.airtimeBalanceUpdatedAt ?? null,
    settings: store.settings,
    summary: {
      total_orders: store.orders.length,
      fulfilled: fulfilled.length,
      done_count: fulfilled.length,
      queued: queuedCount,
      dialing: dialingCount,
      failed: failedCount,
      failed_count: failedCount,
      manual_review: manualReviewCount,
      pending_count: queuedCount + dialingCount + manualReviewCount,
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
  const execSim = Number(req.body?.execution_sim || store.settings.ussd_execution_line_sim || offer.sim_slot) === 2 ? 2 : 1;
  const execLine = String(req.body?.execution_line || formatExecutionLine(execSim)).slice(0, 120);
  const initialStatus = ["queued", "dialing"].includes(req.body?.initial_status) ? req.body.initial_status : "queued";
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
    status: initialStatus,
    channel: "ussd_single_shot",
    sync_state: "synced",
    execution_line: execLine,
    retry_count: 0,
    last_error: null,
    source_device: "admin_quick_bf",
    created_at: new Date().toISOString(),
    updated_at: new Date().toISOString()
  };
  store.orders.unshift(order);
  logSync(transId, "admin-console", "admin_action", "synced", `Queued Quick BF ${offer.name} -> ${msisdn}`, execLine);
  res.status(201).json({ status: "OK", order, ussd: expanded, execution_line: execLine });
});

app.patch("/api/orders/:id/status", authenticate, requireDeviceOrAdmin, (req, res) => {
  const order = store.orders.find((o) => o.id === Number(req.params.id));
  if (!order) return sendError(res, 404, "Order not found.");
  const nextStatus = String(req.body?.status || "").trim();
  if (!["queued", "dialing", "fulfilled", "failed", "manual_review"].includes(nextStatus)) {
    return sendError(res, 400, "Invalid order status.");
  }
  order.status = nextStatus;
  if (["ussd_single_shot", "accessibility_fallback", "aggregator_route_b", "manual"].includes(req.body?.channel)) {
    order.channel = req.body.channel;
  }
  if (typeof req.body?.execution_line === "string" && req.body.execution_line.trim()) {
    order.execution_line = req.body.execution_line.trim().slice(0, 120);
  }
  if (Number(req.body?.sim_slot) === 1 || Number(req.body?.sim_slot) === 2) {
    order.sim_slot = Number(req.body.sim_slot);
  }
  if (typeof req.body?.ussd_response === "string" && req.body.ussd_response.trim()) {
    order.ussd_response = req.body.ussd_response.trim().slice(0, 600);
  }
  const rawErr = req.body?.last_error !== undefined ? (req.body.last_error ? String(req.body.last_error).slice(0, 300) : null) : order.last_error;
  const guardedStatus = enforceUssdFulfillmentGuard(nextStatus, order.ussd_response, rawErr);
  order.status = guardedStatus;
  order.sync_state = guardedStatus === "fulfilled" ? "synced" : "pending_sync";
  order.last_error = guardedStatus === "fulfilled"
    ? null
    : (rawErr || (order.ussd_response ? order.ussd_response.slice(0, 300) : null));
  order.updated_at = new Date().toISOString();
  logSync(order.trans_id, String(req.body?.device_id || "admin-console").slice(0, 80), "admin_action", guardedStatus === "failed" ? "failed" : (guardedStatus === "manual_review" ? "pending_sync" : "synced"), `Dispatch ${order.trans_id} [SIM ${order.sim_slot}] -> ${guardedStatus} (${order.channel})${order.ussd_response ? ` | ${order.ussd_response.slice(0, 120)}` : ""}`, order.execution_line);
  res.json({ status: "OK", order });
});

app.post("/api/admin/balance", authenticate, requireAdmin, (req, res) => {
  const raw = req.body?.airtime_balance ?? req.body?.balance ?? req.body?.raw_response;
  const cleaned = String(raw ?? "").replace(/,/g, "");
  const m = cleaned.match(/([0-9]+(?:\.[0-9]{1,2})?)/);
  if (!m) return sendError(res, 400, "Could not parse a valid airtime balance amount.");
  store.airtimeBalanceKes = Number(Number(m[1]).toFixed(2));
  store.airtimeBalanceUpdatedAt = new Date().toISOString();
  res.json({ status: "OK", airtime_balance_kes: store.airtimeBalanceKes, airtime_balance_updated_at: store.airtimeBalanceUpdatedAt });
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

app.post("/api/admin/offers/import", authenticate, requireAdmin, (req, res) => {
  const list = Array.isArray(req.body) ? req.body : req.body?.offers;
  if (!Array.isArray(list) || list.length === 0 || list.length > 200) {
    return sendError(res, 400, "Provide a JSON array containing 1 to 200 offers.");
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
      const key = `${item.category}|${item.price}|${item.time_window}`;
      if (activeKeys.has(key)) {
        return sendError(res, 409, `Duplicate active ${item.category} price/window (${item.price} KES · ${item.time_window}) in import.`);
      }
      activeKeys.add(key);
    }
    validated.push(item);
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
  logSync(null, "admin-console", "admin_action", "synced", `Imported ${validated.length} offers (BF template normalized)`);
  res.json({ status: "OK", imported: validated.length, offers: store.offers });
});

app.post("/api/admin/offers/reset-seed", authenticate, requireAdmin, async (_req, res) => {
  const mod = await import("./src/offers-data.js");
  store.offers = mod.BINGWA_OFFERS.map((o) => ({ ...o }));
  store.nextOfferId = Math.max(32, ...store.offers.map((o) => o.id + 1));
  logSync(null, "admin-console", "admin_action", "synced", "Restored canonical 31 Bingwa Sokoni seed offers");
  res.json({ status: "OK", offers: store.offers });
});

app.post("/api/admin/history/reset", authenticate, requireAdmin, (_req, res) => {
  store.orders = [];
  store.syncLogs = [];
  const resetEpoch = new Date().toISOString();
  res.json({ status: "OK", history_reset_epoch: resetEpoch, cleared: true });
});

app.post("/api/admin/offers", authenticate, requireAdmin, (req, res) => {
  let item;
  try {
    item = validateOfferInput(req.body || {}, store.nextOfferId);
  } catch (err) {
    return sendError(res, 400, err.message);
  }
  const retryLimit = Math.max(0, Math.min(5, Number(req.body?.retry_limit ?? 2) || 2));
  const dup = store.offers.some((o) => o.active && item.active && o.category === item.category && o.price === item.price && o.time_window === item.time_window);
  if (dup) return sendError(res, 409, "Another active offer in this category already uses this price and time window.");
  const created = { id: store.nextOfferId++, ...item, retry_limit: retryLimit };
  store.offers.push(created);
  store.offers.sort((a, b) => a.category.localeCompare(b.category) || a.price - b.price);
  logSync(null, "admin-console", "admin_action", "synced", `Added offer ${created.name} (KSh ${created.price})`, formatExecutionLine(created.sim_slot));
  res.status(201).json({ status: "OK", offer: created });
});

app.post("/api/admin/offers/transfer", authenticate, requireAdmin, (req, res) => {
  const targetSim = Number(req.body?.target_sim) === 2 ? 2 : 1;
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
  if (Number(b.sim_slot) === 1 || Number(b.sim_slot) === 2) offer.sim_slot = Number(b.sim_slot);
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
    hourly.push({ bucket: h, label: `${String(h).padStart(2, "0")}:00`, orders: 0, fulfilled: 0, revenue_kes: 0, agent_kes: 0, profit_kes: 0 });
  }
  const todayEat = getEatDateKey();
  let airtimeUsedToday = 0;

  for (const o of store.orders) {
    const c = byCat.get(o.category) || { category: o.category, orders: 0, fulfilled: 0, revenue_kes: 0, agent_kes: 0 };
    c.orders += 1;
    if (o.status === "fulfilled") {
      c.fulfilled += 1;
      c.revenue_kes += Number(o.amount || 0);
      c.agent_kes += Number(o.agent_kes || 0);
    }
    byCat.set(o.category, c);

    const day = getEatDateKey(o.created_at) || String(o.created_at).slice(0, 10);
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
      if (emptyHourlySlot(hourly[idx])) {
        hourly[idx].orders += 1;
        if (o.status === "fulfilled") {
          hourly[idx].fulfilled += 1;
          hourly[idx].revenue_kes += Number(o.amount || 0);
          hourly[idx].agent_kes += Number(o.agent_kes || 0);
          hourly[idx].profit_kes += Number(o.amount || 0) - Number(o.agent_kes || 0);
          airtimeUsedToday += Number(o.agent_kes || 0);
        }
      }
    }
  }

  function emptyHourlySlot(s) { return Boolean(s); }

  const weeklyEat = getEatWeekMonSun().map((slot) => {
    const hit = byDay.get(slot.day);
    return hit ? { ...hit, label: slot.label } : slot;
  });

  const daily7 = [];
  for (let i = 6; i >= 0; i -= 1) {
    const dt = new Date(Date.now() + 3 * 3600000 - i * 86400000);
    const dayKey = dt.toISOString().slice(0, 10);
    const hit = byDay.get(dayKey);
    daily7.push(
      hit
        ? { ...hit, label: dayKey.slice(5) }
        : { day: dayKey, label: dayKey.slice(5), orders: 0, fulfilled: 0, revenue_kes: 0, agent_kes: 0, profit_kes: 0 }
    );
  }

  res.json({
    status: "OK",
    today_eat: todayEat,
    airtime_used_today_kes: airtimeUsedToday,
    by_category: Array.from(byCat.values()),
    daily: Array.from(byDay.values()).slice(-14),
    daily_7: daily7,
    weekly_eat: weeklyEat,
    hourly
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
