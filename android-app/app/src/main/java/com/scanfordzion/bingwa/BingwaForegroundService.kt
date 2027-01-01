package com.scanfordzion.bingwa

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.provider.Telephony
import android.util.Log
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Persistent foreground service hardened for Redmi 14C / HyperOS (Android 14):
 * - Path A: Polls Daraja C2B cloud queue (/api/device/orders) and deduplicates by TransID.
 * - Path B: Keeps a dynamic backup MpesaSmsReceiver registered & auto-recovers if Path A sees
 *   payments while Path B looks stale, killed, or unpermitted.
 * - Dual pricing (bingwa_price_kes vs safaricom_price_kes), *144# balance checks, non-destructive
 *   Test USSD runner, and Cloudflare D1 sync (/api/device/sync).
 * - Aggregator Route B stays disabled by default.
 */
class BingwaForegroundService : Service() {

    // High-priority sequential USSD queue so orders dispatch immediately without blocking C2B/SMS intake.
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SzeUssdDispatch").apply { priority = Thread.MAX_PRIORITY }
    }
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "SzeC2bPoller").apply { priority = Thread.NORM_PRIORITY + 1 }
    }
    private val inFlightTransIds = ConcurrentHashMap.newKeySet<String>()
    private lateinit var db: OrderDatabaseHelper
    private lateinit var dispatcher: UssdDispatcher
    private var backupSmsReceiver: MpesaSmsReceiver? = null
    private var smsReceiverRegistered = false

    override fun onCreate() {
        super.onCreate()
        db = OrderDatabaseHelper(applicationContext)
        dispatcher = UssdDispatcher(applicationContext)

        try {
            if (AutomationState.getAppCacheEpoch(applicationContext) != AutomationState.APP_CACHE_EPOCH) {
                inFlightTransIds.clear()
                BingwaAccessibilityService.clearFallbackQueue()
                val wiped = db.clearAllCaches()
                AutomationState.clearTestLog(applicationContext)
                if (wiped) {
                    AutomationState.setAppCacheEpoch(applicationContext, AutomationState.APP_CACHE_EPOCH)
                    Log.i("BingwaFgService", "One-time cache wipe complete for epoch ${AutomationState.APP_CACHE_EPOCH}")
                }
            }
        } catch (t: Throwable) {
            Log.w("BingwaFgService", "Startup cache wipe deferred safely: ${t.message}")
        }

        ensureChannel()
        startForegroundSafely()
        registerBackupSmsReceiver()

        // Fast Path A C2B queue poll (every 10s) + Path B sync loop while running
        scheduler.scheduleWithFixedDelay({
            try {
                if (AutomationState.isRunning(applicationContext) && isNetworkAvailable()) {
                    pollCloudQueueAndRecoverPathB()
                    drainQueuedOrdersIfRunning()
                    syncPendingQueueToCloudflareD1()
                }
            } catch (t: Throwable) {
                Log.w("BingwaFgService", "Scheduled poll tick skipped safely: ${t.message}")
            }
        }, 3L, 10L, TimeUnit.SECONDS)
    }

    private fun startForegroundSafely() {
        try {
            val notification = buildNotification(currentStatusText())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (t: Throwable) {
            Log.w("BingwaFgService", "startForeground deferred safely: ${t.message}")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundSafely()
        updateNotification()
        val preferredSim = AutomationState.getPreferredSimSlot(applicationContext)
        when (intent?.action) {
            ACTION_PROCESS_ORDER -> {
                val transId = intent.getStringExtra(EXTRA_TRANS_ID) ?: return START_STICKY
                val phone = intent.getStringExtra(EXTRA_PHONE) ?: return START_STICKY
                val amount = intent.getDoubleExtra(EXTRA_AMOUNT, 0.0)
                val simSlot = intent.getIntExtra(EXTRA_SIM_SLOT, preferredSim).coerceIn(1, 2)
                val ussdOverride = intent.getStringExtra(EXTRA_USSD_CODE).orEmpty().trim()
                if (AutomationState.isRunning(applicationContext)) {
                    executor.execute { processOrderWithShortWakeLock(transId, phone, amount, simSlot, ussdOverride) }
                }
            }
            ACTION_RESET_SMS_LISTENER -> {
                reregisterBackupSmsReceiver()
                AutomationState.setRecoveryReason(applicationContext, null)
                updateNotification()
                Log.i("BingwaFgService", "SMS listener reset & re-registered cleanly")
            }
            ACTION_DIAL_USSD -> {
                val rawCode = intent.getStringExtra(EXTRA_USSD_CODE).orEmpty().trim()
                val simSlot = intent.getIntExtra(EXTRA_SIM_SLOT, preferredSim).coerceIn(1, 2)
                val transId = intent.getStringExtra(EXTRA_TRANS_ID) ?: "MANUAL_${System.currentTimeMillis()}"
                if (isValidUssdCode(rawCode)) {
                    executor.execute { dialManualUssd(transId, rawCode, simSlot) }
                }
            }
            ACTION_CHECK_BALANCE -> {
                val rawCode = intent.getStringExtra(EXTRA_USSD_CODE).orEmpty().trim().ifBlank { "*144#" }
                val simSlot = intent.getIntExtra(EXTRA_SIM_SLOT, preferredSim).coerceIn(1, 2)
                if (isValidUssdCode(rawCode)) {
                    executor.execute { runBalanceCheck(rawCode, simSlot) }
                }
            }
            ACTION_TEST_USSD -> {
                val offerId = intent.getIntExtra(EXTRA_OFFER_ID, 1)
                val simSlot = intent.getIntExtra(EXTRA_SIM_SLOT, preferredSim).coerceIn(1, 2)
                val phone = intent.getStringExtra(EXTRA_PHONE).orEmpty().trim().ifBlank { "0700000000" }
                executor.execute { runTestUssd(offerId, phone, simSlot) }
            }
            ACTION_RESET_HISTORY -> {
                executor.execute {
                    inFlightTransIds.clear()
                    BingwaAccessibilityService.clearFallbackQueue()
                    db.clearDispatchHistory()
                    AutomationState.clearTestLog(applicationContext)
                    AutomationState.notifyUi(applicationContext)
                    Log.i("BingwaFgService", "Local dispatch history cleared for fresh start")
                }
            }
            ACTION_SYNC_NOW -> {
                executor.execute {
                    if (AutomationState.isRunning(applicationContext)) {
                        pollCloudQueueAndRecoverPathB()
                        drainQueuedOrdersIfRunning()
                    }
                    syncPendingQueueToCloudflareD1()
                }
            }
            ACTION_REFRESH_STATE -> {
                if (!smsReceiverRegistered) registerBackupSmsReceiver()
                if (!AutomationState.isRunning(applicationContext)) {
                    BingwaAccessibilityService.clearFallbackQueue()
                }
                updateNotification()
                if (AutomationState.isRunning(applicationContext)) {
                    executor.execute {
                        pollCloudQueueAndRecoverPathB()
                        syncPendingQueueToCloudflareD1()
                    }
                }
            }
            else -> {
                if (AutomationState.isRunning(applicationContext)) {
                    executor.execute {
                        pollCloudQueueAndRecoverPathB()
                        syncPendingQueueToCloudflareD1()
                    }
                }
            }
        }
        return START_STICKY
    }

    private fun registerBackupSmsReceiver() {
        if (smsReceiverRegistered) return
        try {
            val receiver = backupSmsReceiver ?: MpesaSmsReceiver().also { backupSmsReceiver = it }
            val filter = IntentFilter(Telephony.Sms.Intents.SMS_RECEIVED_ACTION).apply {
                priority = 998
            }
            ContextCompat.registerReceiver(
                this,
                receiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
            smsReceiverRegistered = true
            AutomationState.setSmsReceiverActive(applicationContext, true)
        } catch (ex: Exception) {
            smsReceiverRegistered = false
            AutomationState.setSmsReceiverActive(applicationContext, false)
            Log.w("BingwaFgService", "Failed to register backup SMS receiver: ${ex.message}")
            AutomationState.setRecoveryReason(applicationContext, "SMS listener registration failed — tap Reset SMS or Grant Permissions.")
        }
    }

    private fun reregisterBackupSmsReceiver() {
        if (smsReceiverRegistered && backupSmsReceiver != null) {
            try {
                unregisterReceiver(backupSmsReceiver)
            } catch (_: IllegalArgumentException) {
                // Already unregistered
            }
            smsReceiverRegistered = false
        }
        registerBackupSmsReceiver()
    }

    /**
     * Path A: Polls Cloudflare Worker Daraja C2B cloud queue (/api/device/orders).
     * Strictly deduplicates by TransID against local SQLite so Path A + Path B never double-deliver.
     * If Path A sees a payment while Path B looks stale, killed, or unpermitted, triggers auto-recovery.
     */
    private fun pollCloudQueueAndRecoverPathB() {
        if (!isNetworkAvailable()) return
        val token = BuildConfig.DEVICE_SYNC_TOKEN.trim()
        if (token.isBlank()) return
        val baseUrl = resolveWorkerBaseUrl()

        try {
            val pollUrl = "$baseUrl/api/device/orders?till=${BuildConfig.MPESA_TILL}&shortcode=${BuildConfig.MPESA_SHORTCODE}"
            val conn = (URL(pollUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10000
                readTimeout = 12000
                setRequestProperty("Authorization", "Bearer $token")
            }
            if (conn.responseCode in 200..299) {
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                AutomationState.recordC2bPollTime(applicationContext)
                val json = JSONObject(body)
                val serverResetEpoch = json.optString("history_reset_epoch").trim()
                if (serverResetEpoch.isNotBlank() && serverResetEpoch != AutomationState.getLastResetEpoch(applicationContext)) {
                    inFlightTransIds.clear()
                    BingwaAccessibilityService.clearFallbackQueue()
                    db.clearDispatchHistory()
                    AutomationState.clearTestLog(applicationContext)
                    AutomationState.setLastResetEpoch(applicationContext, serverResetEpoch)
                    AutomationState.notifyUi(applicationContext)
                    Log.i("BingwaFgService", "Applied server history_reset_epoch=$serverResetEpoch; cleared local dispatch history")
                }
                syncOffersCatalogFromD1(baseUrl, token)
                val orders = json.optJSONArray("orders") ?: JSONArray()
                val preferredSim = AutomationState.getPreferredSimSlot(applicationContext)
                var sawNewC2bOrder = false

                for (i in 0 until orders.length()) {
                    val o = orders.optJSONObject(i) ?: continue
                    val transId = o.optString("trans_id").trim().uppercase()
                    if (transId.isBlank()) continue
                    val phone = o.optString("customer_phone").trim()
                    val amount = o.optDouble("amount", 0.0)
                    val matched = db.findCachedOfferByAmount(amount) ?: BingwaOffersCatalog.matchByAmount(amount)
                    val rawExpanded = o.optString("ussd_code").trim().ifBlank {
                        matched?.let { BingwaOffersCatalog.expandUssd(it.ussdTemplate, phone) } ?: ""
                    }
                    val expanded = if (rawExpanded.isNotBlank()) {
                        BingwaOffersCatalog.normalizeUssdForDial(rawExpanded, phone)
                    } else ""
                    val orderSim = o.optInt("sim_slot", preferredSim).coerceIn(1, 2)
                    val execLine = o.optString("execution_line").ifBlank {
                        AutomationState.formatExecutionLine(applicationContext, orderSim)
                    }
                    val localOrder = LocalOrder(
                        transId = transId,
                        customerPhone = phone,
                        customerName = o.optString("customer_name").takeIf { it.isNotBlank() },
                        amount = amount,
                        offerName = o.optString("offer_name").ifBlank { matched?.name ?: "C2B KSh $amount" },
                        ussdCode = expanded.ifBlank { null },
                        simSlot = orderSim,
                        status = "queued",
                        channel = "ussd_single_shot",
                        syncState = "synced",
                        executionLine = execLine,
                        bingwaPriceKes = o.optDouble("bingwa_price_kes", matched?.bingwaPriceKes ?: amount),
                        safaricomPriceKes = o.optDouble("safaricom_price_kes", matched?.safaricomPriceKes ?: o.optDouble("agent_kes", 0.0))
                    )
                    val rowId = db.insertIfNew(localOrder)
                    if (rowId != -1L) {
                        sawNewC2bOrder = true
                        AutomationState.notifyUi(applicationContext)
                        if (AutomationState.isRunning(applicationContext)) {
                            processOrderWithShortWakeLock(
                                transId, phone, amount, localOrder.simSlot, localOrder.ussdCode.orEmpty()
                            )
                        }
                    }
                }

                // Auto-recovery check when Path A sees ANY C2B payment while Path B looks stale/unpermitted
                if (sawNewC2bOrder || orders.length() > 0) {
                    val smsPermitted = hasSmsPermissions()
                    val lastSms = AutomationState.getLastSmsHeartbeatMs(applicationContext)
                    val stale = lastSms == 0L || (System.currentTimeMillis() - lastSms) > SMS_STALE_THRESHOLD_MS
                    if (!smsPermitted) {
                        AutomationState.setSmsReceiverActive(applicationContext, false)
                        AutomationState.setRecoveryReason(
                            applicationContext,
                            "Path A received C2B payment while SMS permission is denied. Tap Grant Permissions."
                        )
                    } else if (stale || !smsReceiverRegistered) {
                        reregisterBackupSmsReceiver()
                        updateNotification()
                        AutomationState.setRecoveryReason(
                            applicationContext,
                            "Path A (C2B) saw payment while SMS listener looked stale — auto-restarted receiver."
                        )
                    }
                }
            }
            conn.disconnect()
        } catch (ex: Exception) {
            Log.w("BingwaFgService", "C2B cloud poll deferred: ${ex.message}")
        }
    }

    private fun syncOffersCatalogFromD1(baseUrl: String, token: String) {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL("$baseUrl/api/device/offers").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 10000
                setRequestProperty("Authorization", "Bearer $token")
            }
            if (conn.responseCode in 200..299) {
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(body)
                val d1Connected = json.optBoolean("d1_connected", false)
                val offers = json.optJSONArray("offers")
                if (d1Connected && offers != null) {
                    db.replaceCachedOffers(offers.toString(), allowEmpty = true)
                }
            }
        } catch (t: Throwable) {
            Log.w("BingwaFgService", "Offers sync deferred: ${t.message}")
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun hasSmsPermissions(): Boolean {
        val readOk = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED
        val recvOk = ContextCompat.checkSelfPermission(this, Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED
        return readOk && recvOk
    }

    private fun drainQueuedOrdersIfRunning() {
        val queued = db.getQueuedOrders(10)
        for (order in queued) {
            if (!AutomationState.isRunning(applicationContext)) break
            processOrderWithShortWakeLock(
                order.transId,
                order.customerPhone,
                order.amount,
                order.simSlot,
                order.ussdCode.orEmpty()
            )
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
                allowCallFallback = true,
                callback = object : UssdDispatcher.Callback {
                    override fun onSuccess(transId: String, responseText: String, channel: String, executionLine: String) {
                        AutomationState.recordTestLog(applicationContext, "$executionLine · Dialed $ussdCode → $responseText")
                    }

                    override fun onFailure(
                        transId: String,
                        error: String,
                        triggerAccessibilityFallback: Boolean,
                        executionLine: String
                    ) {
                        AutomationState.recordTestLog(applicationContext, "$executionLine · Failed $ussdCode: $error")
                    }
                }
            )
        } finally {
            if (wakeLock.isHeld) wakeLock.release()
        }
    }

    private fun parseBalanceResponse(rawResponse: String): String? {
        return AirtimeBalanceParser.parseDisplayString(rawResponse)
    }

    private fun runBalanceCheck(ussdCode: String, simSlot: Int) {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ScanfordZion::BalanceWakeLock")
        wakeLock.setReferenceCounted(false)
        try {
            wakeLock.acquire(SHORT_WAKELOCK_MS)
            dispatcher.sendSingleShot(
                transId = "BAL_${System.currentTimeMillis()}",
                ussdCode = ussdCode,
                simSlot = simSlot,
                allowAccessibilityFallback = false,
                allowCallFallback = false,
                callback = object : UssdDispatcher.Callback {
                    override fun onSuccess(transId: String, responseText: String, channel: String, executionLine: String) {
                        val figure = parseBalanceResponse(responseText)
                        if (figure != null) {
                            AutomationState.recordAirtimeBalance(applicationContext, figure)
                            executor.execute { syncPendingQueueToCloudflareD1(forceBalanceSync = true) }
                        } else {
                            // Keep previous clean numeric balance rather than displaying promo/expiry text
                            Log.w("BingwaFgService", "Unmatched *144# response ignored for clean display")
                        }
                    }

                    override fun onFailure(
                        transId: String,
                        error: String,
                        triggerAccessibilityFallback: Boolean,
                        executionLine: String
                    ) {
                        Log.w("BingwaFgService", "Balance check failed: $error")
                    }
                }
            )
        } finally {
            if (wakeLock.isHeld) wakeLock.release()
        }
    }

    private fun runTestUssd(offerId: Int, phone: String, simSlot: Int) {
        val offer = db.findCachedOfferById(offerId) ?: BingwaOffersCatalog.findById(offerId) ?: BingwaOffersCatalog.ALL.firstOrNull()
        if (offer == null) {
            AutomationState.recordTestLog(applicationContext, "TEST FAIL · No offer available for ID $offerId")
            return
        }
        val dialed = BingwaOffersCatalog.expandUssd(offer.ussdTemplate, phone)
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ScanfordZion::TestUssdWakeLock")
        wakeLock.setReferenceCounted(false)
        try {
            wakeLock.acquire(SHORT_WAKELOCK_MS)
            dispatcher.sendSingleShot(
                transId = "TEST_${offer.id}_${System.currentTimeMillis()}",
                ussdCode = dialed,
                simSlot = simSlot,
                allowAccessibilityFallback = true,
                allowCallFallback = false,
                customerPhone = phone,
                callback = object : UssdDispatcher.Callback {
                    override fun onSuccess(transId: String, responseText: String, channel: String, executionLine: String) {
                        val msg = responseText.ifBlank { "No confirmation received" }
                        val outcome = UssdResponseClassifier.classify(msg)
                        if (outcome != "fulfilled") {
                            db.recordTestUssdLog(offer.id, offer.name, simSlot, dialed, msg, outcome)
                            AutomationState.recordTestLog(
                                applicationContext,
                                "TEST REVIEW · ${offer.name} ($executionLine)\nDialed: $dialed\nMMI: $msg"
                            )
                            return
                        }
                        db.recordTestUssdLog(offer.id, offer.name, simSlot, dialed, msg, "ok")
                        AutomationState.recordTestLog(
                            applicationContext,
                            "TEST OK · ${offer.name} ($executionLine)\nDialed: $dialed\nMMI: $msg"
                        )
                    }

                    override fun onNeedsReview(transId: String, responseText: String, channel: String, executionLine: String) {
                        db.recordTestUssdLog(offer.id, offer.name, simSlot, dialed, responseText, "manual_review")
                        AutomationState.recordTestLog(
                            applicationContext,
                            "TEST REVIEW · ${offer.name} ($executionLine)\nDialed: $dialed\nMMI: $responseText"
                        )
                    }

                    override fun onFailure(
                        transId: String,
                        error: String,
                        triggerAccessibilityFallback: Boolean,
                        executionLine: String
                    ) {
                        db.recordTestUssdLog(offer.id, offer.name, simSlot, dialed, error, "failed")
                        AutomationState.recordTestLog(
                            applicationContext,
                            "TEST FAIL · ${offer.name} ($executionLine)\nDialed: $dialed\nErr: $error"
                        )
                    }
                }
            )
        } finally {
            if (wakeLock.isHeld) wakeLock.release()
        }
    }

    private fun processOrderWithShortWakeLock(
        transId: String,
        phone: String,
        amount: Double,
        simSlot: Int,
        ussdOverride: String
    ) {
        if (!AutomationState.isRunning(applicationContext)) return
        val cleanTransId = transId.trim().uppercase()
        if (cleanTransId.isBlank()) return
        // Atomic in-memory guard paired with SQLite UNIQUE(trans_id) prevents Path A/B double-dial
        if (!inFlightTransIds.add(cleanTransId)) {
            Log.i("BingwaFgService", "Order already in-flight; skipping duplicate dial: $cleanTransId")
            return
        }
        val matched = db.findCachedOfferByAmount(amount) ?: BingwaOffersCatalog.matchByAmount(amount)
        val normalizedOverride = if (ussdOverride.isNotBlank()) {
            BingwaOffersCatalog.normalizeUssdForDial(ussdOverride, phone)
        } else ""
        val ussd = when {
            normalizedOverride.isNotBlank() && isValidUssdCode(normalizedOverride) -> normalizedOverride
            matched != null -> BingwaOffersCatalog.expandUssd(matched.ussdTemplate, phone)
            else -> {
                inFlightTransIds.remove(cleanTransId)
                db.updateStatus(cleanTransId, "manual_review", "ussd_single_shot", "No matching offer for KSh $amount")
                AutomationState.notifyUi(applicationContext)
                return
            }
        }
        val effectiveSim = simSlot.coerceIn(1, 2)
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = acquireTimedUssdWakeLock(pm, "ScanfordZion::OrderWakeLock")
        var dispatchedAsync = false
        try {
            val executionLine = dispatcher.resolveExecutionLineLabel(effectiveSim)
            val routeB = AggregatorAdapter.fulfillWithAggregator(
                LocalOrder(
                    transId = cleanTransId,
                    customerPhone = phone,
                    customerName = null,
                    amount = amount,
                    offerName = matched?.name ?: "Amount KSh $amount",
                    ussdCode = ussd,
                    simSlot = effectiveSim,
                    status = "queued",
                    channel = "ussd_single_shot",
                    syncState = "pending_sync",
                    executionLine = executionLine,
                    bingwaPriceKes = matched?.bingwaPriceKes ?: amount,
                    safaricomPriceKes = matched?.safaricomPriceKes ?: 0.0
                )
            )
            if (routeB.ok) {
                db.updateStatus(cleanTransId, "fulfilled", "aggregator_route_b", null, executionLine, routeB.reference)
                AutomationState.notifyUi(applicationContext)
                syncPendingQueueToCloudflareD1()
                return
            }

            dispatchedAsync = true
            dispatcher.sendSingleShot(
                transId = cleanTransId,
                ussdCode = ussd,
                simSlot = effectiveSim,
                allowAccessibilityFallback = true,
                allowCallFallback = true,
                customerPhone = phone,
                callback = object : UssdDispatcher.Callback {
                    override fun onSuccess(transId: String, responseText: String, channel: String, executionLine: String) {
                        inFlightTransIds.remove(cleanTransId)
                        releaseWakeLockSafely(wakeLock)
                        val outcome = UssdResponseClassifier.classify(responseText)
                        val err = if (outcome == "fulfilled") null else responseText.take(400)
                        db.updateStatus(transId, outcome, channel, err, executionLine, responseText)
                        AutomationState.notifyUi(applicationContext)
                        executor.execute { syncPendingQueueToCloudflareD1() }
                    }

                    override fun onNeedsReview(transId: String, responseText: String, channel: String, executionLine: String) {
                        inFlightTransIds.remove(cleanTransId)
                        releaseWakeLockSafely(wakeLock)
                        db.updateStatus(transId, "manual_review", channel, responseText.take(400), executionLine, responseText)
                        AutomationState.notifyUi(applicationContext)
                        executor.execute { syncPendingQueueToCloudflareD1() }
                    }

                    override fun onFailure(
                        transId: String,
                        error: String,
                        triggerAccessibilityFallback: Boolean,
                        executionLine: String
                    ) {
                        inFlightTransIds.remove(cleanTransId)
                        releaseWakeLockSafely(wakeLock)
                        val channel = if (triggerAccessibilityFallback) "accessibility_fallback" else "ussd_single_shot"
                        db.updateStatus(transId, "failed", channel, error, executionLine, error)
                        AutomationState.notifyUi(applicationContext)
                        executor.execute { syncPendingQueueToCloudflareD1() }
                    }
                }
            )
        } finally {
            if (!dispatchedAsync) {
                inFlightTransIds.remove(cleanTransId)
                releaseWakeLockSafely(wakeLock)
            }
        }
    }

    /**
     * When an incoming matched payment arrives while the screen is off/locked (Redmi 14C / HyperOS),
     * acquire a brief timed screen WakeLock (capped at LOCKED_SCREEN_WAKELOCK_MS) to wake the display
     * for SIM 1 USSD execution, then release immediately once dispatched.
     * When the screen is already interactive (e.g., user on WhatsApp/TikTok), acquire only a short
     * PARTIAL_WAKE_LOCK so the foreground app is never interrupted.
     */
    private fun acquireTimedUssdWakeLock(pm: PowerManager, tag: String): PowerManager.WakeLock {
        val keyguard = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val isLockedOrAsleep = !pm.isInteractive || keyguard?.isKeyguardLocked == true
        val flags = if (isLockedOrAsleep) {
            @Suppress("DEPRECATION")
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP
        } else {
            PowerManager.PARTIAL_WAKE_LOCK
        }
        val timeoutMs = if (isLockedOrAsleep) LOCKED_SCREEN_WAKELOCK_MS else SHORT_WAKELOCK_MS
        val wakeTag = if (isLockedOrAsleep) "${tag}Locked" else tag
        return pm.newWakeLock(flags, wakeTag).apply {
            setReferenceCounted(false)
            acquire(timeoutMs)
        }
    }

    private fun releaseWakeLockSafely(wakeLock: PowerManager.WakeLock?) {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock.release()
            }
        } catch (ex: Exception) {
            Log.w("BingwaFgService", "WakeLock release warning: ${ex.message}")
        }
    }

    private fun syncPendingQueueToCloudflareD1(forceBalanceSync: Boolean = false) {
        if (!isNetworkAvailable()) return
        val baseUrl = resolveWorkerBaseUrl()
        val token = BuildConfig.DEVICE_SYNC_TOKEN.trim()
        if (token.isBlank()) return
        val pending = db.getPendingSyncOrders(50)
        val balanceSnapshot = AutomationState.getAirtimeBalance(applicationContext)
        if (pending.isEmpty() && (!forceBalanceSync || balanceSnapshot.isBlank())) return

        try {
            val ordersJson = JSONArray()
            pending.forEach { o ->
                ordersJson.put(
                    JSONObject().apply {
                        put("trans_id", o.transId)
                        put("customer_phone", o.customerPhone)
                        put("customer_name", o.customerName ?: "")
                        put("amount", o.amount)
                        put("bingwa_price_kes", o.bingwaPriceKes)
                        put("safaricom_price_kes", o.safaricomPriceKes)
                        put("agent_kes", o.safaricomPriceKes)
                        put("offer_name", o.offerName)
                        put("ussd_code", o.ussdCode ?: "")
                        put("ussd_response", o.ussdResponse ?: "")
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
                put("mpesa_till", BuildConfig.MPESA_TILL)
                put("mpesa_shortcode", BuildConfig.MPESA_SHORTCODE)
                put("dialing_msisdn", AutomationState.getDialingMsisdn(applicationContext))
                put("preferred_sim_slot", AutomationState.getPreferredSimSlot(applicationContext))
                put("airtime_balance", AutomationState.getAirtimeBalance(applicationContext))
                put("daily_airtime_used_kes", db.getDailyAirtimeUsedKes())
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
                if (pending.isNotEmpty()) db.markSynced(pending.map { it.transId })
                AutomationState.recordSyncTime(applicationContext)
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
        val checkChars = code.replace("BF", "")
        return code.length in 3..48 && Regex("""^[*0-9#]+$""").matches(checkChars)
    }

    private fun currentStatusText(): String {
        val stateLabel = if (AutomationState.isRunning(applicationContext)) "RUNNING" else "PAUSED"
        val msisdn = AutomationState.getDialingMsisdn(applicationContext)
        val sim = AutomationState.getPreferredSimSlot(applicationContext)
        return "$stateLabel · Till ${BuildConfig.MPESA_TILL} · $msisdn (SIM $sim)"
    }

    private fun updateNotification() {
        try {
            val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            mgr.notify(NOTIFICATION_ID, buildNotification(currentStatusText()))
        } catch (t: Throwable) {
            Log.w("BingwaFgService", "updateNotification skipped safely: ${t.message}")
        }
    }

    private fun ensureChannel() {
        try {
            val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channel = NotificationChannel(CHANNEL_ID, "Bingwa Auto Dispatch", NotificationManager.IMPORTANCE_LOW)
            mgr.createNotificationChannel(channel)
        } catch (t: Throwable) {
            Log.w("BingwaFgService", "ensureChannel skipped safely: ${t.message}")
        }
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

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep SMS listener & foreground service running over WhatsApp, TikTok, or any app on HyperOS
        // without ever launching or switching to any Activity.
        if (AutomationState.isRunning(applicationContext)) {
            if (!smsReceiverRegistered) registerBackupSmsReceiver()
            updateNotification()
            Log.i("BingwaFgService", "App task removed while RUNNING — keeping background SMS/USSD listener active")
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        scheduler.shutdownNow()
        executor.shutdown()
        if (smsReceiverRegistered && backupSmsReceiver != null) {
            try {
                unregisterReceiver(backupSmsReceiver)
            } catch (_: IllegalArgumentException) {
                // ignore
            }
        }
        AutomationState.setSmsReceiverActive(applicationContext, false)
        super.onDestroy()
    }

    companion object {
        const val DEFAULT_WORKER_URL = "https://mpesa-auto-bundles-backend.otsohaphilip.workers.dev"
        const val CHANNEL_ID = "sze_bingwa_dispatch"
        const val NOTIFICATION_ID = 1731432
        const val SHORT_WAKELOCK_MS = 20_000L
        const val LOCKED_SCREEN_WAKELOCK_MS = 10_000L
        const val SMS_STALE_THRESHOLD_MS = 30 * 60 * 1000L

        const val ACTION_PROCESS_ORDER = "com.scanfordzion.bingwa.PROCESS_ORDER"
        const val ACTION_SYNC_NOW = "com.scanfordzion.bingwa.SYNC_NOW"
        const val ACTION_DIAL_USSD = "com.scanfordzion.bingwa.DIAL_USSD"
        const val ACTION_CHECK_BALANCE = "com.scanfordzion.bingwa.CHECK_BALANCE"
        const val ACTION_TEST_USSD = "com.scanfordzion.bingwa.TEST_USSD"
        const val ACTION_RESET_SMS_LISTENER = "com.scanfordzion.bingwa.RESET_SMS_LISTENER"
        const val ACTION_RESET_HISTORY = "com.scanfordzion.bingwa.RESET_HISTORY"
        const val ACTION_REFRESH_STATE = "com.scanfordzion.bingwa.REFRESH_STATE"

        const val EXTRA_TRANS_ID = "trans_id"
        const val EXTRA_PHONE = "customer_phone"
        const val EXTRA_AMOUNT = "amount"
        const val EXTRA_SIM_SLOT = "sim_slot"
        const val EXTRA_USSD_CODE = "ussd_code"
        const val EXTRA_OFFER_ID = "offer_id"
    }
}
