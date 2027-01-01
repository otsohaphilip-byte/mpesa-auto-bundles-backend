// Exact 31 Bingwa Sokoni offers for SCANFORDZION ENTERPRISE (Till 1731432, Shortcode 1260696)
// price = agent_price_kes (customer M-Pesa payment), agent_kes = safaricom_price_kes (airtime deduction).
// USSD templates standardize on the `BF` placeholder (`{PHONE}` is also accepted as an alias).

export const BINGWA_OFFERS = [
  // DATA (13)
  { id: 1, code: "DATA_1_5GB_3HRS", name: "1.5GB_3hrs", category: "data", price: 52, agent_kes: 50, ussd_code: "*180*5*2*BF*7*1#", time_window: "all_day", sim_slot: 1, validity: "3 Hours", active: true, approval_status: "approved" },
  { id: 2, code: "DATA_8GB_400MINS_30D", name: "8GB + 400 mins 30 days", category: "data", price: 1004, agent_kes: 1000, ussd_code: "*180*5*2*BF*0*6*1#", time_window: "all_day", sim_slot: 1, validity: "30 Days", active: true, approval_status: "approved" },
  { id: 3, code: "DATA_7GB_30D", name: "7GB 30 days", category: "data", price: 509, agent_kes: 500, ussd_code: "*180*5*2*BF*0*3*1#", time_window: "all_day", sim_slot: 1, validity: "30 Days", active: true, approval_status: "approved" },
  { id: 4, code: "DATA_750MBS_50SMS_24H", name: "750MBs_50SMS - 24Hrs", category: "data", price: 50, agent_kes: 50, ussd_code: "*180*5*2*BF*3*1#", time_window: "all_day", sim_slot: 1, validity: "24 Hours", active: true, approval_status: "approved" },
  { id: 5, code: "DATA_400MB_7D", name: "400MB - 7Days", category: "data", price: 49, agent_kes: 50, ussd_code: "*180*5*2*BF*4*1#", time_window: "all_day", sim_slot: 1, validity: "7 Days", active: true, approval_status: "approved" },
  { id: 6, code: "DATA_250MB_24H", name: "250MB - 24Hrs", category: "data", price: 20, agent_kes: 20, ussd_code: "*180*5*2*BF*2*1#", time_window: "all_day", sim_slot: 1, validity: "24 Hours", active: true, approval_status: "approved" },
  { id: 7, code: "DATA_21GB_3D", name: "21 GB 3days", category: "data", price: 1005, agent_kes: 1000, ussd_code: "*180*5*2*BF*0*5*1#", time_window: "all_day", sim_slot: 1, validity: "3 Days", active: true, approval_status: "approved" },
  { id: 8, code: "DATA_2_5GB_30D", name: "2.5 GB 30days", category: "data", price: 254, agent_kes: 255, ussd_code: "*180*5*2*BF*0*1*1#", time_window: "all_day", sim_slot: 1, validity: "30 Days", active: true, approval_status: "approved" },
  { id: 9, code: "DATA_1GB_MIDNIGHT", name: "1GB - Till Midnight", category: "data", price: 55, agent_kes: 55, ussd_code: "*180*5*2*BF*6*1#", time_window: "all_day", sim_slot: 1, validity: "Midnight", active: true, approval_status: "approved" },
  { id: 10, code: "DATA_1GB_1HR", name: "1GB - 1Hr", category: "data", price: 19, agent_kes: 20, ussd_code: "*180*5*2*BF*1*1#", time_window: "all_day", sim_slot: 1, validity: "1 Hour", active: true, approval_status: "approved" },
  { id: 11, code: "DATA_1GB_1HR_TUNUKIWA", name: "1GB - 1Hr Tunukiwa", category: "data", price: 21, agent_kes: 20, ussd_code: "*544*12*1*BF*1#", time_window: "all_day", sim_slot: 1, validity: "1 Hour", active: true, approval_status: "approved" },
  { id: 12, code: "DATA_2GB_24HR_TUNUKIWA", name: "2GB - 24Hr Tunukiwa", category: "data", price: 104, agent_kes: 100, ussd_code: "*544*12*0*BF*1*1#", time_window: "all_day", sim_slot: 1, validity: "24 Hours", active: true, approval_status: "approved" },
  { id: 13, code: "DATA_1_5GB_24HRS", name: "1.5GB - 24Hrs", category: "data", price: 99, agent_kes: 99, ussd_code: "*180*5*2*BF*5*1#", time_window: "all_day", sim_slot: 1, validity: "24 Hours", active: true, approval_status: "approved" },

  // SMS (8)
  { id: 14, code: "SMS_UNLIMITED_DAILY", name: "Unlimited SMS daily", category: "sms", price: 25, agent_kes: 20, ussd_code: "*188*8*1*3*BF*1*2#", time_window: "all_day", sim_slot: 1, validity: "24 Hours", active: true, approval_status: "approved" },
  { id: 15, code: "SMS_UNLIMITED_7D", name: "Unlimited SMS 7days", category: "sms", price: 54, agent_kes: 50, ussd_code: "*188*8*2*3*BF*1*2#", time_window: "all_day", sim_slot: 1, validity: "7 Days", active: true, approval_status: "approved" },
  { id: 16, code: "SMS_3500_1MONTH", name: "3500 SMS 1 MONTH", category: "sms", price: 205, agent_kes: 200, ussd_code: "*188*8*3*2*BF*1*2#", time_window: "all_day", sim_slot: 1, validity: "30 Days", active: true, approval_status: "approved" },
  { id: 17, code: "SMS_200_24HRS", name: "200SMS - 24Hrs", category: "sms", price: 10, agent_kes: 10, ussd_code: "*188*8*1*2*BF*1*2#", time_window: "all_day", sim_slot: 1, validity: "24 Hours", active: true, approval_status: "approved" },
  { id: 18, code: "SMS_1500_1MONTH", name: "1500SMS - 1Month", category: "sms", price: 101, agent_kes: 100, ussd_code: "*188*8*3*1*BF*1*2#", time_window: "all_day", sim_slot: 1, validity: "30 Days", active: true, approval_status: "approved" },
  { id: 19, code: "SMS_1000_7DAYS", name: "1000SMS - 7Days", category: "sms", price: 30, agent_kes: 30, ussd_code: "*188*8*2*2*BF*1*2#", time_window: "all_day", sim_slot: 1, validity: "7 Days", active: true, approval_status: "approved" },
  { id: 20, code: "SMS_100_7DAYS", name: "100 SMS 7days", category: "sms", price: 24, agent_kes: 20, ussd_code: "*188*8*2*1*BF*1*2#", time_window: "all_day", sim_slot: 1, validity: "7 Days", active: true, approval_status: "approved" },
  { id: 21, code: "SMS_20_24HRS", name: "20SMS - 24Hrs", category: "sms", price: 5, agent_kes: 5, ussd_code: "*188*8*1*1*BF*1*2#", time_window: "all_day", sim_slot: 1, validity: "24 Hours", active: true, approval_status: "approved" },

  // MINUTES (10)
  { id: 22, code: "MIN_50_MIDNYUT", name: "50mins_Midnyut", category: "minutes", price: 52, agent_kes: 50, ussd_code: "*444*7*9*9*BF*6*2*1#", time_window: "all_day", sim_slot: 1, validity: "Midnight", active: true, approval_status: "approved" },
  { id: 23, code: "MIN_45_3HRS", name: "45mins_3hrs", category: "minutes", price: 23, agent_kes: 20, ussd_code: "*444*#*3*1*BF*1*2*1#", time_window: "all_day", sim_slot: 1, validity: "3 Hours", active: true, approval_status: "approved" },
  { id: 24, code: "MIN_9000_30D", name: "9000 mins 30 days", category: "minutes", price: 1010, agent_kes: 1000, ussd_code: "*444*5*9*8*7*3*BF*2*1#", time_window: "all_day", sim_slot: 1, validity: "30 Days", active: true, approval_status: "approved" },
  { id: 25, code: "MIN_500_2HRS_SMS", name: "500 mins - 2hrs ( mins + SMS)", category: "minutes", price: 33, agent_kes: 30, ussd_code: "*444*5*2*3*BF*2*1#", time_window: "all_day", sim_slot: 1, validity: "2 Hours", active: true, approval_status: "approved" },
  { id: 26, code: "MIN_350_2HRS_SMS", name: "350mins - 2 hrs (mins + SMS)", category: "minutes", price: 22, agent_kes: 20, ussd_code: "*444*5*1*3*BF*2*1#", time_window: "all_day", sim_slot: 1, validity: "2 Hours", active: true, approval_status: "approved" },
  { id: 27, code: "MIN_3500_7D", name: "3500 mins 7days", category: "minutes", price: 505, agent_kes: 500, ussd_code: "*444*5*9*8*6*3*BF*2*1#", time_window: "all_day", sim_slot: 1, validity: "7 Days", active: true, approval_status: "approved" },
  { id: 28, code: "MIN_350_MIDNYUT", name: "350 mins Midnyut", category: "minutes", price: 53, agent_kes: 50, ussd_code: "*444*5*3*3*BF*2*1#", time_window: "all_day", sim_slot: 1, validity: "Midnight", active: true, approval_status: "approved" },
  { id: 29, code: "MIN_20000_30D", name: "20000 min 30days", category: "minutes", price: 2020, agent_kes: 2000, ussd_code: "*444*5*1*98*8*3*BF*2*1#", time_window: "all_day", sim_slot: 1, validity: "30 Days", active: true, approval_status: "approved" },
  { id: 30, code: "MIN_1000_MIDNYUT", name: "1000 mins Midnyut", category: "minutes", price: 105, agent_kes: 100, ussd_code: "*444*5*4*3*BF*2*1#", time_window: "all_day", sim_slot: 1, validity: "Midnight", active: true, approval_status: "approved" },
  { id: 31, code: "MIN_1500_7D", name: "1500 mins 7days", category: "minutes", price: 255, agent_kes: 250, ussd_code: "*444*5*5*3*BF*2*1#", time_window: "all_day", sim_slot: 1, validity: "7 Days", active: true, approval_status: "approved" }
];

export const DEFAULT_SETTINGS = {
  master_enabled: true,
  enterprise_name: "SCANFORDZION ENTERPRISE",
  mpesa_till: "1731432",
  mpesa_shortcode: "1260696",
  active_sim_data: 1,
  active_sim_tunukiwa: 1,
  ussd_execution_line_sim: 1,
  ussd_execution_line_sub_id: "sub-1",
  ussd_execution_line_label: "SIM 1 (0181678731)",
  dialing_line_phone: "0181678731",
  accessibility_fallback_enabled: true,
  aggregator_route_b_enabled: false,
  sms_auto_parse_enabled: true,
  wake_lock_seconds: 25,
  max_retries: 2
};
