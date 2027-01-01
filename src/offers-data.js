// Default enterprise settings for SCANFORDZION ENTERPRISE (Till 1731432, Shortcode 1260696).
// Cloudflare D1 (`scanfordzion_db`) is the single source of truth for the offers catalog.
// Hardcoded seed offers are intentionally disabled here so runtime code never overwrites,
// duplicates, or collides with D1 rows.

export const BINGWA_OFFERS = [];

export const DEFAULT_SETTINGS = {
  master_enabled: true,
  enterprise_name: "SCANFORDZION ENTERPRISE",
  mpesa_till: "1731432",
  mpesa_shortcode: "1260696",
  dialing_msisdn: "0181678731",
  preferred_sim_slot: 1,
  active_sim_data: 1,
  active_sim_tunukiwa: 1,
  ussd_execution_line_sim: 1,
  ussd_execution_line_sub_id: "sub-1",
  ussd_execution_line_label: "Safaricom KE · 0181678731 (SIM 1)",
  accessibility_fallback_enabled: true,
  aggregator_route_b_enabled: false,
  sms_auto_parse_enabled: true,
  wake_lock_seconds: 25,
  max_retries: 2,
  retry_delay_seconds: 4,
  visible_ussd_dialing: true
};
