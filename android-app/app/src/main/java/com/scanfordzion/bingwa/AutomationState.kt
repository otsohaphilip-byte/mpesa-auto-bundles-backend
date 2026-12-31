package com.scanfordzion.bingwa

import android.content.Context
import android.content.Intent
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * SharedPreferences-backed single source of truth for Scanford Zion automation state
 * (RUNNING vs PAUSED), latest M-Pesa Cloudflare D1 sync timestamp, airtime balance snapshot,
 * and internal UI broadcast notifications.
 */
object AutomationState {

    private const val PREFS_NAME = "sze_bingwa_prefs"
    private const val KEY_RUNNING = "automation_running"
    private const val KEY_LAST_SYNC_MS = "last_mpesa_sync_ms"
    private const val KEY_AIRTIME_BALANCE = "airtime_balance_text"
    private const val KEY_AIRTIME_UPDATED_MS = "airtime_updated_ms"
    private const val KEY_LAST_TEST_LOG = "last_test_ussd_log"

    const val ACTION_STATE_CHANGED = "com.scanfordzion.bingwa.AUTOMATION_STATE_CHANGED"
    const val ACTION_BALANCE_UPDATED = "com.scanfordzion.bingwa.AIRTIME_BALANCE_UPDATED"
    const val ACTION_TEST_RESULT = "com.scanfordzion.bingwa.TEST_USSD_RESULT"

    const val EXTRA_RUNNING = "is_running"
    const val EXTRA_BALANCE = "airtime_balance"
    const val EXTRA_TEST_LOG = "test_ussd_log"

    fun isRunning(context: Context): Boolean {
        return prefs(context).getBoolean(KEY_RUNNING, true)
    }

    fun setRunning(context: Context, running: Boolean) {
        prefs(context).edit().putBoolean(KEY_RUNNING, running).apply()
        notifyUi(context, running)
    }

    fun toggle(context: Context): Boolean {
        val next = !isRunning(context)
        setRunning(context, next)
        return next
    }

    fun getLastSyncTimeMs(context: Context): Long {
        return prefs(context).getLong(KEY_LAST_SYNC_MS, 0L)
    }

    fun recordSyncTime(context: Context, timestampMs: Long = System.currentTimeMillis()) {
        prefs(context).edit().putLong(KEY_LAST_SYNC_MS, timestampMs).apply()
        notifyUi(context, isRunning(context))
    }

    fun formatLastSyncLabel(context: Context): String {
        val ts = getLastSyncTimeMs(context)
        if (ts <= 0L) return "No sync yet"
        return SimpleDateFormat("dd MMM · HH:mm:ss", Locale.US).format(Date(ts))
    }

    fun getAirtimeBalance(context: Context): String {
        return prefs(context).getString(KEY_AIRTIME_BALANCE, "Tap *144# to check") ?: "Tap *144# to check"
    }

    fun recordAirtimeBalance(context: Context, balanceText: String) {
        val clean = balanceText.trim().take(240)
        prefs(context).edit()
            .putString(KEY_AIRTIME_BALANCE, clean)
            .putLong(KEY_AIRTIME_UPDATED_MS, System.currentTimeMillis())
            .apply()
        val intent = Intent(ACTION_BALANCE_UPDATED).apply {
            setPackage(context.packageName)
            putExtra(EXTRA_BALANCE, clean)
        }
        context.sendBroadcast(intent)
    }

    fun getLastTestLog(context: Context): String {
        return prefs(context).getString(KEY_LAST_TEST_LOG, "") ?: ""
    }

    fun recordTestLog(context: Context, logText: String) {
        val clean = logText.trim().take(400)
        prefs(context).edit().putString(KEY_LAST_TEST_LOG, clean).apply()
        val intent = Intent(ACTION_TEST_RESULT).apply {
            setPackage(context.packageName)
            putExtra(EXTRA_TEST_LOG, clean)
        }
        context.sendBroadcast(intent)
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
