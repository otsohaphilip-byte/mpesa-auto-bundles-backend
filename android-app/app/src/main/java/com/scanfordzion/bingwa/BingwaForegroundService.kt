package com.scanfordzion.bingwa

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Persistent foreground worker hardened for Redmi 14C / HyperOS:
 * - Hard-locked execution line: SIM 1 (sub-1, 0181678731)
 * - Polls GET /api/device/orders every 15s for server-queued orders (Quick BF, Daraja C2B, retries)
 *   and runs real Queued -> Dispatching (dialing) -> Fulfilled/Failed transitions with error reasons.
 * - Offline resilient: keeps SQLite SMS parsing/dedup/queuing working offline and auto-flushes
 *   pending (Unsynced) writes via ConnectivityManager.NetworkCallback when connectivity returns.
 * - Persists live *144# & SMS-parsed airtime balances to AutomationState and /api/device/airtime.
 */
class BingwaForegroundService : Service() {

    private val executor = Executors.newSingleThreadExecutor()
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private val inFlightTransIds = ConcurrentHashMap.newKeySet<String>()
    private lateinit var db: OrderDatabaseHelper
    private lateinit var dispatcher: UssdDispatcher
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var dispatchEnabled: Boolean = true

    override fun onCreate() {
        super.onCreate()
        db = OrderDatabaseHelper(applicationContext)
        dispatcher = UssdDispatcher(applicationContext)
        dispatchEnabled = AutomationState.isRunning(applicationContext)
        ensureChannel()
        startForeground(
            NOTIFICATION_ID,
            buildNotification(
                if (dispatchEnabled) "Active · SIM 1 (0181678731) · Till 1731432"
                else "Paused · SMS logged locally · Till 1731432"
            )
        )
        registerNetworkAutoFlush()
        scheduler.scheduleWithFixedDelay(
            {
                executor.execute { drainUnifiedQueue() }
            },
            3L,
            QUEUE_POLL_INTERVAL_SECONDS,
            TimeUnit.SECONDS
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_DISPATCH -> {
                dispatchEnabled = true
                AutomationState.setRunning(applicationContext, true)
                updateNotification("Active · SIM 1 (0181678731) · Till 1731432")
                executor.execute { drainUnifiedQueue() }
            }
            ACTION_STOP_DISPATCH -> {
                dispatchEnabled = false
                AutomationState.setRunning(applicationContext, false)
                updateNotification("Paused · SMS logged locally · Till 1731432")
            }
            ACTION_CHECK_AIRTIME -> {
                executor.execute { checkAirtimeWithShortWakeLock(1) }
            }
            ACTION_PUSH_AIRTIME -> {
                val bal = intent.getDoubleExtra(EXTRA_BALANCE_KES, -1.0)
                val iso = intent.getStringExtra(EXTRA_CHECKED_ISO)
                val src = intent.getStringExtra(EXTRA_MESSAGE) ?: "sms_parsed"
                if (bal >= 0.0) {
                    executor.execute { pushAirtimeToServer(bal, iso, src) }
                }
            }
            ACTION_PROCESS_ORDER -> {
                val transId = intent.getStringExtra(EXTRA_TRANS_ID) ?: return START_STICKY
                if (!dispatchEnabled) {
                    Log.i("BingwaFgService", "Dispatch paused; leaving $transId queued locally.")
                    db.updateStatus(
                        transId,
                        "queued",
                        "accessibility_fallback",
                        "Paused by operator",
                        dispatcher.resolveExecutionLineLabel(1)
                    )
                    executor.execute { syncPendingQueueToCloudflareD1() }
                } else {
                    // Always route direct SMS orders through the same deduplicated FIFO queue consumer as Quick Dial & C2B
                    executor.execute { drainUnifiedQueue() }
                }
            }
            ACTION_POLL_AND_DISPATCH -> {
                executor.execute { drainUnifiedQueue() }
            }
            ACTION_SYNC_NOW -> {
                executor.execute { syncPendingQueueToCloudflareD1() }
            }
            else -> {
                executor.execute { drainUnifiedQueue() }
            }
        }
        return START_STICKY
    }

