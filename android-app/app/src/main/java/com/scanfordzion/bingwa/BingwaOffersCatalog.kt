package com.scanfordzion.bingwa

import java.util.Calendar
import java.util.TimeZone

data class CatalogOffer(
    val id: Int,
    val code: String,
    val name: String,
    val category: String,
    val bingwaPriceKes: Double,
    val safaricomPriceKes: Double,
    val ussdTemplate: String,
    val timeWindow: String,
    val simSlot: Int,
    val validity: String
)

/**
 * Exact 31 Bingwa Sokoni offers for offline fallback ONLY when D1 cached_offers is empty.
 * Runtime matching always prefers D1-synced offers stored in OrderDatabaseHelper.cached_offers.
 * Matches src/offers-data.js and migrations/0009_clean_slate_and_exact_offers.sql verbatim.
 */
object BingwaOffersCatalog {

    val ALL: List<CatalogOffer> = listOf(
        // DATA (13, default sim_slot: 1 / sub-1)
        CatalogOffer(1, "DATA_1_5GB_3HRS", "1.5GB_3hrs", "data", 52.0, 50.0, "*180*5*2*BF*7*1#", "all_day", 1, "3 Hours"),
        CatalogOffer(2, "DATA_8GB_400MINS_30D", "8GB + 400 mins 30 days", "data", 1004.0, 1000.0, "*180*5*2*BF*0*6*1#", "all_day", 1, "30 Days"),
        CatalogOffer(3, "DATA_7GB_30D", "7GB 30 days", "data", 509.0, 500.0, "*180*5*2*BF*0*3*1#", "all_day", 1, "30 Days"),
        CatalogOffer(4, "DATA_750MBS_50SMS_24H", "750MBs_50SMS - 24Hrs", "data", 50.0, 50.0, "*180*5*2*BF*3*1#", "all_day", 1, "24 Hours"),
        CatalogOffer(5, "DATA_400MB_7D", "400MB - 7Days", "data", 49.0, 50.0, "*180*5*2*BF*4*1#", "all_day", 1, "7 Days"),
        CatalogOffer(6, "DATA_250MB_24H", "250MB - 24Hrs", "data", 20.0, 20.0, "*180*5*2*BF*2*1#", "all_day", 1, "24 Hours"),
        CatalogOffer(7, "DATA_21GB_3D", "21 GB 3days", "data", 1005.0, 1000.0, "*180*5*2*BF*0*5*1#", "all_day", 1, "3 Days"),
        CatalogOffer(8, "DATA_2_5GB_30D", "2.5 GB 30days", "data", 254.0, 255.0, "*180*5*2*BF*0*1*1#", "all_day", 1, "30 Days"),
        CatalogOffer(9, "DATA_1GB_MIDNIGHT", "1GB - Till Midnight", "data", 55.0, 55.0, "*180*5*2*BF*6*1#", "all_day", 1, "Midnight"),
        CatalogOffer(10, "DATA_1GB_1HR", "1GB - 1Hr", "data", 19.0, 20.0, "*180*5*2*BF*1*1#", "all_day", 1, "1 Hour"),
        CatalogOffer(11, "DATA_1GB_1HR_TUNUKIWA", "1GB - 1Hr Tunukiwa", "data", 21.0, 20.0, "*544*12*1*BF*1#", "all_day", 1, "1 Hour"),
        CatalogOffer(12, "DATA_2GB_24HR_TUNUKIWA", "2GB - 24Hr Tunukiwa", "data", 104.0, 100.0, "*544*12*0*BF*1*1#", "all_day", 1, "24 Hours"),
        CatalogOffer(13, "DATA_1_5GB_24HRS", "1.5GB - 24Hrs", "data", 99.0, 99.0, "*180*5*2*BF*5*1#", "all_day", 1, "24 Hours"),

        // SMS (8, default sim_slot: 1 / sub-1)
        CatalogOffer(14, "SMS_UNLIMITED_DAILY", "Unlimited SMS daily", "sms", 25.0, 20.0, "*188*8*1*3*BF*1*2#", "all_day", 1, "24 Hours"),
        CatalogOffer(15, "SMS_UNLIMITED_7D", "Unlimited SMS 7days", "sms", 54.0, 50.0, "*188*8*2*3*BF*1*2#", "all_day", 1, "7 Days"),
        CatalogOffer(16, "SMS_3500_1MONTH", "3500 SMS 1 MONTH", "sms", 205.0, 200.0, "*188*8*3*2*BF*1*2#", "all_day", 1, "30 Days"),
        CatalogOffer(17, "SMS_200_24HRS", "200SMS - 24Hrs", "sms", 10.0, 10.0, "*188*8*1*2*BF*1*2#", "all_day", 1, "24 Hours"),
        CatalogOffer(18, "SMS_1500_1MONTH", "1500SMS - 1Month", "sms", 101.0, 100.0, "*188*8*3*1*BF*1*2#", "all_day", 1, "30 Days"),
        CatalogOffer(19, "SMS_1000_7DAYS", "1000SMS - 7Days", "sms", 30.0, 30.0, "*188*8*2*2*BF*1*2#", "all_day", 1, "7 Days"),
        CatalogOffer(20, "SMS_100_7DAYS", "100 SMS 7days", "sms", 24.0, 20.0, "*188*8*2*1*BF*1*2#", "all_day", 1, "7 Days"),
        CatalogOffer(21, "SMS_20_24HRS", "20SMS - 24Hrs", "sms", 5.0, 5.0, "*188*8*1*1*BF*1*2#", "all_day", 1, "24 Hours"),

        // MINUTES (10, default sim_slot: 1 / sub-1)
        CatalogOffer(22, "MIN_50_MIDNYUT", "50mins_Midnyut", "minutes", 52.0, 50.0, "*444*7*9*9*BF*6*2*1#", "all_day", 1, "Midnight"),
        CatalogOffer(23, "MIN_45_3HRS", "45mins_3hrs", "minutes", 23.0, 20.0, "*444*#*3*1*BF*1*2*1#", "all_day", 1, "3 Hours"),
        CatalogOffer(24, "MIN_9000_30D", "9000 mins 30 days", "minutes", 1010.0, 1000.0, "*444*5*9*8*7*3*BF*2*1#", "all_day", 1, "30 Days"),
        CatalogOffer(25, "MIN_500_2HRS_SMS", "500 mins - 2hrs ( mins + SMS)", "minutes", 33.0, 30.0, "*444*5*2*3*BF*2*1#", "all_day", 1, "2 Hours"),
        CatalogOffer(26, "MIN_350_2HRS_SMS", "350mins - 2 hrs (mins + SMS)", "minutes", 22.0, 20.0, "*444*5*1*3*BF*2*1#", "all_day", 1, "2 Hours"),
        CatalogOffer(27, "MIN_3500_7D", "3500 mins 7days", "minutes", 505.0, 500.0, "*444*5*9*8*6*3*BF*2*1#", "all_day", 1, "7 Days"),
        CatalogOffer(28, "MIN_350_MIDNYUT", "350 mins Midnyut", "minutes", 53.0, 50.0, "*444*5*3*3*BF*2*1#", "all_day", 1, "Midnight"),
        CatalogOffer(29, "MIN_20000_30D", "20000 min 30days", "minutes", 2020.0, 2000.0, "*444*5*1*98*8*3*BF*2*1#", "all_day", 1, "30 Days"),
        CatalogOffer(30, "MIN_1000_MIDNYUT", "1000 mins Midnyut", "minutes", 105.0, 100.0, "*444*5*4*3*BF*2*1#", "all_day", 1, "Midnight"),
        CatalogOffer(31, "MIN_1500_7D", "1500 mins 7days", "minutes", 255.0, 250.0, "*444*5*5*3*BF*2*1#", "all_day", 1, "7 Days")
    )

