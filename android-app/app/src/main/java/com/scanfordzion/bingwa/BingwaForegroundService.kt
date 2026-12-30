package com.scanfordzion.bingwa

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Persistent foreground worker hardened for Redmi 14C / HyperOS:
 * - Acquires SHORT partial WakeLocks strictly during active USSD/sync execution and releases in finally.
 * - Syncs offline SQLite orders to Cloudflare D1 (/api/device/sync) whenever connectivity returns.
 */
class BingwaForegroundService : Service() {

    private val executor = Executors.newSingleThreadExecutor()
    private lateinit var db: OrderDatabaseHelper
    private lateinit var dispatcher: UssdDispatcher

    override fun onCreate() {
        super.onCreate()
        db = OrderDatabaseHelper(applicationContext)
        dispatcher = UssdDispatcher(applicationContext)
        ensureChannel()
        startForeground(NOTIFICATION_ID, buildNotification("Listening for M-Pesa SMS · Till 1731432"))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PROCESS_ORDER -> {
                val transId = intent.getStringExtra(EXTRA_TRANS_ID) ?: return START_STICKY
                val phone = intent.getStringExtra(EXTRA_PHONE) ?: return START_STICKY
                val amount = intent.getDoubleExtra(EXTRA_AMOUNT, 0.0)
                val simSlot = intent.getIntExtra(EXTRA_SIM_SLOT, 1).coerceIn(1, 2)
                executor.execute { processOrderWithShortWakeLock(transId, phone, amount, simSlot) }
            }
            ACTION_SYNC_NOW -> {
                executor.execute { syncPendingQueueToCloudflareD1() }
            }
            else -> {
                executor.execute { syncPendingQueueToCloudflareD1() }
            }
        }
        return START_STICKY
    }

    private fun processOrderWithShortWakeLock(transId: String, phone: String, amount: Double, simSlot: Int) {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ScanfordZion::OrderWakeLock")
        wakeLock.setReferenceCounted(false)
        try {
            wakeLock.acquire(SHORT_WAKELOCK_MS)
            val localPhone = if (phone.startsWith("254") && phone.length == 12) "0${phone.substring(3)}" else phone
            // Resolve USSD template from synced offer table or operator default single-shot pattern
            val ussd = "*180*1*1*$localPhone#"
            val executionLine = dispatcher.resolveExecutionLineLabel(simSlot)

            val routeB = AggregatorAdapter.fulfillWithAggregator(
                LocalOrder(
                    transId = transId,
                    customerPhone = phone,
                    customerName = null,
                    amount = amount,
                    offerName = "Amount KSh $amount",
                    ussdCode = ussd,
                    simSlot = simSlot,
                    status = "queued",
                    channel = "ussd_single_shot",
                    syncState = "pending_sync",
                    executionLine = executionLine
                )
            )
            if (routeB.ok) {
                db.updateStatus(transId, "fulfilled", "aggregator_route_b", null, executionLine)
                syncPendingQueueToCloudflareD1()
                return
            }

            dispatcher.sendSingleShot(
                transId = transId,
                ussdCode = ussd,
                simSlot = simSlot,
                allowAccessibilityFallback = true,
                callback = object : UssdDispatcher.Callback {
                    override fun onSuccess(transId: String, responseText: String, channel: String, executionLine: String) {
                        db.updateStatus(transId, "fulfilled", channel, null, executionLine)
                        executor.execute { syncPendingQueueToCloudflareD1() }
                    }

                    override fun onFailure(
                        transId: String,
                        error: String,
                        triggerAccessibilityFallback: Boolean,
                        executionLine: String
                    ) {
                        val channel = if (triggerAccessibilityFallback) "accessibility_fallback" else "ussd_single_shot"
                        db.updateStatus(transId, "failed", channel, error, executionLine)
                        executor.execute { syncPendingQueueToCloudflareD1() }
                    }
                }
            )
        } finally {
            if (wakeLock.isHeld) {
                wakeLock.release()
            }
        }
    }

    private fun syncPendingQueueToCloudflareD1() {
        val baseUrl = BuildConfig.CF_WORKER_BASE_URL.trimEnd('/')
        val token = BuildConfig.DEVICE_SYNC_TOKEN
        if (baseUrl.isBlank() || !baseUrl.startsWith("https://") || token.isBlank()) {
            return
        }
        val pending = db.getPendingSyncOrders(50)
        if (pending.isEmpty()) return

        try {
            val ordersJson = JSONArray()
            pending.forEach { o ->
                ordersJson.put(
                    JSONObject().apply {
                        put("trans_id", o.transId)
                        put("customer_phone", o.customerPhone)
                        put("customer_name", o.customerName ?: "")
                        put("amount", o.amount)
                        put("offer_name", o.offerName)
                        put("ussd_code", o.ussdCode ?: "")
                        put("sim_slot", o.simSlot)
                        put("status", o.status)
                        put("channel", o.channel)
                        put("execution_line", o.executionLine ?: "")
                        put("last_error", o.lastError ?: "")
                    }
                )
            }
            val payload = JSONObject().apply {
                put("device_id", "${Build.MANUFACTURER}-${Build.MODEL}")
                put("orders", ordersJson)
            }
            val conn = (URL("$baseUrl/api/device/sync").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10000
                readTimeout = 15000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Authorization", "Bearer $token")
            }
            conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode in 200..299) {
                db.markSynced(pending.map { it.transId })
                Log.i("BingwaFgService", "Synced ${pending.size} orders to Cloudflare D1")
            }
            conn.disconnect()
        } catch (ex: Exception) {
            Log.w("BingwaFgService", "Sync deferred (offline): ${ex.message}")
        }
    }

    private fun ensureChannel() {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(CHANNEL_ID, "Bingwa Auto Dispatch", NotificationManager.IMPORTANCE_LOW)
        mgr.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("SCANFORDZION ENTERPRISE")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        executor.shutdown()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_ID = "sze_bingwa_dispatch"
        const val NOTIFICATION_ID = 1731432
        const val SHORT_WAKELOCK_MS = 25_000L
        const val ACTION_PROCESS_ORDER = "com.scanfordzion.bingwa.PROCESS_ORDER"
        const val ACTION_SYNC_NOW = "com.scanfordzion.bingwa.SYNC_NOW"
        const val EXTRA_TRANS_ID = "trans_id"
        const val EXTRA_PHONE = "customer_phone"
        const val EXTRA_AMOUNT = "amount"
        const val EXTRA_SIM_SLOT = "sim_slot"
    }
}
