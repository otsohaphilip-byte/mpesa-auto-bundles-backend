package com.scanfordzion.bingwa

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.util.Log

/**
 * Parses offline Safaricom M-Pesa confirmation SMS messages (MPESA sender), including compact
 * formats like "ULV9K80JCT Confirmed.Ksh19.00 received from ...", deduplicates by TransID in
 * local SQLite (dedup_transids + local_orders), and forwards new orders to BingwaForegroundService.
 */
class MpesaSmsReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        val sender = messages.firstOrNull()?.displayOriginatingAddress?.uppercase() ?: ""
        if (!sender.contains("MPESA")) return

        val body = messages.joinToString(separator = "") { it.displayMessageBody ?: "" }
        val parsed = parseMpesaSms(body) ?: return

        val db = OrderDatabaseHelper(context.applicationContext)
        val rowId = db.insertIfNew(parsed)
        if (rowId == -1L) {
            Log.i("MpesaSmsReceiver", "Duplicate TransID blocked (C2B/SMS dedup): ${parsed.transId}")
            return
        }

        val svcIntent = Intent(context.applicationContext, BingwaForegroundService::class.java).apply {
            action = BingwaForegroundService.ACTION_PROCESS_ORDER
            putExtra(BingwaForegroundService.EXTRA_TRANS_ID, parsed.transId)
            putExtra(BingwaForegroundService.EXTRA_PHONE, parsed.customerPhone)
            putExtra(BingwaForegroundService.EXTRA_AMOUNT, parsed.amount)
        }
        context.startForegroundService(svcIntent)
    }

    companion object {
        // Supports both "ULV9K80JCT Confirmed. Ksh 19.00" and compact "ULV9K80JCT Confirmed.Ksh19.00"
        private val TRANS_ID_REGEX = Regex("""^\s*([A-Z0-9]{10})\s+Confirmed\.""", RegexOption.IGNORE_CASE)
        private val AMOUNT_REGEX = Regex("""Ksh\.?\s*([0-9,]+(?:\.[0-9]{1,2})?)""", RegexOption.IGNORE_CASE)
        private val PHONE_REGEX = Regex("""((?:\+?254|0)[17]\d{8})""")
        private val NAME_BEFORE_PHONE_REGEX = Regex("""from\s+([A-Z][A-Z\s'.-]{1,60}?)\s+(?:0|\+?254)[17]\d{8}""", RegexOption.IGNORE_CASE)
        private val NAME_AFTER_PHONE_REGEX = Regex("""(?:0|\+?254)[17]\d{8}\s+([A-Z][A-Z\s'.-]{1,60}?)\s+(?:on|New\s+M-?PESA)""", RegexOption.IGNORE_CASE)

        fun parseMpesaSms(body: String): LocalOrder? {
            val cleaned = body.trim()
            val transMatch = TRANS_ID_REGEX.find(cleaned) ?: return null
            val amountMatch = AMOUNT_REGEX.find(cleaned) ?: return null
            val phoneMatch = PHONE_REGEX.find(cleaned) ?: return null

            val transId = transMatch.groupValues[1].uppercase()
            val amount = amountMatch.groupValues[1].replace(",", "").toDoubleOrNull() ?: return null
            if (amount <= 0.0) return null
            val phone = normalizeKenyanPhone(phoneMatch.groupValues[1]) ?: return null
            val name = (NAME_BEFORE_PHONE_REGEX.find(cleaned)?.groupValues?.get(1)
                ?: NAME_AFTER_PHONE_REGEX.find(cleaned)?.groupValues?.get(1))
                ?.trim()

            return LocalOrder(
                transId = transId,
                customerPhone = phone,
                customerName = name,
                amount = amount,
                offerName = "Amount KSh $amount",
                ussdCode = null,
                simSlot = 1,
                status = "queued",
                channel = "ussd_single_shot",
                syncState = "pending_sync"
            )
        }

        /** Canonical server storage format: 2547XXXXXXXX or 2541XXXXXXXX */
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

        /** USSD dialing format: 2547->07 and 2541->01 */
        fun formatLocalKenyanPhone(raw: String): String {
            val digits = raw.replace(Regex("""\D"""), "")
            return when {
                digits.startsWith("2547") && digits.length == 12 -> "0${digits.substring(3)}"
                digits.startsWith("2541") && digits.length == 12 -> "0${digits.substring(3)}"
                digits.startsWith("254") && digits.length == 12 -> "0${digits.substring(3)}"
                else -> digits
            }
        }
    }
}