    private fun registerNetworkAutoFlush() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            connectivityManager = cm
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    Log.i("BingwaFgService", "Network restored; auto-flushing Unsynced queue & polling server.")
                    executor.execute {
                        syncPendingQueueToCloudflareD1()
                        val cachedBal = AutomationState.getAirtimeBalanceKes(applicationContext)
                        if (cachedBal != null) {
                            pushAirtimeToServer(
                                cachedBal,
                                AutomationState.getAirtimeLastCheckedIso(applicationContext),
                                "cached_reconnect"
                            )
                        }
                        if (dispatchEnabled) {
                            drainUnifiedQueue()
                        }
                    }
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        } catch (ex: Exception) {
            Log.w("BingwaFgService", "NetworkCallback registration failed: ${ex.message}")
        }
    }

    private fun checkAirtimeWithShortWakeLock(simSlot: Int) {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ScanfordZion::AirtimeWakeLock")
        wakeLock.setReferenceCounted(false)
        try {
            wakeLock.acquire(SHORT_WAKELOCK_MS)
            dispatcher.checkAirtimeBalance(1) { balanceKes, msg ->
                val checkedIso = if (balanceKes != null && balanceKes >= 0.0) {
                    val iso = AutomationState.recordAirtimeNumeric(applicationContext, balanceKes, msg)
                    executor.execute { pushAirtimeToServer(balanceKes, iso, "ussd_144") }
                    iso
                } else {
                    null
                }
                val result = Intent(ACTION_AIRTIME_RESULT).apply {
                    setPackage(packageName)
                    if (balanceKes != null) {
                        putExtra(EXTRA_BALANCE_KES, balanceKes)
                    }
                    putExtra(EXTRA_MESSAGE, msg)
                    if (checkedIso != null) {
                        putExtra(EXTRA_CHECKED_ISO, checkedIso)
                    }
                }
                sendBroadcast(result)
            }
        } finally {
            if (wakeLock.isHeld) {
                wakeLock.release()
            }
        }
    }

    /**
     * Unified FIFO queue consumer for ALL three triggers:
     * Quick Dial, direct phone M-Pesa SMS, and Daraja C2B (deduplicated by TransID in SQLite + D1).
     */
    private fun drainUnifiedQueue() {
        syncPendingQueueToCloudflareD1()
        pullServerQueuedOrdersIntoSqlite()
        if (!dispatchEnabled || activeVisibleSession.get()) return
        val next = db.getNextQueuedOrder() ?: return
        processOrderWithShortWakeLock(
            transId = next.transId,
            phone = next.customerPhone,
            amount = next.amount,
            customTemplate = next.ussdCode
        )
    }

    private fun pullServerQueuedOrdersIntoSqlite() {
        val baseUrl = BuildConfig.CF_WORKER_BASE_URL.trimEnd('/')
        val token = BuildConfig.DEVICE_SYNC_TOKEN
        if (baseUrl.isBlank() || !baseUrl.startsWith("https://") || token.isBlank()) {
            return
        }
        try {
            val conn = (URL("$baseUrl/api/device/orders").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10000
                readTimeout = 15000
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("X-Device-Id", "${Build.MANUFACTURER}-${Build.MODEL}")
            }
            if (conn.responseCode in 200..299) {
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                conn.disconnect()
                AutomationState.recordC2bPollTime(applicationContext)
                val json = JSONObject(body)
                val arr = json.optJSONArray("orders") ?: return
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val transId = obj.optString("trans_id", "").trim().uppercase()
                    val phone = obj.optString("customer_phone", "").trim()
                    val amount = obj.optDouble("amount", 0.0)
                    val ussd = obj.optString("ussd_code", "").trim().takeIf { it.isNotEmpty() }
                    val offerName = obj.optString("offer_name", "Amount KSh $amount")
                    val execLine = obj.optString("execution_line", "").trim().takeIf { it.isNotEmpty() }
                    if (transId.isEmpty() || phone.isEmpty() || amount <= 0.0) continue

                    val localOrder = LocalOrder(
                        transId = transId,
                        customerPhone = phone,
                        customerName = obj.optString("customer_name", "").takeIf { it.isNotBlank() },
                        amount = amount,
                        offerName = offerName,
                        ussdCode = ussd,
                        simSlot = 1,
                        status = "queued",
                        channel = obj.optString("channel", "accessibility_fallback"),
                        syncState = "synced",
                        executionLine = execLine
                    )
                    db.upsertQueuedFromServer(localOrder)
                }
            } else {
                conn.disconnect()
            }
        } catch (ex: Exception) {
            Log.w("BingwaFgService", "Queue poll deferred (offline): ${ex.message}")
        }
    }

    private val activeVisibleSession = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun processOrderWithShortWakeLock(
        transId: String,
        phone: String,
        amount: Double,
        customTemplate: String?
    ) {
        val cleanTid = transId.trim().uppercase()
        if (!activeVisibleSession.compareAndSet(false, true)) {
            Log.i("BingwaFgService", "Visible USSD menu busy on SIM 1; leaving $cleanTid queued for next cycle.")
            return
        }
        if (!inFlightTransIds.add(cleanTid)) {
            activeVisibleSession.set(false)
            Log.i("BingwaFgService", "Order $cleanTid already in flight; skipping duplicate dial.")
            return
        }
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ScanfordZion::OrderWakeLock")
        wakeLock.setReferenceCounted(false)
        try {
            wakeLock.acquire(VISIBLE_MENU_WAKELOCK_MS)
            // Normalize 2547->07 and 2541->01 for USSD dialing while keeping 254... for server storage
            val localPhone = MpesaSmsReceiver.formatLocalKenyanPhone(phone)
            val cachedMatch = db.findCachedOfferTemplateByAmount(amount)
            val resolvedSim = 1
            val rawTemplate = when {
                !customTemplate.isNullOrBlank() -> customTemplate.trim()
                cachedMatch != null -> cachedMatch.first.trim()
                else -> ""
            }
            if (rawTemplate.isBlank()) {
                val err = "No matching offer USSD template found for KSh $amount — sync offers before dialing"
                val execLabel = dispatcher.resolveExecutionLineLabel(resolvedSim)
                db.updateStatus(cleanTid, "failed", "accessibility_fallback", err, execLabel)
                inFlightTransIds.remove(cleanTid)
                activeVisibleSession.set(false)
                if (wakeLock.isHeld) wakeLock.release()
                reportOrderStatusToServer(cleanTid, "failed", "accessibility_fallback", err, execLabel, err)
                return
            }
            val segments = rawTemplate
                .split("|")
                .map { segment ->
                    segment
                        .replace(Regex("""\s+"""), "")
                        .replace(Regex("""\{(?:PHONE|MSISDN)\}""", RegexOption.IGNORE_CASE), localPhone)
                        .replace(Regex("""BF""", RegexOption.IGNORE_CASE), localPhone)
                        .replace(Regex("""254([17]\d{8})"""), "0$1")
                }
                .filter { it.isNotEmpty() }
            val ussd = segments.firstOrNull().orEmpty()
            // Only send guided replies explicitly configured by the operator (e.g. "*180#|opt|07...|1").
            // Never blindly inject "1" into an unknown carrier menu or error dialog.
            val guidedSteps = if (segments.size > 1) segments.drop(1) else emptyList()
            val executionLine = dispatcher.resolveExecutionLineLabel(resolvedSim)

            // Explicit transition: Queued -> Dispatching (dialing)
            val a11yHint = if (BingwaAccessibilityService.isConnected) {
                "Opening visible USSD menu $ussd on SIM 1 (steps=${guidedSteps.size})"
            } else {
                "Opening visible USSD menu $ussd on SIM 1 (AccessibilityService disabled)"
            }
            db.updateStatus(cleanTid, "dialing", "accessibility_fallback", a11yHint, executionLine)
            reportOrderStatusToServer(cleanTid, "dialing", "accessibility_fallback", a11yHint, executionLine, null)

            val routeB = AggregatorAdapter.fulfillWithAggregator(
                LocalOrder(
                    transId = cleanTid,
                    customerPhone = phone,
                    customerName = null,
                    amount = amount,
                    offerName = "Amount KSh $amount",
                    ussdCode = ussd,
                    simSlot = resolvedSim,
                    status = "dialing",
                    channel = "accessibility_fallback",
                    syncState = "pending_sync",
                    executionLine = executionLine
                )
            )
            if (routeB.ok) {
                db.updateStatus(cleanTid, "fulfilled", "aggregator_route_b", null, executionLine)
                inFlightTransIds.remove(cleanTid)
                activeVisibleSession.set(false)
                if (wakeLock.isHeld) wakeLock.release()
                reportOrderStatusToServer(cleanTid, "fulfilled", "aggregator_route_b", null, executionLine, "Fulfilled via Route B")
                executor.execute { drainUnifiedQueue() }
                return
            }

            dispatcher.launchVisibleUssdMenu(
                transId = cleanTid,
                ussdCode = ussd,
                simSlot = resolvedSim,
                steps = guidedSteps,
                callback = object : UssdDispatcher.Callback {
                    override fun onSuccess(transId: String, responseText: String, channel: String, executionLine: String) {
                        val summary = responseText.trim().take(240).ifBlank { "Confirmed via visible USSD menu on SIM 1" }
                        db.updateStatus(transId, "fulfilled", channel, null, executionLine, summary)
                        inFlightTransIds.remove(transId)
                        activeVisibleSession.set(false)
                        if (wakeLock.isHeld) wakeLock.release()
                        executor.execute {
                            reportOrderStatusToServer(transId, "fulfilled", channel, null, executionLine, summary)
                            drainUnifiedQueue()
                        }
                    }

                    override fun onFailure(
                        transId: String,
                        error: String,
                        triggerAccessibilityFallback: Boolean,
                        executionLine: String
                    ) {
                        val cleanErr = error.trim().take(280).ifBlank { "Visible USSD menu failed on SIM 1" }
                        db.updateStatus(transId, "failed", "accessibility_fallback", cleanErr, executionLine, cleanErr)
                        inFlightTransIds.remove(transId)
                        activeVisibleSession.set(false)
                        if (wakeLock.isHeld) wakeLock.release()
                        executor.execute {
                            reportOrderStatusToServer(transId, "failed", "accessibility_fallback", cleanErr, executionLine, cleanErr)
                            drainUnifiedQueue()
                        }
                    }
                }
            )
        } catch (ex: Exception) {
            val err = ex.message ?: "Unexpected visible USSD dispatch error"
            db.updateStatus(cleanTid, "failed", "accessibility_fallback", err, dispatcher.resolveExecutionLineLabel(1))
            inFlightTransIds.remove(cleanTid)
            activeVisibleSession.set(false)
            if (wakeLock.isHeld) wakeLock.release()
            executor.execute {
                reportOrderStatusToServer(cleanTid, "failed", "accessibility_fallback", err, dispatcher.resolveExecutionLineLabel(1), err)
                drainUnifiedQueue()
            }
        }
    }

    private fun reportOrderStatusToServer(
        transId: String,
        status: String,
        channel: String,
        lastError: String?,
        executionLine: String,
        responseText: String? = null
    ) {
        val baseUrl = BuildConfig.CF_WORKER_BASE_URL.trimEnd('/')
        val token = BuildConfig.DEVICE_SYNC_TOKEN
        if (baseUrl.isBlank() || !baseUrl.startsWith("https://") || token.isBlank()) {
            return
        }
        try {
            val payload = JSONObject().apply {
                put("trans_id", transId)
                put("status", status)
                put("channel", channel)
                put("sim_slot", 1)
                put("execution_line", executionLine)
                put("device_id", "${Build.MANUFACTURER}-${Build.MODEL}")
                if (!lastError.isNullOrBlank()) {
                    put("last_error", lastError.take(300))
                }
                if (!responseText.isNullOrBlank()) {
                    put("response_text", responseText.take(300))
                }
            }
            val conn = (URL("$baseUrl/api/device/orders/status").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10000
                readTimeout = 15000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Authorization", "Bearer $token")
            }
            conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            conn.disconnect()
            if (code in 200..299) {
                db.markSyncedExact(transId, status)
                AutomationState.recordSyncTime(applicationContext)
                Log.i("BingwaFgService", "Reported $transId -> $status to D1")
            } else {
                Log.w("BingwaFgService", "Status report for $transId rejected (HTTP $code); keeping pending_sync")
            }
        } catch (ex: Exception) {
            Log.w("BingwaFgService", "Status report for $transId kept Unsynced (offline): ${ex.message}")
        }
    }

    private fun pushAirtimeToServer(balanceKes: Double, checkedIso: String?, source: String) {
        val baseUrl = BuildConfig.CF_WORKER_BASE_URL.trimEnd('/')
        val token = BuildConfig.DEVICE_SYNC_TOKEN
        if (baseUrl.isBlank() || !baseUrl.startsWith("https://") || token.isBlank()) {
            return
        }
        try {
            val payload = JSONObject().apply {
                put("balance_kes", balanceKes)
                if (!checkedIso.isNullOrBlank()) put("checked_at", checkedIso)
                put("source", source)
                put("device_id", "${Build.MANUFACTURER}-${Build.MODEL}")
            }
            val conn = (URL("$baseUrl/api/device/airtime").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10000
                readTimeout = 15000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Authorization", "Bearer $token")
            }
            conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            conn.disconnect()
            if (code !in 200..299) {
                Log.w("BingwaFgService", "Airtime push rejected (HTTP $code) for KSh $balanceKes")
            }
        } catch (ex: Exception) {
            Log.w("BingwaFgService", "Airtime push deferred (offline): ${ex.message}")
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
                        put("sim_slot", 1)
                        put("status", o.status)
                        put("channel", o.channel)
                        put("execution_line", o.executionLine ?: "")
                        put("last_error", o.lastError ?: "")
                        put("ussd_response", o.ussdResponse ?: "")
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
            val code = conn.responseCode
            if (code in 200..299) {
                for (o in pending) {
                    db.markSyncedExact(o.transId, o.status)
                }
                AutomationState.recordSyncTime(applicationContext)
                Log.i("BingwaFgService", "Synced ${pending.size} orders to Cloudflare D1")
            } else {
                Log.w("BingwaFgService", "Batch sync rejected (HTTP $code); keeping ${pending.size} orders pending")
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
        try {
            val cb = networkCallback
            if (cb != null) connectivityManager?.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
            // ignore
        }
        scheduler.shutdownNow()
        executor.shutdown()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_ID = "sze_bingwa_dispatch"
        const val NOTIFICATION_ID = 1731432
        const val SHORT_WAKELOCK_MS = 25_000L
        const val VISIBLE_MENU_WAKELOCK_MS = 50_000L
        const val QUEUE_POLL_INTERVAL_SECONDS = 15L
        const val ACTION_PROCESS_ORDER = "com.scanfordzion.bingwa.PROCESS_ORDER"
        const val ACTION_SYNC_NOW = "com.scanfordzion.bingwa.SYNC_NOW"
        const val ACTION_POLL_AND_DISPATCH = "com.scanfordzion.bingwa.POLL_AND_DISPATCH"
        const val ACTION_CHECK_AIRTIME = "com.scanfordzion.bingwa.CHECK_AIRTIME"
        const val ACTION_PUSH_AIRTIME = "com.scanfordzion.bingwa.PUSH_AIRTIME"
        const val ACTION_AIRTIME_RESULT = "com.scanfordzion.bingwa.AIRTIME_RESULT"
        const val ACTION_START_DISPATCH = "com.scanfordzion.bingwa.START_DISPATCH"
        const val ACTION_STOP_DISPATCH = "com.scanfordzion.bingwa.STOP_DISPATCH"
        const val EXTRA_TRANS_ID = "trans_id"
        const val EXTRA_PHONE = "customer_phone"
        const val EXTRA_AMOUNT = "amount"
        const val EXTRA_SIM_SLOT = "sim_slot"
        const val EXTRA_USSD_TEMPLATE = "ussd_template"
        const val EXTRA_BALANCE_KES = "balance_kes"
        const val EXTRA_CHECKED_ISO = "checked_iso"
        const val EXTRA_MESSAGE = "message"
    }
}
