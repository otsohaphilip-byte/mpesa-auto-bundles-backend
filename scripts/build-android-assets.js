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
  const apiStart = html.indexOf("async function api(path, options = {}) {");
  const apiEnd = html.indexOf("function switchScreen(name) {", apiStart);
  if (apiStart === -1 || apiEnd === -1) {
    throw new Error("Could not locate api() block in admin.html.");
  }
  const apiBlock = html.slice(apiStart, apiEnd);
  const injectedHelper = `async function api(path, options = {}) {
    const _apiOrigin = (window.AndroidBridge && typeof window.AndroidBridge.getWorkerBaseUrl === "function")
      ? String(window.AndroidBridge.getWorkerBaseUrl() || "").replace(/\\/+$/, "")
      : "https://mpesa-auto-bundles-backend.otsohaphilip.workers.dev";
    const _fullUrl = /^https?:\\/\\//i.test(path) ? path : (_apiOrigin + (path.startsWith("/") ? path : "/" + path));`;
  const patchedBlock = apiBlock
    .replace("async function api(path, options = {}) {", injectedHelper)
    .replaceAll("fetch(path, {", "fetch(_fullUrl, {");
  html = html.slice(0, apiStart) + patchedBlock + html.slice(apiEnd);
}

// admin.html now ships the full Bingwa Flash-style Airtime card & AndroidBridge hooks natively.
// Guard against double-injecting cards or listeners on repeated builds.
if (!html.includes('id="airtimeBalanceCard"') && !html.includes('id="androidAirtimeCards"')) {
  const kpiAnchor = `<div class="glass panel chart-panel">`;
  if (!html.includes(kpiAnchor)) {
    throw new Error("Could not find chart-panel anchor in admin.html.");
  }
  const fallbackCards = `<div class="glass panel" style="margin-bottom:18px;" id="androidAirtimeCards">
          <div style="display:flex;align-items:center;justify-content:space-between;gap:12px;">
            <div id="airtimeBalanceTapArea" role="button" tabindex="0">
              <div class="kpi-label">Airtime Balance</div>
              <div class="kpi-value" style="font-size:20px;margin-top:4px;" id="homeAirtimeBalance">KSh 0.00</div>
            </div>
          </div>
        </div>

        ${kpiAnchor}`;
  html = html.replace(kpiAnchor, fallbackCards);
}

// Inject per-offer "Test USSD" trigger on Quick BF card wired to AndroidBridge
const endAnchor = html.includes(`  restoreSessionAndBoot();`) ? `  restoreSessionAndBoot();` : `  checkBootstrap();`;
const bridgeScript = `  const _qfSubmit = document.getElementById("qfSubmitBtn");
  if (_qfSubmit && _qfSubmit.parentElement && !document.getElementById("qfTestUssdBtn")) {
    const _tb = document.createElement("button");
    _tb.type = "button";
    _tb.id = "qfTestUssdBtn";
    _tb.className = "btn btn-secondary";
    _tb.textContent = "Test USSD on Selected SIM";
    _tb.addEventListener("click", () => {
      const offerId = Number(document.getElementById("qfOffer").value || -1);
      const rawPhone = (document.getElementById("qfPhone").value || "").trim();
      const phone = typeof normalizeKenyanPhone === "function" ? normalizeKenyanPhone(rawPhone) : "";
      const sim = Number(document.getElementById("qfExecSim").value || 1);
      if (!phone) {
        toast("Enter a valid customer MSISDN (2547..., 2541..., 07..., or 01...).", "error");
        return;
      }
      if (offerId <= 0) {
        toast("Select a synced D1 offer first.", "error");
        return;
      }
      if (window.AndroidBridge && typeof window.AndroidBridge.runTestUssd === "function") {
        window.AndroidBridge.runTestUssd(offerId, phone, sim);
      } else {
        toast("Test USSD requires the Android device bridge.", "ok");
      }
    });
    _qfSubmit.parentElement.appendChild(_tb);
  }
  ${endAnchor}`;
if (!html.includes(endAnchor)) {
  throw new Error("Could not find startup boot anchor in admin.html.");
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
