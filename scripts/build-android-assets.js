// Builds the self-contained, unshrunk Android WebView asset pack inside
// android-app/app/src/main/assets/ without altering the root web dashboard files.

const fs = require("fs");
const path = require("path");

const root = path.resolve(__dirname, "..");
const wwwDir = path.join(root, "android-app", "app", "src", "main", "assets", "www");
const packDir = path.join(root, "android-app", "app", "src", "main", "assets", "bundle-pack");
const migOutDir = path.join(packDir, "migrations");

fs.mkdirSync(wwwDir, { recursive: true });
fs.mkdirSync(migOutDir, { recursive: true });

// 1. Copy full-resolution unshrunk logo & icons
const srcLogo = path.join(root, "public", "app-logo.png");
if (fs.existsSync(srcLogo)) {
  fs.copyFileSync(srcLogo, path.join(wwwDir, "app-logo.png"));
  fs.copyFileSync(srcLogo, path.join(wwwDir, "logo.png"));
}

// 2. Transform admin.html into self-contained assets/www/index.html
let html = fs.readFileSync(path.join(root, "admin.html"), "utf8");

// Load logo from local bundled asset instead of root-relative server path
html = html.replaceAll('src="/logo.png"', 'src="./app-logo.png"');
html = html.replaceAll('src="/app-logo.png"', 'src="./app-logo.png"');

// admin.html natively routes API requests via resolveApiBaseUrl() (AndroidBridge.getWorkerBaseUrl() / live Worker on file://).
// Keep a guard here so builds remain idempotent without double-patching.
if (!html.includes("function resolveApiBaseUrl()")) {
  const apiTarget = 'const res = await fetch(path, { ...options, headers });';
  const apiReplacement = `const _apiOrigin = (window.AndroidBridge && typeof window.AndroidBridge.getWorkerBaseUrl === "function")
      ? String(window.AndroidBridge.getWorkerBaseUrl() || "").replace(/\\/+$/, "")
      : "https://mpesa-auto-bundles-backend.otsohaphilip.workers.dev";
    const _fullUrl = /^https?:\\/\\//i.test(path) ? path : (_apiOrigin + (path.startsWith("/") ? path : "/" + path));
    const res = await fetch(_fullUrl, { ...options, headers });`;
  if (!html.includes(apiTarget)) {
    throw new Error("Could not find api() fetch line or resolveApiBaseUrl() in admin.html.");
  }
  html = html.replace(apiTarget, apiReplacement);
}

// Add Home cards for "Airtime balance" and "Airtime used today" right after the KPI grid
const kpiAnchor = `<div class="glass panel chart-panel">`;
const airtimeCards = `<div class="split-2" style="margin-bottom:18px;" id="androidAirtimeCards">
          <div class="glass panel" style="display:flex;align-items:center;justify-content:space-between;gap:12px;">
            <div>
              <div class="kpi-label">Airtime balance</div>
              <div class="kpi-value" style="font-size:16px;margin-top:4px;" id="homeAirtimeBalance">Tap *144# to check</div>
              <div class="kpi-foot mono" id="homeDialingLineMeta">Safaricom SIM 1 · 0181678731 · Path A/B deduped</div>
            </div>
            <button type="button" class="btn btn-secondary btn-sm" id="checkAirtimeBalBtn">Check *144#</button>
          </div>
          <div class="glass panel" style="display:flex;align-items:center;justify-content:space-between;gap:12px;">
            <div>
              <div class="kpi-label">Airtime used today</div>
              <div class="kpi-value cyan" style="font-size:20px;margin-top:4px;" id="homeAirtimeUsedToday">KSh 0</div>
              <div class="kpi-foot mono">bingwa_price_kes vs safaricom_price_kes</div>
            </div>
            <button type="button" class="btn btn-secondary btn-sm" id="resetSmsPathBtn">Reset SMS</button>
          </div>
        </div>

        ${kpiAnchor}`;
if (!html.includes(kpiAnchor)) {
  throw new Error("Could not find chart-panel anchor in admin.html.");
}
html = html.replace(kpiAnchor, airtimeCards);

