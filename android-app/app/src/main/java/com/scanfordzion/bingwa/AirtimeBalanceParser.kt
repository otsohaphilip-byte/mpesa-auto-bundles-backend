package com.scanfordzion.bingwa

import java.util.Locale

/**
 * Shared hardened parser for Safaricom KE airtime/balance USSD (*144#) and SMS responses.
 * Handles commas, decimals, KSh/KES/Ksh./- variations, and multi-line replies without picking
 * Okoa, M-Pesa, or expiry numbers as the airtime balance.
 */
object AirtimeBalanceParser {

    // Ordered from highest specificity (explicit airtime balance) to generic currency fallback.
    private val LABELED_AIRTIME_PATTERNS = listOf(
        // e.g. "Airtime Bal: 1,234.50 KSH", "Your airtime balance is Ksh. 45.00", "Airtime: KES 250"
        Regex(
            """airtime(?:\s+(?:bal(?:ance)?|credit))?\s*(?:is|[:=\-])?\s*(?:ksh\.?|kes\.?)?\s*([0-9][0-9,]*(?:\.[0-9]{1,2})?)\s*(?:ksh\.?|kes\.?|/-)?""",
            RegexOption.IGNORE_CASE
        ),
        // e.g. "Main Balance: KES 500.00", "Prepaid Bal: Ksh 120.50"
        Regex(
            """(?:main|prepaid|account)\s+bal(?:ance)?\s*(?:is|[:=\-])?\s*(?:ksh\.?|kes\.?)?\s*([0-9][0-9,]*(?:\.[0-9]{1,2})?)""",
            RegexOption.IGNORE_CASE
        ),
        // e.g. "Balance is KSh 1,250.75", "Bal: 250.00 KSh", "Bal:250"
        Regex(
            """\bbal(?:ance)?\s*(?:is|[:=\-])?\s*(?:ksh\.?|kes\.?)?\s*([0-9][0-9,]*(?:\.[0-9]{1,2})?)""",
            RegexOption.IGNORE_CASE
        )
    )

    private val GENERIC_CURRENCY_PATTERNS = listOf(
        Regex("""(?:ksh\.?|kes\.?)\s*([0-9][0-9,]*(?:\.[0-9]{1,2})?)""", RegexOption.IGNORE_CASE),
        Regex("""([0-9][0-9,]*(?:\.[0-9]{1,2})?)\s*(?:ksh\.?|kes\.?|/-)""", RegexOption.IGNORE_CASE)
    )

    private val IGNORE_LINE_REGEX = Regex("""\b(okoa|m-?pesa|bonga|bundle|data|minutes|sms|expiry|valid|expires|loan|debt)\b""", RegexOption.IGNORE_CASE)
    private val MENTION_AIRTIME_REGEX = Regex("""\b(airtime|main\s+bal|prepaid\s+bal|balance)\b""", RegexOption.IGNORE_CASE)
    private val DATE_OR_TIME_STRIP_REGEX = Regex("""\b\d{1,2}[/-]\d{1,2}(?:[/-]\d{2,4})?\b|\b\d{1,2}:\d{2}(?:\s*[AP]M)?\b""", RegexOption.IGNORE_CASE)

    /** Returns normalized numeric value (e.g. 1234.5) or null if no valid balance found. */
    fun parseAmount(rawResponse: String?): Double? {
        if (rawResponse.isNullOrBlank()) return null
        val lines = rawResponse
            .replace("\r", "\n")
            .split('\n')
            .map { DATE_OR_TIME_STRIP_REGEX.replace(it, " ").replace(Regex("""\s+"""), " ").trim() }
            .filter { it.isNotBlank() }

        // Pass 1: Prefer lines that explicitly mention airtime/balance (skipping Okoa/M-Pesa/bundle lines unless they say "airtime").
        for (line in lines) {
            if (!MENTION_AIRTIME_REGEX.containsMatchIn(line)) continue
            if (IGNORE_LINE_REGEX.containsMatchIn(line) && !Regex("""\bairtime\b""", RegexOption.IGNORE_CASE).containsMatchIn(line)) continue
            for (re in LABELED_AIRTIME_PATTERNS) {
                val m = re.find(line) ?: continue
                val num = sanitizeNumber(m.groupValues[1])
                if (num != null) return num
            }
        }

        // Pass 2: Try labeled patterns on flattened safe text (handles wrapped multi-line replies).
        val safeFlat = lines
            .filter { !(IGNORE_LINE_REGEX.containsMatchIn(it) && !Regex("""\bairtime\b""", RegexOption.IGNORE_CASE).containsMatchIn(it)) }
            .joinToString(" ")
        for (re in LABELED_AIRTIME_PATTERNS) {
            val m = re.find(safeFlat) ?: continue
            val num = sanitizeNumber(m.groupValues[1])
            if (num != null) return num
        }

        // Pass 3: Currency fallback ONLY on non-Okoa/non-M-Pesa/non-bundle lines (unless line explicitly says "airtime").
        for (line in lines) {
            if (IGNORE_LINE_REGEX.containsMatchIn(line) && !Regex("""\bairtime\b""", RegexOption.IGNORE_CASE).containsMatchIn(line)) continue
            for (re in GENERIC_CURRENCY_PATTERNS) {
                val m = re.find(line) ?: continue
                val num = sanitizeNumber(m.groupValues[1])
                if (num != null) return num
            }
        }

        return null
    }

    /** Returns plain numeric string with 2 decimals (e.g. "1234.50") for JS/Worker sync. */
    fun parseNumericString(rawResponse: String?): String? {
        val amount = parseAmount(rawResponse) ?: return null
        return String.format(Locale.US, "%.2f", amount)
    }

    /** Returns display string (e.g. "KSh 1,234.50") for native status snapshots. */
    fun parseDisplayString(rawResponse: String?): String? {
        val amount = parseAmount(rawResponse) ?: return null
        return String.format(Locale.US, "KSh %,.2f", amount)
    }

    /** Returns true when an SMS clearly represents a Safaricom airtime/credit balance notification (not an M-Pesa receipt). */
    fun isBalanceSms(sender: String, body: String): Boolean {
        val upperSender = sender.uppercase(Locale.US)
        if (upperSender.contains("MPESA") || Regex("""\b[A-Z0-9]{10}\s+Confirmed\.?""", RegexOption.IGNORE_CASE).containsMatchIn(body)) {
            return false
        }
        val mentionsBalance = Regex("""\b(airtime\s+(?:bal(?:ance)?|credit)|main\s+bal(?:ance)?|prepaid\s+bal(?:ance)?|your\s+balance\s+is)\b""", RegexOption.IGNORE_CASE)
            .containsMatchIn(body)
        return mentionsBalance && parseAmount(body) != null
    }

    private fun sanitizeNumber(token: String): Double? {
        val clean = token.replace(",", "").trim()
        val value = clean.toDoubleOrNull() ?: return null
        if (!value.isFinite() || value < 0.0 || value > 10_000_000.0) return null
        return value
    }
}
