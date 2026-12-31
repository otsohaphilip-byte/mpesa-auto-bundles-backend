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
 * Canonical 31 Bingwa Sokoni offers for offline dual-price matching (bingwa_price_kes customer
 * payment vs safaricom_price_kes airtime deduction) and the native Test USSD runner.
 * Matches src/offers-data.js without mutating saved templates.
 */
object BingwaOffersCatalog {

    val ALL: List<CatalogOffer> = listOf(
        // DATA (10)
        CatalogOffer(1, "BF_DATA_1GB_1H", "1GB 1 Hour Express", "data", 19.0, 15.0, "*180*1*1*BF#", "12am-7pm", 1, "1 Hour"),
        CatalogOffer(2, "BF_DATA_250MB_24H", "250MB 24 Hours", "data", 20.0, 16.0, "*180*1*2*BF#", "all_day", 1, "24 Hours"),
        CatalogOffer(3, "BF_DATA_1GB_24H", "1GB 24 Hours", "data", 99.0, 82.0, "*180*1*3*BF#", "all_day", 1, "24 Hours"),
        CatalogOffer(4, "BF_DATA_1_5GB_3H", "1.5GB 3 Hours", "data", 49.0, 39.0, "*180*1*4*BF#", "12am-7pm", 1, "3 Hours"),
        CatalogOffer(5, "BF_DATA_1_25GB_MID", "1.25GB Till Midnight", "data", 55.0, 44.0, "*180*1*5*BF#", "12am-7pm", 1, "Midnight"),
        CatalogOffer(6, "BF_DATA_2GB_24H", "2GB 24 Hours", "data", 110.0, 92.0, "*180*1*6*BF#", "all_day", 1, "24 Hours"),
        CatalogOffer(7, "BF_DATA_2_5GB_7D", "2.5GB 7 Days", "data", 300.0, 255.0, "*180*1*7*BF#", "all_day", 1, "7 Days"),
        CatalogOffer(8, "BF_DATA_6GB_7D", "6GB 7 Days", "data", 700.0, 595.0, "*180*1*8*BF#", "all_day", 1, "7 Days"),
        CatalogOffer(9, "BF_DATA_1GB_NIGHT", "1GB Night Surge", "data", 29.0, 22.0, "*180*1*9*BF#", "7pm-11pm", 1, "7pm-11pm"),
        CatalogOffer(10, "BF_DATA_3GB_EVE", "3GB Evening Bundle", "data", 79.0, 64.0, "*180*1*10*BF#", "7pm-11pm", 1, "7pm-11pm"),

        // TUNUKIWA (8)
        CatalogOffer(11, "BF_TUN_1GB_DAY", "Tunukiwa 1GB Daily", "tunukiwa", 50.0, 40.0, "*180*2*1*BF#", "12am-7pm", 1, "24 Hours"),
        CatalogOffer(12, "BF_TUN_2GB_DAY", "Tunukiwa 2GB Daily", "tunukiwa", 95.0, 78.0, "*180*2*2*BF#", "12am-7pm", 1, "24 Hours"),
        CatalogOffer(13, "BF_TUN_500MB_SMS", "Tunukiwa 500MB + 25 SMS", "tunukiwa", 35.0, 28.0, "*180*2*3*BF#", "all_day", 1, "24 Hours"),
        CatalogOffer(14, "BF_TUN_1_5GB_MIN", "Tunukiwa 1.5GB + 50 Min", "tunukiwa", 150.0, 124.0, "*180*2*4*BF#", "all_day", 1, "48 Hours"),
        CatalogOffer(15, "BF_TUN_3_5GB_WK", "Tunukiwa 3.5GB Weekly", "tunukiwa", 250.0, 210.0, "*180*2*5*BF#", "all_day", 1, "7 Days"),
        CatalogOffer(16, "BF_TUN_2GB_NIGHT", "Tunukiwa Night 2GB", "tunukiwa", 45.0, 35.0, "*180*2*6*BF#", "7pm-11pm", 1, "7pm-11pm"),
        CatalogOffer(17, "BF_TUN_5GB_WKND", "Tunukiwa Weekend 5GB", "tunukiwa", 199.0, 165.0, "*180*2*7*BF#", "7pm-11pm", 1, "72 Hours"),
        CatalogOffer(18, "BF_TUN_10GB_MO", "Tunukiwa Monthly 10GB", "tunukiwa", 999.0, 860.0, "*180*2*8*BF#", "all_day", 1, "30 Days"),

        // SMS (6)
        CatalogOffer(19, "BF_SMS_20_DAY", "20 SMS Daily", "sms", 5.0, 4.0, "*180*3*1*BF#", "all_day", 1, "24 Hours"),
        CatalogOffer(20, "BF_SMS_200_DAY", "200 SMS Daily", "sms", 10.0, 8.0, "*180*3*2*BF#", "all_day", 1, "24 Hours"),
        CatalogOffer(21, "BF_SMS_100_WK", "100 SMS Weekly", "sms", 21.0, 17.0, "*180*3*3*BF#", "all_day", 1, "7 Days"),
        CatalogOffer(22, "BF_SMS_1000_WK", "1000 SMS Weekly", "sms", 30.0, 24.0, "*180*3*4*BF#", "all_day", 1, "7 Days"),
        CatalogOffer(23, "BF_SMS_1500_MO", "1500 SMS Monthly", "sms", 100.0, 82.0, "*180*3*5*BF#", "all_day", 1, "30 Days"),
        CatalogOffer(24, "BF_SMS_3500_MO", "3500 SMS Monthly", "sms", 200.0, 165.0, "*180*3*6*BF#", "all_day", 1, "30 Days"),

        // MINUTES (7)
        CatalogOffer(25, "BF_MIN_45_3H", "45 Min 3 Hours", "minutes", 22.0, 18.0, "*180*4*1*BF#", "12am-7pm", 1, "3 Hours"),
        CatalogOffer(26, "BF_MIN_50_MID", "50 Min Till Midnight", "minutes", 51.0, 41.0, "*180*4*2*BF#", "12am-7pm", 1, "Midnight"),
        CatalogOffer(27, "BF_MIN_150_DAY", "150 Min Daily", "minutes", 102.0, 85.0, "*180*4*3*BF#", "all_day", 1, "24 Hours"),
        CatalogOffer(28, "BF_MIN_300_WK", "300 Min Weekly", "minutes", 252.0, 212.0, "*180*4*4*BF#", "all_day", 1, "7 Days"),
        CatalogOffer(29, "BF_MIN_800_MO", "800 Min Monthly", "minutes", 500.0, 425.0, "*180*4*5*BF#", "all_day", 1, "30 Days"),
        CatalogOffer(30, "BF_MIN_100_EVE", "100 Min Evening Talk", "minutes", 60.0, 48.0, "*180*4*6*BF#", "7pm-11pm", 1, "7pm-11pm"),
        CatalogOffer(31, "BF_MIN_1500_MO", "1500 Min Monthly All-Net", "minutes", 998.0, 850.0, "*180*4*7*BF#", "all_day", 1, "30 Days")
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

    /** Expands `{PHONE}` or `BF` placeholders into local `07.../01...` format without altering template. */
    fun expandUssd(template: String, msisdn: String): String {
        val local = normalizeKenyanPhone(msisdn)
        return template
            .replace("{PHONE}", local)
            .replace(Regex("""\bBF\b"""), local)
            .replace(Regex("""254([17]\d{8})"""), "0$1")
    }

    /** Normalizes any USSD code (even pre-expanded C2B strings) to dial local `07.../01...` numbers. */
    fun normalizeUssdForDial(ussd: String, msisdn: String): String {
        return expandUssd(ussd.trim(), msisdn)
    }
}
