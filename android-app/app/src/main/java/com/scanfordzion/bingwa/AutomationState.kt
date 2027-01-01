package com.scanfordzion.bingwa

import android.content.Context
import android.content.Intent
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * SharedPreferences-backed single source of truth for Scanford Zion automation state
 * (RUNNING vs PAUSED), latest M-Pesa sync timestamp, SMS listener heartbeat (Path B),
 * C2B cloud poll timestamp (Path A), airtime balance snapshot, and recovery alerts.
 */
object AutomationState {

    private const val PREFS_NAME = "sze_bingwa_prefs"
    private const val KEY_RUNNING = "automation_running"
    private const val KEY_LAST_SYNC_MS = "last_mpesa_sync_ms"
    private const val KEY_LAST_SMS_MS = "last_sms_heartbeat_ms"
    private const val KEY_LAST_C2B_MS = "last_c2b_poll_ms"
    private const val KEY_AIRTIME_BALANCE = "airtime_balance_text"
    private const val KEY_AIRTIME_BALANCE_KES = "airtime_balance_kes"
    private const val KEY_AIRTIME_CHECKED_MS = "airtime_balance_checked_ms"
    private const val KEY_AIRTIME_CHECKED_ISO = "airtime_balance_checked_iso"
    private const val KEY_SMS_RECEIVER_ACTIVE = "sms_receiver_active"
    private const val KEY_LAST_TEST_LOG = "last_test_ussd_log"
    private const val KEY_RECOVERY_REASON = "sms_recovery_reason"
    private const val KEY_DIALING_MSISDN = "dialing_msisdn"
    private const val KEY_PREFERRED_SIM_SLOT = "preferred_sim_slot"
    private const val KEY_RETRY_DELAY_SEC = "retry_delay_seconds"
    private const val KEY_VISIBLE_USSD_DIALING = "visible_ussd_dialing"
    private const val KEY_MAX_RETRIES = "max_retries"
    private const val KEY_LAST_RESET_EPOCH = "last_history_reset_epoch"
    private const val KEY_APP_CACHE_EPOCH = "app_cache_epoch"
    const val APP_CACHE_EPOCH = "2027-01-v9"

    const val ACTION_STATE_CHANGED = "com.scanfordzion.bingwa.AUTOMATION_STATE_CHANGED"
    const val ACTION_BALANCE_UPDATED = "com.scanfordzion.bingwa.AIRTIME_BALANCE_UPDATED"
    const val ACTION_TEST_RESULT = "com.scanfordzion.bingwa.TEST_USSD_RESULT"
    const val ACTION_RECOVERY_ALERT = "com.scanfordzion.bingwa.SMS_RECOVERY_ALERT"

    const val EXTRA_RUNNING = "is_running"
    const val EXTRA_BALANCE = "airtime_balance"
    const val EXTRA_TEST_LOG = "test_ussd_log"
    const val EXTRA_RECOVERY_REASON = "recovery_reason"

    fun isRunning(context: Context): Boolean = prefs(context).getBoolean(KEY_RUNNING, true)

    fun setRunning(context: Context, running: Boolean) {
        prefs(context).edit().putBoolean(KEY_RUNNING, running).apply()
        notifyUi(context, running)
    }

    fun toggle(context: Context): Boolean {
        val next = !isRunning(context)
        setRunning(context, next)
        return next
    }

    fun getDialingMsisdn(context: Context): String {
        val stored = prefs(context).getString(KEY_DIALING_MSISDN, BuildConfig.DIALING_MSISDN)?.trim()
        return if (!stored.isNullOrBlank()) stored else BuildConfig.DIALING_MSISDN
    }

    fun setDialingMsisdn(context: Context, msisdn: String): Boolean {
        val digits = msisdn.replace(Regex("""\D"""), "")
        if (digits.length !in 9..15) return false
        prefs(context).edit().putString(KEY_DIALING_MSISDN, digits).apply()
        notifyUi(context, isRunning(context))
        return true
    }

    fun getPreferredSimSlot(context: Context): Int = 1

