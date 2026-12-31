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
 * - Default dialing line: SIM 1 (0181678731)
 * - Acquires SHORT partial WakeLocks strictly during active USSD/airtime/sync execution and releases in finally.
 * - Syncs offline SQLite orders to Cloudflare D1 (/api/device/sync) whenever connectivity returns.
 * - Supports silent *144# airtime balance refresh and Start/Stop dispatch toggling.
 */
class BingwaForegroundService : Service() {

    private val executor = Executors.newSingleThreadExecutor()
    private lateinit var db: OrderDatabaseHelper
    private lateinit var dispatcher: UssdDispatcher
    @Volatile
    private var dispatchEnabled: Boolean = true

    override fun onCreate() {
        super.onCreate()
        db = OrderDatabaseHelper(applicationContext)
        dispatcher = UssdDispatcher(applicationContext)
        ensureChannel()
        startForeground(NOTIFICATION_ID, buildNotification("Listening for M-Pesa SMS · Till 1731432"))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_DISPATCH -> {
                dispatchEnabled = true
                updateNotification("Active · SIM 1 (0181678731) · Till 1731432")
            }
            ACTION_STOP_DISPATCH -> {
                dispatchEnabled = false
                updateNotification("Paused · SMS logged locally · Till 1731432")
            }
            ACTION_CHECK_AIRTIME -> {
                val simSlot = intent.getIntExtra(EXTRA_SIM_SLOT, 1).coerceIn(1, 2)
                executor.execute { checkAirtimeWithShortWakeLock(simSlot) }
            }
            ACTION_PROCESS_ORDER -> {
                val transId = intent.getStringExtra(EXTRA_TRANS_ID) ?: return START_STICKY
                val phone = intent.getStringExtra(EXTRA_PHONE) ?: return START_STICKY
                val amount = intent.getDoubleExtra(EXTRA_AMOUNT, 0.0)
                val requestedSim = intent.getIntExtra(EXTRA_SIM_SLOT, 1).coerceIn(1, 2)
                val customTemplate = intent.getStringExtra(EXTRA_USSD_TEMPLATE)
                if (!dispatchEnabled) {
                    Log.i("BingwaFgService", "Dispatch paused; leaving $transId queued locally.")
                    db.updateStatus(transId, "queued", "ussd_single_shot", "Paused by operator", dispatcher.resolveExecutionLineLabel(requestedSim))
                    executor.execute { syncPendingQueueToCloudflareD1() }
                } else {
                    executor.execute { processOrderWithShortWakeLock(transId, phone, amount, requestedSim, customTemplate) }
                }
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

    private fun checkAirtimeWithShortWakeLock(simSlot: Int) {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ScanfordZion::AirtimeWakeLock")
        wakeLock.setReferenceCounted(false)
        try {
            wakeLock.acquire(SHORT_WAKELOCK_MS)
            dispatcher.checkAirtimeBalance(simSlot) { balanceKes, msg ->
                val result = Intent(ACTION_AIRTIME_RESULT).apply {
                    setPackage(packageName)
                    if (balanceKes != null) {
                        putExtra(EXTRA_BALANCE_KES, balanceKes)
                    }
                    putExtra(EXTRA_MESSAGE, msg)
                }
                sendBroadcast(result)
            }
        } finally {
            if (wakeLock.isHeld) {
                wakeLock.release()
            }
        }
    }

    private fun processOrderWithShortWakeLock(
        transId: String,
        phone: String,
        amount: Double,
        simSlot: Int,
        customTemplate: String?
    ) {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ScanfordZion::OrderWakeLock")
        wakeLock.setReferenceCounted(false)
        try {
            wakeLock.acquire(SHORT_WAKELOCK_MS)
            // Normalize 2547->07 and 2541->01 for USSD dialing while keeping 254... for server storage
            val localPhone = MpesaSmsReceiver.formatLocalKenyanPhone(phone)
            val cachedMatch = db.findCachedOfferTemplateByAmount(amount)
            val resolvedSim = if (customTemplate.isNullOrBlank() && cachedMatch != null) cachedMatch.second else simSlot
            val template = when {
                !customTemplate.isNullOrBlank() -> customTemplate
                cachedMatch != null -> cachedMatch.first
                else -> "*180*1*1*BF#"
            }
            val ussd = template
                .replace("{PHONE}", localPhone)
                .replace(Regex("""\bBF\b"""), localPhone)
            val executionLine = dispatcher.resolveExecutionLineLabel(resolvedSim)

            val routeB = AggregatorAdapter.fulfillWithAggregator(
                LocalOrder(
                    transId = transId,
                    customerPhone = phone,
                    customerName = null,
                    amount = amount,
                    offerName = "Amount KSh $amount",
                    ussdCode = ussd,
                    simSlot = resolvedSim,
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
                simSlot = resolvedSim,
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

    private fun updateNotification(text: String) {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        mgr.notify(NOTIFICATION_ID, buildNotification(text))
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
        const val ACTION_CHECK_AIRTIME = "com.scanfordzion.bingwa.CHECK_AIRTIME"
        const val ACTION_AIRTIME_RESULT = "com.scanfordzion.bingwa.AIRTIME_RESULT"
        const val ACTION_START_DISPATCH = "com.scanfordzion.bingwa.START_DISPATCH"
        const val ACTION_STOP_DISPATCH = "com.scanfordzion.bingwa.STOP_DISPATCH"
        const val EXTRA_TRANS_ID = "trans_id"
        const val EXTRA_PHONE = "customer_phone"
        const val EXTRA_AMOUNT = "amount"
        const val EXTRA_SIM_SLOT = "sim_slot"
        const val EXTRA_USSD_TEMPLATE = "ussd_template"
        const val EXTRA_BALANCE_KES = "balance_kes"
        const val EXTRA_MESSAGE = "message"
    }
}
