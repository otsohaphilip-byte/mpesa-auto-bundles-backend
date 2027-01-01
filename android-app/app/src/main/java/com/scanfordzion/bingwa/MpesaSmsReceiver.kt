package com.scanfordzion.bingwa

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.os.PowerManager
import android.util.Log

/**
 * Path B: Local Safaricom M-Pesa SMS BroadcastReceiver.
 * Runs continuously over WhatsApp, TikTok, or any foreground app using only SMS + Phone/SIM 1
 * permissions (never launches or switches to unrelated apps).
 * Records SMS heartbeat, parses dual-price offers (bingwa_price_kes vs safaricom_price_kes),
 * deduplicates strictly by TransID in SQLite (shared with Path A C2B queue), queues locally when
 * PAUSED/offline, and hands off to BingwaForegroundService under a brief timed WakeLock when locked.
 */
class MpesaSmsReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        val sender = messages.firstOrNull()?.displayOriginatingAddress?.uppercase().orEmpty()
        val body = messages.joinToString(separator = "") { it.displayMessageBody ?: "" }
        val isMpesaSender = sender.contains("MPESA")
        val hasReceiptPattern = TRANS_ID_REGEX.containsMatchIn(body.trim())
        if (!isMpesaSender && !hasReceiptPattern) return

        val appCtx = context.applicationContext
        val pendingResult = goAsync()
        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val handoffWakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ScanfordZion::SmsHandoffWakeLock")?.apply {
            setReferenceCounted(false)
        }
        try {
            handoffWakeLock?.acquire(SMS_HANDOFF_WAKELOCK_MS)
            AutomationState.recordSmsHeartbeat(appCtx)

            // Save raw M-Pesa SMS to local SQLite FIRST before any parse/network/auth/dial call.
            val db = OrderDatabaseHelper(appCtx)
            val trimmedBody = body.trim()
            val rawTid = TRANS_ID_REGEX.find(trimmedBody)?.groupValues?.get(1)?.uppercase()
            val rawAmount = AMOUNT_REGEX.find(trimmedBody)?.groupValues?.get(1)?.replace(",", "")?.toDoubleOrNull()
            val rawPhone = PHONE_REGEX.find(trimmedBody)?.groupValues?.get(1)
                ?.let { BingwaOffersCatalog.normalizeKenyanPhoneStrict(it) }
                ?.let { "254${it.substring(1)}" }
            val smsRowId = db.insertRawSms(
                sender = sender,
                rawBody = body,
                transId = rawTid,
                amountKes = rawAmount,
                customerMsisdn = rawPhone,
                receivedAtMs = System.currentTimeMillis(),
                matchStatus = "received",
                orderStatus = "pending"
            )
            if (smsRowId == -1L && !rawTid.isNullOrBlank()) {
                Log.i("MpesaSmsReceiver", "Duplicate TransID already saved in sms_inbox_history: $rawTid")
                return
            }

            val preferredSim = AutomationState.getPreferredSimSlot(appCtx)
            val executionLine = AutomationState.formatExecutionLine(appCtx, preferredSim)
            val parsed = parseMpesaSms(body, preferredSim, executionLine, appCtx)
            if (parsed == null) {
                db.updateSmsHistoryById(
                    id = smsRowId,
                    transId = rawTid,
                    amountKes = rawAmount,
                    customerMsisdn = rawPhone,
                    matchStatus = "unparsed",
                    orderStatus = "manual_review",
                    lastError = "Could not extract valid TransID, amount, or Kenyan MSISDN"
                )
                return
            }

            val rowId = db.insertIfNew(parsed)
            if (rowId == -1L) {
                db.updateSmsHistoryById(
                    id = smsRowId,
                    transId = parsed.transId,
                    amountKes = parsed.amount,
                    customerMsisdn = parsed.customerPhone,
                    matchStatus = "duplicate",
                    orderStatus = "skipped",
                    lastError = "Duplicate TransID skipped (Path A/B dedupe)"
                )
                Log.i("MpesaSmsReceiver", "Duplicate TransID skipped (Path A/B dedupe) [${parsed.executionLine}]: ${parsed.transId}")
                return
            }

            val matched = !parsed.ussdCode.isNullOrBlank()
            db.updateSmsHistoryById(
                id = smsRowId,
                transId = parsed.transId,
                amountKes = parsed.amount,
                customerMsisdn = parsed.customerPhone,
                matchStatus = if (matched) "matched" else "unmatched",
                orderStatus = parsed.status,
                lastError = if (matched) null else "No matching offer for KSh ${parsed.amount}"
            )

            val isRunning = AutomationState.isRunning(appCtx)
            AutomationState.notifyUi(appCtx, isRunning)

            val svcIntent = Intent(appCtx, BingwaForegroundService::class.java).apply {
                if (isRunning) {
                    action = BingwaForegroundService.ACTION_PROCESS_ORDER
                    putExtra(BingwaForegroundService.EXTRA_TRANS_ID, parsed.transId)
                    putExtra(BingwaForegroundService.EXTRA_PHONE, parsed.customerPhone)
                    putExtra(BingwaForegroundService.EXTRA_AMOUNT, parsed.amount)
                    putExtra(BingwaForegroundService.EXTRA_SIM_SLOT, parsed.simSlot)
                    putExtra(BingwaForegroundService.EXTRA_USSD_CODE, parsed.ussdCode ?: "")
                } else {
                    action = BingwaForegroundService.ACTION_REFRESH_STATE
                    Log.i("MpesaSmsReceiver", "Automation PAUSED — queued ${parsed.transId} locally (${parsed.executionLine})")
                }
            }
            try {
                appCtx.startForegroundService(svcIntent)
            } catch (ex: Exception) {
                Log.w("MpesaSmsReceiver", "Deferred foreground start (${ex.message}); order remains queued in SQLite")
            }
        } finally {
            if (handoffWakeLock?.isHeld == true) {
                handoffWakeLock.release()
            }
            pendingResult.finish()
        }
    }

    companion object {
        private const val SMS_HANDOFF_WAKELOCK_MS = 5_000L
        // Matches both classic "ABCD123456 Confirmed." and compact "ULV9K80JCT Confirmed.on 31/12/26..."
        private val TRANS_ID_REGEX = Regex("""\b([A-Z0-9]{10})\s+Confirmed\.?(?=\s*on\b|\s|$)""", RegexOption.IGNORE_CASE)
        // Matches both "Ksh19.00" and jammed compact "PMKSH19.00" / "AMKSH100.00"
        private val AMOUNT_REGEX = Regex("""(?:PM|AM|[\s.,:])?KSH\.?\s*([0-9,]+(?:\.[0-9]{1,2})?)""", RegexOption.IGNORE_CASE)
        private val PHONE_REGEX = Regex("""((?:\+?254|0)[\s-]*[17](?:[\s-]*\d){8})""")
        // Format A (compact Till): "received from 254768196361 JOHN DOE on 31/12/26..."
        private val NAME_AFTER_PHONE_REGEX = Regex(
            """from\s+(?:\+?254|0)[\s-]*[17](?:[\s-]*\d){8}\s+([A-Za-z][A-Za-z\s.'-]{1,60}?)(?=\s+(?:on|New|Account|at)\b|\.|,|$)""",
            RegexOption.IGNORE_CASE
        )
        // Format B (classic M-Pesa): "received from JOHN DOE ..."
        private val NAME_BEFORE_PHONE_REGEX = Regex(
            """from\s+([A-Za-z][A-Za-z\s.'-]{1,60}?)\s+(?:\+?254|0)[\s-]*[17](?:[\s-]*\d){8}""",
            RegexOption.IGNORE_CASE
        )

        fun parseMpesaSms(
            body: String,
            preferredSimSlot: Int = BuildConfig.PREFERRED_SIM_SLOT,
            executionLine: String = "SIM ${preferredSimSlot.coerceIn(1, 2)} · ${BuildConfig.DIALING_MSISDN}",
            context: Context? = null
        ): LocalOrder? {
            val trimmed = body.trim()
            val transMatch = TRANS_ID_REGEX.find(trimmed) ?: return null
            val amountMatch = AMOUNT_REGEX.find(trimmed) ?: return null
            val phoneMatch = PHONE_REGEX.find(trimmed) ?: return null

            val transId = transMatch.groupValues[1].uppercase()
            val amount = amountMatch.groupValues[1].replace(",", "").toDoubleOrNull() ?: return null
            if (amount <= 0.0) return null
            val rawMsisdn = phoneMatch.groupValues[1]
            val localUssdPhone = BingwaOffersCatalog.normalizeKenyanPhoneStrict(rawMsisdn) ?: return null
            val phone = "254${localUssdPhone.substring(1)}"
            val name = (NAME_AFTER_PHONE_REGEX.find(trimmed)?.groupValues?.get(1)
                ?: NAME_BEFORE_PHONE_REGEX.find(trimmed)?.groupValues?.get(1))
                ?.replace(Regex("""\s+"""), " ")
                ?.trim()
                ?.takeIf { it.isNotBlank() }

            // Strictly match against D1-mirrored SQLite cached_offers (never hardcoded seeds)
            val matchedOffer = context?.let { BingwaOffersCatalog.matchByAmount(it, amount) }
            val expandedUssd = matchedOffer?.let { BingwaOffersCatalog.expandUssd(it.ussdTemplate, localUssdPhone) }
            val lockedSim = 1

            return LocalOrder(
                transId = transId,
                customerPhone = phone,
                customerName = name,
                amount = amount,
                offerName = matchedOffer?.name ?: "Unmatched KSh $amount",
                ussdCode = expandedUssd,
                simSlot = lockedSim,
                status = if (matchedOffer != null && expandedUssd != null) "queued" else "manual_review",
                channel = "ussd_single_shot",
                syncState = "pending_sync",
                executionLine = executionLine,
                bingwaPriceKes = matchedOffer?.agentPrice ?: amount,
                safaricomPriceKes = matchedOffer?.safaricomPrice ?: 0.0
            )
        }

        fun normalizeKenyanPhone(raw: String): String? {
            val local = BingwaOffersCatalog.normalizeKenyanPhoneStrict(raw) ?: return null
            return "254${local.substring(1)}"
        }
    }
}
