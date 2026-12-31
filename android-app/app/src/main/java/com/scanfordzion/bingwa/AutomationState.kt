package com.scanfordzion.bingwa

import android.content.Context
import android.content.Intent
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * SharedPreferences-backed single source of truth for Scanford Zion automation state
 * (RUNNING vs PAUSED), latest M-Pesa Cloudflare D1 sync timestamp, and internal UI notifications.
 */
object AutomationState {

    private const val PREFS_NAME = "sze_bingwa_prefs"
    private const val KEY_RUNNING = "automation_running"
    private const val KEY_LAST_SYNC_MS = "last_mpesa_sync_ms"

    const val ACTION_STATE_CHANGED = "com.scanfordzion.bingwa.AUTOMATION_STATE_CHANGED"
    const val EXTRA_RUNNING = "is_running"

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
        val fmt = SimpleDateFormat("dd MMM · HH:mm:ss", Locale.US)
        return fmt.format(Date(ts))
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