    fun currentEatWindow(): String {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("Africa/Nairobi"))
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        return if (hour in 19..22) "7pm-11pm" else "12am-7pm"
    }

    fun matchByAmount(amountKes: Double): CatalogOffer? {
        val win = currentEatWindow()
        val matches = ALL.filter { kotlin.math.abs(it.bingwaPriceKes - amountKes) < 0.01 }
        return matches.firstOrNull { it.timeWindow == win }
            ?: matches.firstOrNull { it.timeWindow == "all_day" }
            ?: matches.firstOrNull()
    }

    fun findById(id: Int): CatalogOffer? = ALL.firstOrNull { it.id == id }

    /**
     * Normalizes Kenyan mobile numbers to local USSD format (07XXXXXXXX / 01XXXXXXXX):
     * - Strips spaces, dashes, leading "+", and all non-digits.
     * - Converts 2547XXXXXXXX -> 07XXXXXXXX and 2541XXXXXXXX -> 01XXXXXXXX.
     * - Prepends "0" to bare 9-digit numbers starting with 7 or 1.
     */
    fun normalizeKenyanPhone(msisdn: String): String {
        val digits = msisdn.replace(Regex("""\D"""), "")
        return when {
            digits.startsWith("2547") && digits.length == 12 -> "07${digits.substring(4)}"
            digits.startsWith("2541") && digits.length == 12 -> "01${digits.substring(4)}"
            digits.startsWith("254") && digits.length == 12 -> "0${digits.substring(3)}"
            (digits.startsWith("7") || digits.startsWith("1")) && digits.length == 9 -> "0$digits"
            else -> digits
        }
    }

    /**
     * Preserves `ussd_template` verbatim (including every `*`, `#`, `BF`, and `.`).
     * Never substitutes the customer MSISDN into `BF` — pass customer MSISDN separately
     * to prompt/flow steps only when required.
     */
    fun expandUssd(template: String, @Suppress("UNUSED_PARAMETER") msisdn: String = ""): String {
        return template.trim().replace("{PHONE}", "BF")
    }

    /** Preserves exact USSD template characters (`*`, `#`, `BF`, `.`) for dialing without rewriting `BF`. */
    fun normalizeUssdForDial(ussd: String, @Suppress("UNUSED_PARAMETER") msisdn: String = ""): String {
        return ussd.trim().replace("{PHONE}", "BF")
    }
}