    fun setPreferredSimSlot(context: Context, slot: Int): Boolean {
        prefs(context).edit().putInt(KEY_PREFERRED_SIM_SLOT, 1).apply()
        notifyUi(context, isRunning(context))
        return true
    }

    fun getRetryDelaySeconds(context: Context): Int =
        prefs(context).getInt(KEY_RETRY_DELAY_SEC, 4).coerceIn(2, 30)

    fun setRetryDelaySeconds(context: Context, seconds: Int): Boolean {
        val clamped = seconds.coerceIn(2, 30)
        prefs(context).edit().putInt(KEY_RETRY_DELAY_SEC, clamped).apply()
        return true
    }

    fun getMaxRetries(context: Context): Int =
        prefs(context).getInt(KEY_MAX_RETRIES, 2).coerceIn(0, 5)

    fun setMaxRetries(context: Context, retries: Int): Boolean {
        val clamped = retries.coerceIn(0, 5)
        prefs(context).edit().putInt(KEY_MAX_RETRIES, clamped).apply()
        return true
    }

    fun isVisibleUssdDialing(context: Context): Boolean =
        prefs(context).getBoolean(KEY_VISIBLE_USSD_DIALING, true)

    fun setVisibleUssdDialing(context: Context, visible: Boolean): Boolean {
        prefs(context).edit().putBoolean(KEY_VISIBLE_USSD_DIALING, visible).apply()
        return true
    }

    fun formatExecutionLine(context: Context, simSlot: Int = 1): String {
        return "SIM 1 · sub-1 · ${getDialingMsisdn(context)}"
    }

    fun getLastSyncTimeMs(context: Context): Long = prefs(context).getLong(KEY_LAST_SYNC_MS, 0L)

    fun recordSyncTime(context: Context, timestampMs: Long = System.currentTimeMillis()) {
        prefs(context).edit().putLong(KEY_LAST_SYNC_MS, timestampMs).apply()
        notifyUi(context, isRunning(context))
    }

    fun formatLastSyncLabel(context: Context): String {
        val ts = getLastSyncTimeMs(context)
        if (ts <= 0L) return "No sync yet"
        return SimpleDateFormat("dd MMM · HH:mm:ss", Locale.US).format(Date(ts))
    }

    fun recordSmsHeartbeat(context: Context, timestampMs: Long = System.currentTimeMillis()) {
        prefs(context).edit()
            .putLong(KEY_LAST_SMS_MS, timestampMs)
            .remove(KEY_RECOVERY_REASON)
            .apply()
    }

    fun getLastSmsHeartbeatMs(context: Context): Long = prefs(context).getLong(KEY_LAST_SMS_MS, 0L)

    fun recordC2bPollTime(context: Context, timestampMs: Long = System.currentTimeMillis()) {
        prefs(context).edit().putLong(KEY_LAST_C2B_MS, timestampMs).apply()
    }

    fun getLastC2bPollTimeMs(context: Context): Long = prefs(context).getLong(KEY_LAST_C2B_MS, 0L)

    fun setRecoveryReason(context: Context, reason: String?) {
        val editor = prefs(context).edit()
        if (reason.isNullOrBlank()) editor.remove(KEY_RECOVERY_REASON) else editor.putString(KEY_RECOVERY_REASON, reason.take(240))
        editor.apply()
        val intent = Intent(ACTION_RECOVERY_ALERT).apply {
            setPackage(context.packageName)
            putExtra(EXTRA_RECOVERY_REASON, reason ?: "")
        }
        context.sendBroadcast(intent)
    }

    fun getRecoveryReason(context: Context): String = prefs(context).getString(KEY_RECOVERY_REASON, "") ?: ""

    fun getAirtimeBalance(context: Context): String =
        prefs(context).getString(KEY_AIRTIME_BALANCE, "") ?: ""

    fun getAirtimeBalanceKes(context: Context): Double? {
        val raw = prefs(context).getString(KEY_AIRTIME_BALANCE_KES, null) ?: return null
        return raw.toDoubleOrNull()?.takeIf { it >= 0.0 }
    }

    fun getAirtimeLastCheckedMs(context: Context): Long =
        prefs(context).getLong(KEY_AIRTIME_CHECKED_MS, 0L)

