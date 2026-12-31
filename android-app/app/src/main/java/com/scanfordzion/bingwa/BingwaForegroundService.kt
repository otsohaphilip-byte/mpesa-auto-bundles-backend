package com.scanfordzion.bingwa

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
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
 * Persistent foreground worker hardened for Redmi 14C / HyperOS (Android 14):
 * - Respects AutomationState (RUNNING vs PAUSED) persisted in SharedPreferences.
 * - Acquires SHORT partial WakeLocks strictly during active USSD/sync execution and releases in finally.
 * - Syncs offline SQLite orders to Cloudflare D1 (/api/device/sync) using DEVICE_SYNC_TOKEN when online.
 * - Keeps Aggregator Route B disabled by default (BuildConfig.ROUTE_B_ENABLED_DEFAULT == false).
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
        startForeground(NOTIFICATION_ID, buildNotification(currentStatusText()))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        updateNotification()
        when (intent?.action) {
            ACTION_PROCESS_ORDER -> {
                val transId = intent.getStringExtra(EXTRA_TRANS_ID) ?: return START_STICKY
                val phone = intent.getStringExtra(EXTRA_PHONE) ?: return START_STICKY
                val amount = intent.getDoubleExtra(EXTRA_AMOUNT, 0.0)
                val simSlot = intent.getIntExtra(EXTRA_SIM_SLOT, 1).coerceIn(1, 2)
                if (AutomationState.isRunning(applicationContext)) {
                    executor.execute { processOrderWithShortWakeLock(transId, phone, amount, simSlot) }
                } else {
                    Log.i("BingwaFgService", "Paused — keeping $transId queued locally")
                }
            }
            ACTION_DIAL_USSD -> {
                val rawCode = intent.getStringExtra(EXTRA_USSD_CODE).orEmpty().trim()
                val simSlot = intent.getIntExtra(EXTRA_SIM_SLOT, 1).coerceIn(1, 2)
                val transId = intent.getStringExtra(EXTRA_TRANS_ID) ?: "MANUAL_${System.currentTimeMillis()}"
                if (isValidUssdCode(rawCode)) {
                    executor.execute { dialManualUssd(transId, rawCode, simSlot) }
                }
            }
            ACTION_SYNC_NOW -> {
                executor.execute {
                    if (AutomationState.isRunning(applicationContext)) {
                        drainQueuedOrdersIfRunning()
                    }
                    syncPendingQueueToCloudflareD1()
                }
            }
            ACTION_REFRESH_STATE -> {
                updateNotification()
                if (AutomationState.isRunning(applicationContext)) {
                    executor.execute { syncPendingQueueToCloudflareD1() }
                }
            }
            else -> {
                if (AutomationState.isRunning(applicationContext)) {
                    executor.execute { syncPendingQueueToCloudflareD1() }
                }
            }
        }
        return START_STICKY
    }

    private fun drainQueuedOrdersIfRunning() {
        val queued = db.getQueuedOrders(10)
        for (order in queued) {
            if (!AutomationState.isRunning(applicationContext)) break
            processOrderWithShortWakeLock(order.transId, order.customerPhone, order.amount, order.simSlot)
        }
    }

    private fun dialManualUssd(transId: String, ussdCode: String, simSlot: Int) {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ScanfordZion::ManualUssdWakeLock")
        wakeLock.setReferenceCounted(false)
        try {
            wakeLock.acquire(SHORT_WAKELOCK_MS)
            dispatcher.sendSingleShot(
                transId = transId,
                ussdCode = ussdCode,
                simSlot = simSlot,
                allowAccessibilityFallback = true,
                callback = object : UssdDispatcher.Callback {
                    override fun onSuccess(transId: String, responseText: String, channel: String, executionLine: String) {
                        Log.i("BingwaFgService", "Manual USSD OK [$transId] $responseText")
                    }

                    override fun onFailure(
                        transId: String,
                        error: String,
                        triggerAccessibilityFallback: Boolean,
                        executionLine: String
                    ) {
                        Log.w("BingwaFgService", "Manual USSD failed [$transId]: $error")
                    }
                }
            )
        } finally {
            if (wakeLock.isHeld) wakeLock.release()
        }
    }

    private fun processOrderWithShortWakeLock(transId: String, phone: String, amount: Double, simSlot: Int) {
        if (!AutomationState.isRunning(applicationContext)) {
            Log.i("BingwaFgService", "Skipping dispatch for $transId while PAUSED")
            return
        }
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ScanfordZion::OrderWakeLock")
        wakeLock.setReferenceCounted(false)
        try {
            wakeLock.acquire(SHORT_WAKELOCK_MS)
            val localPhone = if (phone.startsWith("254") && phone.length == 12) "0${phone.substring(3)}" else phone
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
                AutomationState.notifyUi(applicationContext)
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
                        AutomationState.notifyUi(applicationContext)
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
                        AutomationState.notifyUi(applicationContext)
                        executor.execute { syncPendingQueueToCloudflareD1() }
                    }
                }
            )
        } finally {
            if (wakeLock.isHeld) wakeLock.release()
        }
    }

    private fun syncPendingQueueToCloudflareD1() {
        if (!isNetworkAvailable()) {
            Log.i("BingwaFgService", "Offline — sync deferred until connectivity returns")
            return
        }
        val baseUrl = resolveWorkerBaseUrl()
        val token = BuildConfig.DEVICE_SYNC_TOKEN.trim()
        if (token.isBlank()) {
            Log.i("BingwaFgService", "DEVICE_SYNC_TOKEN unset — keeping orders in local SQLite ledger")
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
                AutomationState.recordSyncTime(applicationContext)
                Log.i("BingwaFgService", "Synced ${pending.size} orders to Cloudflare D1")
            }
            conn.disconnect()
        } catch (ex: Exception) {
            Log.w("BingwaFgService", "Sync deferred (offline): ${ex.message}")
        }
    }

    private fun resolveWorkerBaseUrl(): String {
        val raw = BuildConfig.CF_WORKER_BASE_URL.trim().trimEnd('/')
        return if (raw.startsWith("https://")) raw else DEFAULT_WORKER_URL
    }

    private fun isNetworkAvailable(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun isValidUssdCode(code: String): Boolean {
        return code.length in 3..40 && Regex("""^[*0-9#]+$""").matches(code)
    }

    private fun currentStatusText(): String {
        val stateLabel = if (AutomationState.isRunning(applicationContext)) "RUNNING" else "PAUSED"
        return "$stateLabel · M-Pesa SMS · Till 1731432"
    }

    private fun updateNotification() {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        mgr.notify(NOTIFICATION_ID, buildNotification(currentStatusText()))
    }

    private fun ensureChannel() {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(CHANNEL_ID, "Bingwa Auto Dispatch", NotificationManager.IMPORTANCE_LOW)
        mgr.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Scanford Zion")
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
        const val DEFAULT_WORKER_URL = "https://mpesa-auto-bundles-backend.otsohaphilip.workers.dev"
        const val CHANNEL_ID = "sze_bingwa_dispatch"
        const val NOTIFICATION_ID = 1731432
        const val SHORT_WAKELOCK_MS = 25_000L
        const val ACTION_PROCESS_ORDER = "com.scanfordzion.bingwa.PROCESS_ORDER"
        const val ACTION_SYNC_NOW = "com.scanfordzion.bingwa.SYNC_NOW"
        const val ACTION_DIAL_USSD = "com.scanfordzion.bingwa.DIAL_USSD"
        const val ACTION_REFRESH_STATE = "com.scanfordzion.bingwa.REFRESH_STATE"
        const val EXTRA_TRANS_ID = "trans_id"
        const val EXTRA_PHONE = "customer_phone"
        const val EXTRA_AMOUNT = "amount"
        const val EXTRA_SIM_SLOT = "sim_slot"
        const val EXTRA_USSD_CODE = "ussd_code"
    }
}