// Add native Android bridge hooks (balance, test USSD, recovery alert, dual pricing summary)
const endAnchor = `  checkBootstrap();`;
const bridgeScript = `  function refreshAndroidCards() {
    const balEl = document.getElementById("homeAirtimeBalance");
    const usedEl = document.getElementById("homeAirtimeUsedToday");
    if (window.AndroidBridge) {
      try {
        if (balEl && typeof window.AndroidBridge.getAirtimeBalance === "function") {
          balEl.textContent = window.AndroidBridge.getAirtimeBalance() || "Tap *144# to check";
        }
        if (usedEl && typeof window.AndroidBridge.getDailyAirtimeUsed === "function") {
          const v = Number(window.AndroidBridge.getDailyAirtimeUsed() || 0);
          usedEl.textContent = "KSh " + fmtNum(Math.round(v));
        }
        const metaEl = document.getElementById("homeDialingLineMeta");
        if (metaEl) {
          const m = typeof window.AndroidBridge.getDialingMsisdn === "function" ? window.AndroidBridge.getDialingMsisdn() : "0181678731";
          const sim = typeof window.AndroidBridge.getPreferredSimSlot === "function" ? window.AndroidBridge.getPreferredSimSlot() : 1;
          metaEl.textContent = "Safaricom SIM " + sim + " · " + m + " · Path A/B deduped";
        }
      } catch {}
    }
  }
  window.onAirtimeBalanceUpdated = (text) => {
    const balEl = document.getElementById("homeAirtimeBalance");
    if (balEl) balEl.textContent = text || "Updated";
  };
  window.onTestUssdResult = (msg) => {
    if (msg) toast(String(msg).slice(0, 140), String(msg).includes("FAIL") ? "error" : "ok");
  };
  window.onRecoveryAlert = (reason) => {
    if (reason) toast(String(reason).slice(0, 140), "error");
  };
  const _balBtn = document.getElementById("checkAirtimeBalBtn");
  if (_balBtn) {
    _balBtn.addEventListener("click", () => {
      if (window.AndroidBridge && typeof window.AndroidBridge.refreshAirtimeBalance === "function") {
        const balEl = document.getElementById("homeAirtimeBalance");
        if (balEl) balEl.textContent = "Checking *144# on SIM 1…";
        window.AndroidBridge.refreshAirtimeBalance("*144#");
      } else {
        toast("Airtime balance check requires the Android app.", "ok");
      }
    });
  }
  const _rstBtn = document.getElementById("resetSmsPathBtn");
  if (_rstBtn) {
    _rstBtn.addEventListener("click", () => {
      if (window.AndroidBridge && typeof window.AndroidBridge.resetSmsListener === "function") {
        window.AndroidBridge.resetSmsListener();
      } else {
        toast("SMS listener reset runs on Android.", "ok");
      }
    });
  }
  // Inject per-offer "Test USSD" trigger on Quick BF card wired to AndroidBridge
  const _qfSubmit = document.getElementById("qfSubmitBtn");
  if (_qfSubmit && _qfSubmit.parentElement && !document.getElementById("qfTestUssdBtn")) {
    const _tb = document.createElement("button");
    _tb.type = "button";
    _tb.id = "qfTestUssdBtn";
    _tb.className = "btn btn-secondary";
    _tb.textContent = "Test USSD on Selected SIM";
    _tb.addEventListener("click", () => {
      const offerId = Number(document.getElementById("qfOffer").value || 1);
      const phone = (document.getElementById("qfPhone").value || "0700000000").trim();
      const sim = Number(document.getElementById("qfExecSim").value || 1);
      if (window.AndroidBridge && typeof window.AndroidBridge.runTestUssd === "function") {
        window.AndroidBridge.runTestUssd(offerId, phone, sim);
      } else {
        toast("Test USSD requires the Android device bridge.", "ok");
      }
    });
    _qfSubmit.parentElement.appendChild(_tb);
  }
  refreshAndroidCards();
  ${endAnchor}`;
if (!html.includes(endAnchor)) {
  throw new Error("Could not find checkBootstrap() anchor in admin.html.");
}
html = html.replace(endAnchor, bridgeScript);

fs.writeFileSync(path.join(wwwDir, "index.html"), html, "utf8");

// 3. Populate offline bundle-pack/ (templates, canonical 31 offers, migrations, diagnostics)
const offersSrc = path.join(root, "src", "offers-data.js");
if (fs.existsSync(offersSrc)) fs.copyFileSync(offersSrc, path.join(packDir, "offers-data.js"));
const readmeSrc = path.join(root, "README.md");
if (fs.existsSync(readmeSrc)) fs.copyFileSync(readmeSrc, path.join(packDir, "README.md"));
const migDir = path.join(root, "migrations");
if (fs.existsSync(migDir)) {
  for (const file of fs.readdirSync(migDir)) {
    if (file.endsWith(".sql")) {
      fs.copyFileSync(path.join(migDir, file), path.join(migOutDir, file));
    }
  }
}
const diagnostics = {
  enterprise: "SCANFORDZION ENTERPRISE",
  app_label: "Scanford Zion",
  mpesa_till: "1731432",
  mpesa_shortcode: "1260696",
  dialing_msisdn: "0181678731",
  preferred_sim_slot: 1,
  offer_count: 31,
  route_b_enabled_default: false,
  api_origin_default: "https://mpesa-auto-bundles-backend.otsohaphilip.workers.dev",
  webview_source: "file:///android_asset/www/index.html",
  dual_pricing: {
    customer_payment_field: "bingwa_price_kes",
    airtime_deduction_field: "safaricom_price_kes"
  },
  built_at: new Date().toISOString()
};
fs.writeFileSync(path.join(packDir, "diagnostics.json"), JSON.stringify(diagnostics, null, 2), "utf8");

console.log("Android self-contained asset pack ready:", {
  index_bytes: fs.statSync(path.join(wwwDir, "index.html")).size,
  logo_bytes: fs.existsSync(path.join(wwwDir, "app-logo.png")) ? fs.statSync(path.join(wwwDir, "app-logo.png")).size : 0
});