    fun getAirtimeLastCheckedIso(context: Context): String? =
        prefs(context).getString(KEY_AIRTIME_CHECKED_ISO, null)?.takeIf { it.isNotBlank() }

    fun formatAirtimeLastCheckedLabel(context: Context): String {
        val ts = getAirtimeLastCheckedMs(context)
        if (ts <= 0L) return "Not checked yet"
        val fmt = SimpleDateFormat("dd MMM · HH:mm:ss", Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("Africa/Nairobi")
        }
        return "${fmt.format(Date(ts))} EAT"
    }

    fun setSmsReceiverActive(context: Context, active: Boolean) {
        prefs(context).edit().putBoolean(KEY_SMS_RECEIVER_ACTIVE, active).apply()
    }

    fun isSmsReceiverActive(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SMS_RECEIVER_ACTIVE, false)

    fun recordAirtimeBalance(context: Context, balanceText: String) {
        val clean = balanceText.trim().take(240)
        val nowMs = System.currentTimeMillis()
        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }.format(Date(nowMs))
        prefs(context).edit()
            .putString(KEY_AIRTIME_BALANCE, clean)
            .putLong(KEY_AIRTIME_CHECKED_MS, nowMs)
            .putString(KEY_AIRTIME_CHECKED_ISO, iso)
            .apply()
        val intent = Intent(ACTION_BALANCE_UPDATED).apply {
            setPackage(context.packageName)
            putExtra(EXTRA_BALANCE, clean)
        }
        context.sendBroadcast(intent)
    }

    fun recordAirtimeNumeric(context: Context, balanceKes: Double, messageText: String = ""): String {
        val nowMs = System.currentTimeMillis()
        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }.format(Date(nowMs))
        val formatted = String.format(Locale.US, "%.2f", balanceKes)
        val display = messageText.trim().ifBlank { "KSh $formatted" }.take(240)
        prefs(context).edit()
            .putString(KEY_AIRTIME_BALANCE, display)
            .putString(KEY_AIRTIME_BALANCE_KES, formatted)
            .putLong(KEY_AIRTIME_CHECKED_MS, nowMs)
            .putString(KEY_AIRTIME_CHECKED_ISO, iso)
            .apply()
        val intent = Intent(ACTION_BALANCE_UPDATED).apply {
            setPackage(context.packageName)
            putExtra(EXTRA_BALANCE, display)
        }
        context.sendBroadcast(intent)
        return iso
    }

    fun getLastTestLog(context: Context): String = prefs(context).getString(KEY_LAST_TEST_LOG, "") ?: ""

    fun recordTestLog(context: Context, logText: String) {
        val clean = logText.trim().take(400)
        prefs(context).edit().putString(KEY_LAST_TEST_LOG, clean).apply()
        val intent = Intent(ACTION_TEST_RESULT).apply {
            setPackage(context.packageName)
            putExtra(EXTRA_TEST_LOG, clean)
        }
        context.sendBroadcast(intent)
    }

    fun clearTestLog(context: Context) {
        prefs(context).edit().remove(KEY_LAST_TEST_LOG).apply()
    }

    fun getLastResetEpoch(context: Context): String =
        prefs(context).getString(KEY_LAST_RESET_EPOCH, "") ?: ""

    fun setLastResetEpoch(context: Context, epoch: String) {
        prefs(context).edit().putString(KEY_LAST_RESET_EPOCH, epoch.trim()).apply()
    }

    fun getAppCacheEpoch(context: Context): String =
        prefs(context).getString(KEY_APP_CACHE_EPOCH, "") ?: ""

    fun setAppCacheEpoch(context: Context, epoch: String) {
        prefs(context).edit().putString(KEY_APP_CACHE_EPOCH, epoch.trim()).apply()
    }

    fun notifyUi(context: Context, running: Boolean = isRunning(context)) {
        val intent = Intent(ACTION_STATE_CHANGED).apply {
            setPackage(context.packageName)
            putExtra(EXTRA_RUNNING, running)
        }
        context.sendBroadcast(intent)
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
