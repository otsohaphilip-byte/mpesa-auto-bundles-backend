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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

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
    private val simLocks = arrayOf(Any(), Any())
    private lateinit var db: OrderDatabaseHelper
    private lateinit var dispatcher: UssdDispatcher
    private var backupSmsReceiver: MpesaSmsReceiver? = null
    private var smsReceiverRegistered = false

    override fun onCreate() {
        super.onCreate()
        db = OrderDatabaseHelper(applicationContext)
        dispatcher = UssdDispatcher(applicationContext)
        ensureChannel()
        startForeground(NOTIFICATION_ID, buildNotification(currentStatusText()))
        registerBackupSmsReceiver()
        // Fast Path A C2B queue poll (every 10s) + Path B sync loop while running
        scheduler.scheduleWithFixedDelay({
            if (AutomationState.isRunning(applicationContext)) {
                // Always drain local queued SMS orders over SIM 1 GSM/USSD even when offline.
                drainQueuedOrdersIfRunning()
                if (isNetworkAvailable()) {
                    syncOffersFromD1()
                    pollCloudQueueAndRecoverPathB()
                    drainQueuedOrdersIfRunning()
                    syncPendingQueueToCloudflareD1()
                }
            }
        }, 2L, 8L, TimeUnit.SECONDS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        updateNotification()
        val preferredSim = AutomationState.getPreferredSimSlot(applicationContext)
        when (intent?.action) {
            ACTION_PROCESS_ORDER -> {
                val transId = intent.getStringExtra(EXTRA_TRANS_ID) ?: return START_STICKY
                val phone = intent.getStringExtra(EXTRA_PHONE) ?: return START_STICKY
                val amount = intent.getDoubleExtra(EXTRA_AMOUNT, 0.0)
                val simSlot = 1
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
                val simSlot = 1
                val transId = intent.getStringExtra(EXTRA_TRANS_ID) ?: "MANUAL_${System.currentTimeMillis()}"
                if (isValidUssdCode(rawCode)) {
                    executor.execute { dialManualUssd(transId, rawCode, simSlot) }
                }
            }
            ACTION_CHECK_BALANCE -> {
                val rawCode = intent.getStringExtra(EXTRA_USSD_CODE).orEmpty().trim().ifBlank { "*144#" }
                val simSlot = 1
                if (isValidUssdCode(rawCode)) {
                    executor.execute { runBalanceCheck(rawCode, simSlot) }
                }
            }
            ACTION_TEST_USSD -> {
                val offerId = intent.getIntExtra(EXTRA_OFFER_ID, -1)
                val simSlot = 1
                val phone = intent.getStringExtra(EXTRA_PHONE).orEmpty().trim()
                executor.execute { runTestUssd(offerId, phone, simSlot) }
            }
            ACTION_SYNC_NOW -> {
                executor.execute {
                    if (isNetworkAvailable()) syncOffersFromD1()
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
                val orders = json.optJSONArray("orders") ?: JSONArray()
                val preferredSim = AutomationState.getPreferredSimSlot(applicationContext)
                var sawNewC2bOrder = false

                for (i in 0 until orders.length()) {
                    val o = orders.optJSONObject(i) ?: continue
                    val transId = o.optString("trans_id").trim().uppercase()
                    if (transId.isBlank()) continue
                    val phone = o.optString("customer_phone").trim()
                    val amount = o.optDouble("amount", 0.0)
                    val matched = BingwaOffersCatalog.matchByAmount(applicationContext, amount)
                    val rawExpanded = o.optString("ussd_code").trim().ifBlank {
                        matched?.let { BingwaOffersCatalog.expandUssd(it.ussdTemplate, phone) } ?: ""
                    }
                    val expanded = if (rawExpanded.isNotBlank()) {
                        BingwaOffersCatalog.normalizeUssdForDial(rawExpanded, phone).orEmpty()
                    } else ""
                    val orderSim = 1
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
                        status = if (expanded.isNotBlank()) "queued" else "manual_review",
                        channel = "ussd_single_shot",
                        syncState = "synced",
                        executionLine = execLine,
                        bingwaPriceKes = o.optDouble("agent_price", o.optDouble("bingwa_price_kes", matched?.agentPrice ?: amount)),
                        safaricomPriceKes = o.optDouble("safaricom_price", o.optDouble("safaricom_price_kes", matched?.safaricomPrice ?: o.optDouble("agent_kes", 0.0)))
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
        val cleaned = rawResponse.replace(Regex("""\s+"""), " ").trim()
        if (cleaned.isBlank()) return null
        val strictMatch = AIRTIME_BAL_REGEX.find(cleaned)
        if (strictMatch != null) {
            return "KSh ${strictMatch.groupValues[1]}"
        }
        val altMatch = BALANCE_KES_REGEX.find(cleaned)
        if (altMatch != null) {
            return "KSh ${altMatch.groupValues[1]}"
        }
        val suffixMatch = BALANCE_SUFFIX_REGEX.find(cleaned)
        if (suffixMatch != null) {
            return "KSh ${suffixMatch.groupValues[1]}"
        }
        return null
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
                allowCallFallback = true,
                callback = object : UssdDispatcher.Callback {
                    override fun onSuccess(transId: String, responseText: String, channel: String, executionLine: String) {
                        val figure = parseBalanceResponse(responseText)
                        if (figure != null) {
                            AutomationState.recordAirtimeBalance(applicationContext, figure)
                        } else {
                            Log.w("BingwaFgService", "Unmatched *144# response ignored for clean display")
                        }
                    }

                    override fun onNeedsReview(transId: String, reason: String, channel: String, executionLine: String) {
                        val figure = parseBalanceResponse(reason)
                        if (figure != null) {
                            AutomationState.recordAirtimeBalance(applicationContext, figure)
                        } else {
                            Log.w("BingwaFgService", "Unconfirmed *144# response ignored for clean display: $reason")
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
        val validPhone = BingwaOffersCatalog.normalizeKenyanPhoneStrict(phone)
        if (validPhone == null) {
            AutomationState.recordTestLog(applicationContext, "TEST BLOCKED · Invalid customer number (use 07..., 01..., 2547..., or 2541...)")
            return
        }
        val offer = BingwaOffersCatalog.findById(applicationContext, offerId)
        if (offer == null) {
            AutomationState.recordTestLog(applicationContext, "TEST BLOCKED · Offer #$offerId not found in synced D1 catalog")
            return
        }
        val dialed = BingwaOffersCatalog.expandUssd(offer.ussdTemplate, validPhone)
        if (dialed.isNullOrBlank()) {
            AutomationState.recordTestLog(applicationContext, "TEST BLOCKED · Failed to expand BF template for ${offer.name}")
            return
        }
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
                callback = object : UssdDispatcher.Callback {
                    override fun onSuccess(transId: String, responseText: String, channel: String, executionLine: String) {
                        val msg = responseText.ifBlank { "Confirmed ($channel)" }
                        db.recordTestUssdLog(offer.id, offer.name, simSlot, dialed, msg, "ok")
                        AutomationState.recordTestLog(
                            applicationContext,
                            "TEST OK · ${offer.name} ($executionLine)\nDialed: $dialed\nMMI: $msg"
                        )
                    }

                    override fun onNeedsReview(transId: String, reason: String, channel: String, executionLine: String) {
                        db.recordTestUssdLog(offer.id, offer.name, simSlot, dialed, reason, "manual_review")
                        AutomationState.recordTestLog(
                            applicationContext,
                            "TEST REVIEW · ${offer.name} ($executionLine)\nDialed: $dialed\nMMI: $reason"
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

    private fun isNonRetryableError(message: String?): Boolean {
        val lower = message?.trim()?.lowercase(Locale.US).orEmpty()
        return NON_RETRYABLE_PATTERNS.any { lower.contains(it) }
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
        val matched = BingwaOffersCatalog.matchByAmount(applicationContext, amount)
        val normalizedOverride = if (ussdOverride.isNotBlank()) {
            BingwaOffersCatalog.normalizeUssdForDial(ussdOverride, phone).orEmpty()
        } else ""
        val expandedFromOffer = matched?.let { BingwaOffersCatalog.expandUssd(it.ussdTemplate, phone) }.orEmpty()
        val ussd = when {
            normalizedOverride.isNotBlank() && !normalizedOverride.contains("BF") && isValidUssdCode(normalizedOverride) -> normalizedOverride
            expandedFromOffer.isNotBlank() && !expandedFromOffer.contains("BF") && isValidUssdCode(expandedFromOffer) -> expandedFromOffer
            else -> {
                inFlightTransIds.remove(cleanTransId)
                val reason = if (matched == null) "No matching D1 offer for KSh $amount" else "Invalid customer phone for BF expansion ($phone)"
                db.updateStatus(cleanTransId, "manual_review", "ussd_single_shot", reason)
                db.updateSmsHistoryByTransId(cleanTransId, if (matched == null) "unmatched" else "invalid_phone", "manual_review", reason)
                AutomationState.notifyUi(applicationContext)
                return
            }
        }
        val effectiveSim = 1
        val configuredRetries = AutomationState.getMaxRetries(applicationContext)
        val offerRetries = matched?.retryLimit ?: configuredRetries
        val maxAttempts = (maxOf(configuredRetries, offerRetries) + 1).coerceIn(1, MAX_RETRY_ATTEMPTS)
        val retryDelayMs = AutomationState.getRetryDelaySeconds(applicationContext) * 1000L
        val visibleDialing = AutomationState.isVisibleUssdDialing(applicationContext)
        val simLock = simLocks[effectiveSim - 1]
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = acquireTimedUssdWakeLock(pm, "ScanfordZion::OrderWakeLock")
        try {
            synchronized(simLock) {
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
                        bingwaPriceKes = matched?.agentPrice ?: amount,
                        safaricomPriceKes = matched?.safaricomPrice ?: 0.0
                    )
                )
                if (routeB.ok) {
                    db.updateStatus(cleanTransId, "fulfilled", "aggregator_route_b", null, executionLine, routeB.reference)
                    db.updateSmsHistoryByTransId(cleanTransId, "matched", "fulfilled", null)
                    AutomationState.notifyUi(applicationContext)
                    syncPendingQueueToCloudflareD1()
                    return
                }

                var finalStatus = "manual_review"
                var finalChannel = "ussd_single_shot"
                var finalMessage = "Unconfirmed USSD response"
                var finalError: String? = finalMessage

                for (attempt in 1..maxAttempts) {
                    if (!AutomationState.isRunning(applicationContext)) {
                        finalStatus = "queued"
                        finalError = "Paused before attempt $attempt/$maxAttempts"
                        finalMessage = finalError
                        break
                    }
                    db.updateStatus(cleanTransId, "dialing", "ussd_single_shot", "Attempt $attempt/$maxAttempts", executionLine)
                    db.updateSmsHistoryByTransId(cleanTransId, "matched", "dialing", "Attempt $attempt/$maxAttempts")
                    AutomationState.notifyUi(applicationContext)

                    val latch = CountDownLatch(1)
                    val outcomeRef = AtomicReference<String>("timeout")
                    val textRef = AtomicReference<String>("USSD timed out after ${USSD_ATTEMPT_TIMEOUT_MS / 1000}s")
                    val chanRef = AtomicReference<String>("ussd_single_shot")

                    dispatcher.sendSingleShot(
                        transId = cleanTransId,
                        ussdCode = ussd,
                        simSlot = effectiveSim,
                        allowAccessibilityFallback = true,
                        allowCallFallback = visibleDialing && (attempt == maxAttempts),
                        callback = object : UssdDispatcher.Callback {
                            override fun onSuccess(transId: String, responseText: String, channel: String, executionLine: String) {
                                chanRef.set(channel)
                                textRef.set(responseText.ifBlank { "Confirmed" })
                                outcomeRef.set("fulfilled")
                                latch.countDown()
                            }

                            override fun onNeedsReview(transId: String, reason: String, channel: String, executionLine: String) {
                                chanRef.set(channel)
                                textRef.set(reason.ifBlank { "Unconfirmed carrier response" })
                                outcomeRef.set("manual_review")
                                latch.countDown()
                            }

                            override fun onFailure(
                                transId: String,
                                error: String,
                                triggerAccessibilityFallback: Boolean,
                                executionLine: String
                            ) {
                                chanRef.set(if (triggerAccessibilityFallback) "accessibility_fallback" else "ussd_single_shot")
                                textRef.set(error.ifBlank { "Carrier rejected USSD" })
                                outcomeRef.set("failed")
                                latch.countDown()
                            }
                        }
                    )

                    val completed = try {
                        latch.await(USSD_ATTEMPT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        false
                    }
                    val outcome = if (completed) outcomeRef.get() else "manual_review"
                    val carrierText = textRef.get().trim().ifBlank { "Unconfirmed carrier response" }
                    finalChannel = chanRef.get()
                    finalMessage = carrierText

                    if (outcome == "fulfilled") {
                        finalStatus = "fulfilled"
                        finalError = null
                        break
                    }
                    if (outcome == "failed" && isNonRetryableError(carrierText)) {
                        finalStatus = "failed"
                        finalError = carrierText
                        break
                    }

                    finalStatus = if (outcome == "failed") "failed" else "manual_review"
                    finalError = carrierText

                    if (attempt < maxAttempts) {
                        db.updateSmsHistoryByTransId(
                            cleanTransId,
                            "matched",
                            "retrying",
                            "Attempt $attempt/$maxAttempts: $carrierText"
                        )
                        try {
                            Thread.sleep(retryDelayMs)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }

                db.updateStatus(cleanTransId, finalStatus, finalChannel, finalError, executionLine, finalMessage)
                db.updateSmsHistoryByTransId(cleanTransId, "matched", finalStatus, finalError)
                AutomationState.notifyUi(applicationContext)
                syncPendingQueueToCloudflareD1()

                // Brief inter-dial gap before releasing per-SIM lock so consecutive dials never overlap.
                try {
                    Thread.sleep(INTER_DIAL_GAP_MS)
                } catch (_: InterruptedException) {
                    // ignore
                }
            }
        } finally {
            inFlightTransIds.remove(cleanTransId)
            releaseWakeLockSafely(wakeLock)
        }
    }

    /** Mirrors the 31-offer catalog from D1 (`scanfordzion_db`) via Worker into local SQLite cache. */
    private fun syncOffersFromD1() {
        if (!isNetworkAvailable()) return
        val token = BuildConfig.DEVICE_SYNC_TOKEN.trim()
        if (token.isBlank()) return
        val baseUrl = resolveWorkerBaseUrl()
        try {
            val conn = (URL("$baseUrl/api/device/offers").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10000
                readTimeout = 12000
                setRequestProperty("Authorization", "Bearer $token")
            }
            if (conn.responseCode in 200..299) {
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(body)
                val arr = json.optJSONArray("offers") ?: JSONArray()
                val parsed = mutableListOf<CatalogOffer>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optInt("id", 0)
                    val code = o.optString("code").trim()
                    if (id <= 0 || code.isBlank()) continue
                    parsed.add(
                        CatalogOffer(
                            id = id,
                            code = code,
                            name = o.optString("name").trim(),
                            category = o.optString("category", "data").trim().lowercase(),
                            agentPrice = o.optDouble("agent_price", o.optDouble("price", 0.0)),
                            safaricomPrice = o.optDouble("safaricom_price", o.optDouble("agent_kes", 0.0)),
                            ussdTemplate = BingwaOffersCatalog.keepTemplateVerbatim(o.optString("ussd_code")),
                            timeWindow = o.optString("time_window", "all_day").trim(),
                            sim = 1,
                            validity = o.optString("validity", "").trim(),
                            active = o.optBoolean("active", true),
                            retryLimit = o.optInt("retry_limit", 2)
                        )
                    )
                }
                if (parsed.isNotEmpty()) {
                    db.replaceCachedOffers(parsed)
                }
            }
            conn.disconnect()
        } catch (ex: Exception) {
            Log.w("BingwaFgService", "Offer cache sync deferred: ${ex.message}")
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

    private fun syncPendingQueueToCloudflareD1() {
        if (!isNetworkAvailable()) return
        val baseUrl = resolveWorkerBaseUrl()
        val token = BuildConfig.DEVICE_SYNC_TOKEN.trim()
        if (token.isBlank()) return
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
                        put("agent_price", o.bingwaPriceKes)
                        put("safaricom_price", o.safaricomPriceKes)
                        put("bingwa_price_kes", o.bingwaPriceKes)
                        put("safaricom_price_kes", o.safaricomPriceKes)
                        put("agent_kes", o.safaricomPriceKes)
                        put("offer_name", o.offerName)
                        put("ussd_code", o.ussdCode ?: "")
                        put("ussd_response", o.ussdResponse ?: "")
                        put("sim", o.simSlot)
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
                val respText = conn.inputStream.bufferedReader().use { it.readText() }
                val respJson = JSONObject(respText)
                val syncedArr = respJson.optJSONArray("synced_ids")
                val confirmedIds = mutableListOf<String>()
                if (syncedArr != null) {
                    for (i in 0 until syncedArr.length()) {
                        val tid = syncedArr.optString(i).trim().uppercase()
                        if (tid.isNotBlank()) confirmedIds.add(tid)
                    }
                } else if (respJson.optInt("failed", 0) == 0) {
                    confirmedIds.addAll(pending.map { it.transId })
                }
                if (confirmedIds.isNotEmpty()) {
                    db.markSynced(confirmedIds)
                    AutomationState.recordSyncTime(applicationContext)
                }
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
        val msisdn = AutomationState.getDialingMsisdn(applicationContext)
        val sim = AutomationState.getPreferredSimSlot(applicationContext)
        return "$stateLabel · Till ${BuildConfig.MPESA_TILL} · $msisdn (SIM $sim)"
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
        const val USSD_ATTEMPT_TIMEOUT_MS = 18_000L
        const val RETRY_COOLDOWN_MS = 4_000L
        const val INTER_DIAL_GAP_MS = 1_500L
        const val MAX_RETRY_ATTEMPTS = 6
        private val NON_RETRYABLE_PATTERNS = listOf(
            "invalid choice",
            "invalid input",
            "invalid selection",
            "invalid mmi",
            "invalid code",
            "insufficient",
            "not enough airtime",
            "wrong option"
        )
        private val AIRTIME_BAL_REGEX = Regex("""Airtime\s*Bal[:\s]*([0-9]+(?:\.[0-9]+)?)\s*KSH""", RegexOption.IGNORE_CASE)
        private val BALANCE_KES_REGEX = Regex("""(?:KSh|KES|Ksh\.?)\s*([0-9,]+(?:\.[0-9]{1,2})?)""", RegexOption.IGNORE_CASE)
        private val BALANCE_SUFFIX_REGEX = Regex("""([0-9,]+(?:\.[0-9]{1,2})?)\s*(?:KSh|KES|Ksh\.?)""", RegexOption.IGNORE_CASE)

        const val ACTION_PROCESS_ORDER = "com.scanfordzion.bingwa.PROCESS_ORDER"
        const val ACTION_SYNC_NOW = "com.scanfordzion.bingwa.SYNC_NOW"
        const val ACTION_DIAL_USSD = "com.scanfordzion.bingwa.DIAL_USSD"
        const val ACTION_CHECK_BALANCE = "com.scanfordzion.bingwa.CHECK_BALANCE"
        const val ACTION_TEST_USSD = "com.scanfordzion.bingwa.TEST_USSD"
        const val ACTION_RESET_SMS_LISTENER = "com.scanfordzion.bingwa.RESET_SMS_LISTENER"
        const val ACTION_REFRESH_STATE = "com.scanfordzion.bingwa.REFRESH_STATE"

        const val EXTRA_TRANS_ID = "trans_id"
        const val EXTRA_PHONE = "customer_phone"
        const val EXTRA_AMOUNT = "amount"
        const val EXTRA_SIM_SLOT = "sim_slot"
        const val EXTRA_USSD_CODE = "ussd_code"
        const val EXTRA_OFFER_ID = "offer_id"
    }
}
