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
        var handoffWakeLock: PowerManager.WakeLock? = null
        try {
            if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
            val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
            val sender = messages.firstOrNull()?.displayOriginatingAddress?.uppercase().orEmpty()
            val body = messages.joinToString(separator = "") { it.displayMessageBody ?: "" }
            val isMpesaSender = sender.contains("MPESA")
            val hasReceiptPattern = TRANS_ID_REGEX.containsMatchIn(body.trim())
            if (!isMpesaSender && !hasReceiptPattern) return

            val appCtx = context.applicationContext
            val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            handoffWakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ScanfordZion::SmsHandoffWakeLock")?.apply {
                setReferenceCounted(false)
            }
            handoffWakeLock?.acquire(SMS_HANDOFF_WAKELOCK_MS)
            AutomationState.recordSmsHeartbeat(appCtx)

            // Separate path: Safaricom airtime balance SMS updates the balance snapshot only (never creates an order).
            if (AirtimeBalanceParser.isBalanceSms(sender, body)) {
                val parsedDisplay = AirtimeBalanceParser.parseDisplayString(body)
                if (parsedDisplay != null) {
                    AutomationState.recordAirtimeBalance(appCtx, parsedDisplay)
                    Log.i("MpesaSmsReceiver", "Updated airtime balance from SMS: $parsedDisplay")
                }
                return
            }

            val db = OrderDatabaseHelper(appCtx)
            val preferredSim = AutomationState.getPreferredSimSlot(appCtx)
            val executionLine = AutomationState.formatExecutionLine(appCtx, preferredSim)
            val parsed = parseMpesaSms(body, preferredSim, executionLine, db) ?: return

            val rowId = db.insertIfNew(parsed)
            if (rowId == -1L) {
                Log.i("MpesaSmsReceiver", "Duplicate TransID skipped (Path A/B dedupe) [${parsed.executionLine}]: ${parsed.transId}")
                return
            }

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
            } catch (ex: Throwable) {
                Log.w("MpesaSmsReceiver", "Deferred foreground start (${ex.message}); order remains queued in SQLite")
            }
        } catch (t: Throwable) {
            Log.w("MpesaSmsReceiver", "SMS receive handled safely: ${t.message}")
        } finally {
            try {
                if (handoffWakeLock?.isHeld == true) {
                    handoffWakeLock.release()
                }
            } catch (_: Throwable) {}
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
        // Format B (classic M-Pesa): "received from JOHN DOE 0712345678..."
        private val NAME_BEFORE_PHONE_REGEX = Regex(
            """from\s+([A-Za-z][A-Za-z\s.'-]{1,60}?)\s+(?:\+?254|0)[\s-]*[17](?:[\s-]*\d){8}""",
            RegexOption.IGNORE_CASE
        )

        fun parseMpesaSms(
            body: String,
            preferredSimSlot: Int = BuildConfig.PREFERRED_SIM_SLOT,
            executionLine: String = "SIM ${preferredSimSlot.coerceIn(1, 2)} · ${BuildConfig.DIALING_MSISDN}",
            db: OrderDatabaseHelper? = null
        ): LocalOrder? {
            val trimmed = body.trim()
            val transMatch = TRANS_ID_REGEX.find(trimmed) ?: return null
            val amountMatch = AMOUNT_REGEX.find(trimmed) ?: return null
            val phoneMatch = PHONE_REGEX.find(trimmed) ?: return null

            val transId = transMatch.groupValues[1].uppercase()
            val amount = amountMatch.groupValues[1].replace(",", "").toDoubleOrNull() ?: return null
            if (amount <= 0.0) return null
            val rawMsisdn = phoneMatch.groupValues[1]
            val phone = normalizeKenyanPhone(rawMsisdn) ?: return null
            val localUssdPhone = BingwaOffersCatalog.normalizeKenyanPhone(rawMsisdn)
            val name = (NAME_AFTER_PHONE_REGEX.find(trimmed)?.groupValues?.get(1)
                ?: NAME_BEFORE_PHONE_REGEX.find(trimmed)?.groupValues?.get(1))
                ?.replace(Regex("""\s+"""), " ")
                ?.trim()
                ?.takeIf { it.isNotBlank() }

            // Dual-price matching: prefer D1-synced cached_offers over static offline catalog.
            val matchedOffer = db?.findCachedOfferByAmount(amount) ?: BingwaOffersCatalog.matchByAmount(amount)
            val expandedUssd = matchedOffer?.let { BingwaOffersCatalog.expandUssd(it.ussdTemplate, localUssdPhone) }
            val lockedSim = preferredSimSlot.coerceIn(1, 2)

            return LocalOrder(
                transId = transId,
                customerPhone = phone,
                customerName = name,
                amount = amount,
                offerName = matchedOffer?.name ?: "Unmatched KSh $amount",
                ussdCode = expandedUssd,
                simSlot = lockedSim,
                status = if (matchedOffer != null) "queued" else "manual_review",
                channel = "ussd_single_shot",
                syncState = "pending_sync",
                executionLine = executionLine,
                bingwaPriceKes = matchedOffer?.bingwaPriceKes ?: amount,
                safaricomPriceKes = matchedOffer?.safaricomPriceKes ?: 0.0
            )
        }

        fun normalizeKenyanPhone(raw: String): String? {
            var digits = raw.replace(Regex("""\D"""), "")
            digits = when {
                digits.startsWith("0") -> digits.substring(1)
                digits.startsWith("254") -> digits.substring(3)
                else -> digits
            }
            if (!Regex("""^[17]\d{8}$""").matches(digits)) return null
            return "254$digits"
        }

        fun toLocalKenyanPhone(raw: String): String? {
            val intl = normalizeKenyanPhone(raw) ?: return null
            return "0${intl.substring(3)}"
        }
    }
}
