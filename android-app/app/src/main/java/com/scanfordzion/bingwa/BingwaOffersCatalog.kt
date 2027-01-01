package com.scanfordzion.bingwa

import android.content.Context
import java.util.Calendar
import java.util.TimeZone

data class CatalogOffer(
    val id: Int,
    val code: String,
    val name: String,
    val category: String,
    val agentPrice: Double,
    val safaricomPrice: Double,
    val ussdTemplate: String,
    val timeWindow: String,
    val sim: Int,
    val validity: String,
    val active: Boolean = true,
    val retryLimit: Int = 2
) {
    // Compatibility aliases
    val bingwaPriceKes: Double get() = agentPrice
    val safaricomPriceKes: Double get() = safaricomPrice
    val simSlot: Int get() = sim
}

/**
 * D1-backed offers accessor & strict 3-rule `BF` phone normalizer.
 * Zero hardcoded seed offers exist here: Cloudflare D1 (`scanfordzion_db`) is the single source
 * of truth, mirrored into local SQLite `cached_offers` without dropping or overwriting D1 rows.
 */
object BingwaOffersCatalog {

    private val RULE_2547 = Regex("""^2547\d{8}$""")
    private val RULE_2541 = Regex("""^2541\d{8}$""")
    private val RULE_LOCAL_07_01 = Regex("""^0[71]\d{8}$""")

    fun currentEatWindow(): String {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("Africa/Nairobi"))
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        return if (hour in 19..22) "7pm-11pm" else "12am-7pm"
    }

    fun getAll(context: Context): List<CatalogOffer> =
        OrderDatabaseHelper(context.applicationContext).getCachedOffers()

    fun matchByAmount(context: Context, amountKes: Double): CatalogOffer? {
        val win = currentEatWindow()
        val activeOffers = getAll(context).filter { it.active }
        val primaryMatches = activeOffers.filter { kotlin.math.abs(it.agentPrice - amountKes) < 0.01 }
        val primary = primaryMatches.firstOrNull { it.timeWindow == win }
            ?: primaryMatches.firstOrNull { it.timeWindow == "all_day" }
            ?: primaryMatches.firstOrNull()
        if (primary != null) return primary
        val secondaryMatches = activeOffers.filter {
            it.safaricomPrice > 0.0 && kotlin.math.abs(it.safaricomPrice - amountKes) < 0.01
        }
        return secondaryMatches.firstOrNull { it.timeWindow == win }
            ?: secondaryMatches.firstOrNull { it.timeWindow == "all_day" }
            ?: secondaryMatches.firstOrNull()
    }

    fun findById(context: Context, id: Int): CatalogOffer? =
        getAll(context).firstOrNull { it.id == id }

    /**
     * Strict 3-rule Kenyan MSISDN normalizer for `BF` replacement right before dialing:
     * 1. `2547XXXXXXXX` -> `07XXXXXXXX`
     * 2. `2541XXXXXXXX` -> `01XXXXXXXX`
     * 3. `07XXXXXXXX` or `01XXXXXXXX` -> keep as is
     * Anything else returns null (never falls back to dummy numbers).
     */
    fun normalizeKenyanPhoneStrict(msisdn: String): String? {
        val cleaned = msisdn.replace(Regex("""[\s\-+()]"""), "")
        return when {
            RULE_2547.matches(cleaned) -> "07${cleaned.substring(4)}"
            RULE_2541.matches(cleaned) -> "01${cleaned.substring(4)}"
            RULE_LOCAL_07_01.matches(cleaned) -> cleaned
            else -> null
        }
    }

    /** Keeps `BF` verbatim in stored templates and normalizes legacy `{PHONE}` alias only. */
    fun keepTemplateVerbatim(template: String): String =
        template.trim().replace("{PHONE}", "BF")

    /**
     * Expands `BF` right before dialing using strictly the 3 MSISDN rules.
     * Returns null if template is blank or MSISDN does not match any of the 3 allowed rules.
     */
    fun expandUssd(template: String, msisdn: String): String? {
        val rawTpl = keepTemplateVerbatim(template)
        if (rawTpl.isBlank()) return null
        val local = normalizeKenyanPhoneStrict(msisdn) ?: return null
        val expanded = rawTpl.replace(Regex("""\bBF\b"""), local)
        return if (Regex("""\bBF\b""").containsMatchIn(expanded)) null else expanded
    }

    fun normalizeUssdForDial(ussd: String, msisdn: String): String? {
        val trimmed = ussd.trim()
        if (trimmed.isBlank()) return null
        return if (trimmed.contains("BF") || trimmed.contains("{PHONE}")) {
            expandUssd(trimmed, msisdn)
        } else {
            val localCheck = normalizeKenyanPhoneStrict(msisdn)
            if (trimmed.matches(Regex("""^[*0-9#]+$"""))) {
                if (localCheck != null) {
                    trimmed.replace("254${localCheck.substring(1)}", localCheck)
                } else {
                    trimmed
                }
            } else null
        }
    }
}
