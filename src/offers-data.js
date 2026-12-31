// Canonical 31 Bingwa Sokoni offers for SCANFORDZION ENTERPRISE (Till 1731432, Shortcode 1260696)
// Every selling price is distinct for unambiguous M-Pesa Till amount auto-matching.
// USSD templates standardize on the `BF` placeholder (`{PHONE}` is also accepted as an alias).

export const BINGWA_OFFERS = [
  // DATA (10)
  { id: 1, code: "BF_DATA_1GB_1H", name: "1GB 1 Hour Express", category: "data", price: 19, agent_kes: 15, ussd_code: "*180*1*1*BF#", time_window: "12am-7pm", sim_slot: 1, validity: "1 Hour", active: true, approval_status: "approved" },
  { id: 2, code: "BF_DATA_250MB_24H", name: "250MB 24 Hours", category: "data", price: 20, agent_kes: 16, ussd_code: "*180*1*2*BF#", time_window: "all_day", sim_slot: 1, validity: "24 Hours", active: true, approval_status: "approved" },
  { id: 3, code: "BF_DATA_1GB_24H", name: "1GB 24 Hours", category: "data", price: 99, agent_kes: 82, ussd_code: "*180*1*3*BF#", time_window: "all_day", sim_slot: 1, validity: "24 Hours", active: true, approval_status: "approved" },
  { id: 4, code: "BF_DATA_1_5GB_3H", name: "1.5GB 3 Hours", category: "data", price: 49, agent_kes: 39, ussd_code: "*180*1*4*BF#", time_window: "12am-7pm", sim_slot: 1, validity: "3 Hours", active: true, approval_status: "approved" },
  { id: 5, code: "BF_DATA_1_25GB_MID", name: "1.25GB Till Midnight", category: "data", price: 55, agent_kes: 44, ussd_code: "*180*1*5*BF#", time_window: "12am-7pm", sim_slot: 1, validity: "Midnight", active: true, approval_status: "approved" },
  { id: 6, code: "BF_DATA_2GB_24H", name: "2GB 24 Hours", category: "data", price: 110, agent_kes: 92, ussd_code: "*180*1*6*BF#", time_window: "all_day", sim_slot: 1, validity: "24 Hours", active: true, approval_status: "approved" },
  { id: 7, code: "BF_DATA_2_5GB_7D", name: "2.5GB 7 Days", category: "data", price: 300, agent_kes: 255, ussd_code: "*180*1*7*BF#", time_window: "all_day", sim_slot: 1, validity: "7 Days", active: true, approval_status: "approved" },
  { id: 8, code: "BF_DATA_6GB_7D", name: "6GB 7 Days", category: "data", price: 700, agent_kes: 595, ussd_code: "*180*1*8*BF#", time_window: "all_day", sim_slot: 1, validity: "7 Days", active: true, approval_status: "approved" },
  { id: 9, code: "BF_DATA_1GB_NIGHT", name: "1GB Night Surge", category: "data", price: 29, agent_kes: 22, ussd_code: "*180*1*9*BF#", time_window: "7pm-11pm", sim_slot: 1, validity: "7pm-11pm", active: true, approval_status: "approved" },
  { id: 10, code: "BF_DATA_3GB_EVE", name: "3GB Evening Bundle", category: "data", price: 79, agent_kes: 64, ussd_code: "*180*1*10*BF#", time_window: "7pm-11pm", sim_slot: 1, validity: "7pm-11pm", active: true, approval_status: "approved" },

  // TUNUKIWA (8)
  { id: 11, code: "BF_TUN_1GB_DAY", name: "Tunukiwa 1GB Daily", category: "tunukiwa", price: 50, agent_kes: 40, ussd_code: "*180*2*1*BF#", time_window: "12am-7pm", sim_slot: 2, validity: "24 Hours", active: true, approval_status: "approved" },
  { id: 12, code: "BF_TUN_2GB_DAY", name: "Tunukiwa 2GB Daily", category: "tunukiwa", price: 95, agent_kes: 78, ussd_code: "*180*2*2*BF#", time_window: "12am-7pm", sim_slot: 2, validity: "24 Hours", active: true, approval_status: "approved" },
  { id: 13, code: "BF_TUN_500MB_SMS", name: "Tunukiwa 500MB + 25 SMS", category: "tunukiwa", price: 35, agent_kes: 28, ussd_code: "*180*2*3*BF#", time_window: "all_day", sim_slot: 2, validity: "24 Hours", active: true, approval_status: "approved" },
  { id: 14, code: "BF_TUN_1_5GB_MIN", name: "Tunukiwa 1.5GB + 50 Min", category: "tunukiwa", price: 150, agent_kes: 124, ussd_code: "*180*2*4*BF#", time_window: "all_day", sim_slot: 2, validity: "48 Hours", active: true, approval_status: "approved" },
  { id: 15, code: "BF_TUN_3_5GB_WK", name: "Tunukiwa 3.5GB Weekly", category: "tunukiwa", price: 250, agent_kes: 210, ussd_code: "*180*2*5*BF#", time_window: "all_day", sim_slot: 2, validity: "7 Days", active: true, approval_status: "approved" },
  { id: 16, code: "BF_TUN_2GB_NIGHT", name: "Tunukiwa Night 2GB", category: "tunukiwa", price: 45, agent_kes: 35, ussd_code: "*180*2*6*BF#", time_window: "7pm-11pm", sim_slot: 2, validity: "7pm-11pm", active: true, approval_status: "approved" },
  { id: 17, code: "BF_TUN_5GB_WKND", name: "Tunukiwa Weekend 5GB", category: "tunukiwa", price: 199, agent_kes: 165, ussd_code: "*180*2*7*BF#", time_window: "7pm-11pm", sim_slot: 2, validity: "72 Hours", active: true, approval_status: "approved" },
  { id: 18, code: "BF_TUN_10GB_MO", name: "Tunukiwa Monthly 10GB", category: "tunukiwa", price: 999, agent_kes: 860, ussd_code: "*180*2*8*BF#", time_window: "all_day", sim_slot: 2, validity: "30 Days", active: true, approval_status: "approved" },

  // SMS (6)
  { id: 19, code: "BF_SMS_20_DAY", name: "20 SMS Daily", category: "sms", price: 5, agent_kes: 4, ussd_code: "*180*3*1*BF#", time_window: "all_day", sim_slot: 1, validity: "24 Hours", active: true, approval_status: "approved" },
  { id: 20, code: "BF_SMS_200_DAY", name: "200 SMS Daily", category: "sms", price: 10, agent_kes: 8, ussd_code: "*180*3*2*BF#", time_window: "all_day", sim_slot: 1, validity: "24 Hours", active: true, approval_status: "approved" },
  { id: 21, code: "BF_SMS_100_WK", name: "100 SMS Weekly", category: "sms", price: 21, agent_kes: 17, ussd_code: "*180*3*3*BF#", time_window: "all_day", sim_slot: 1, validity: "7 Days", active: true, approval_status: "approved" },
  { id: 22, code: "BF_SMS_1000_WK", name: "1000 SMS Weekly", category: "sms", price: 30, agent_kes: 24, ussd_code: "*180*3*4*BF#", time_window: "all_day", sim_slot: 1, validity: "7 Days", active: true, approval_status: "approved" },
  { id: 23, code: "BF_SMS_1500_MO", name: "1500 SMS Monthly", category: "sms", price: 100, agent_kes: 82, ussd_code: "*180*3*5*BF#", time_window: "all_day", sim_slot: 1, validity: "30 Days", active: true, approval_status: "approved" },
  { id: 24, code: "BF_SMS_3500_MO", name: "3500 SMS Monthly", category: "sms", price: 200, agent_kes: 165, ussd_code: "*180*3*6*BF#", time_window: "all_day", sim_slot: 1, validity: "30 Days", active: true, approval_status: "approved" },

  // MINUTES (7)
  { id: 25, code: "BF_MIN_45_3H", name: "45 Min 3 Hours", category: "minutes", price: 22, agent_kes: 18, ussd_code: "*180*4*1*BF#", time_window: "12am-7pm", sim_slot: 2, validity: "3 Hours", active: true, approval_status: "approved" },
  { id: 26, code: "BF_MIN_50_MID", name: "50 Min Till Midnight", category: "minutes", price: 51, agent_kes: 41, ussd_code: "*180*4*2*BF#", time_window: "12am-7pm", sim_slot: 2, validity: "Midnight", active: true, approval_status: "approved" },
  { id: 27, code: "BF_MIN_150_DAY", name: "150 Min Daily", category: "minutes", price: 102, agent_kes: 85, ussd_code: "*180*4*3*BF#", time_window: "all_day", sim_slot: 2, validity: "24 Hours", active: true, approval_status: "approved" },
  { id: 28, code: "BF_MIN_300_WK", name: "300 Min Weekly", category: "minutes", price: 252, agent_kes: 212, ussd_code: "*180*4*4*BF#", time_window: "all_day", sim_slot: 2, validity: "7 Days", active: true, approval_status: "approved" },
  { id: 29, code: "BF_MIN_800_MO", name: "800 Min Monthly", category: "minutes", price: 500, agent_kes: 425, ussd_code: "*180*4*5*BF#", time_window: "all_day", sim_slot: 2, validity: "30 Days", active: true, approval_status: "approved" },
  { id: 30, code: "BF_MIN_100_EVE", name: "100 Min Evening Talk", category: "minutes", price: 60, agent_kes: 48, ussd_code: "*180*4*6*BF#", time_window: "7pm-11pm", sim_slot: 2, validity: "7pm-11pm", active: true, approval_status: "approved" },
  { id: 31, code: "BF_MIN_1500_MO", name: "1500 Min Monthly All-Net", category: "minutes", price: 998, agent_kes: 850, ussd_code: "*180*4*7*BF#", time_window: "all_day", sim_slot: 2, validity: "30 Days", active: true, approval_status: "approved" }
].map((o) => ({
  ...o,
  bingwa_price_kes: o.price,
  safaricom_price_kes: o.agent_kes,
  retry_limit: o.retry_limit ?? 2
}));

export const DEFAULT_SETTINGS = {
  master_enabled: true,
  enterprise_name: "SCANFORDZION ENTERPRISE",
  mpesa_till: "1731432",
  mpesa_shortcode: "1260696",
  dialing_msisdn: "0181678731",
  preferred_sim_slot: 1,
  active_sim_data: 1,
  active_sim_tunukiwa: 2,
  ussd_execution_line_sim: 1,
  ussd_execution_line_sub_id: "sub-1",
  ussd_execution_line_label: "Safaricom KE · 0181678731 (SIM 1)",
  accessibility_fallback_enabled: true,
  aggregator_route_b_enabled: false,
  sms_auto_parse_enabled: true,
  wake_lock_seconds: 25,
  max_retries: 2
};
