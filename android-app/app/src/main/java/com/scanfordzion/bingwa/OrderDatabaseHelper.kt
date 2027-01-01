package com.scanfordzion.bingwa

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.TimeZone

data class LocalOrder(
    val id: Long = 0,
    val transId: String,
    val customerPhone: String,
    val customerName: String?,
    val amount: Double,
    val offerName: String,
    val ussdCode: String?,
    val simSlot: Int,
    val status: String,
    val channel: String,
    val syncState: String,
    val lastError: String? = null,
    val executionLine: String? = null,
    val ussdResponse: String? = null,
    val bingwaPriceKes: Double = amount,
    val safaricomPriceKes: Double = 0.0
)

/**
 * Local SQLite ledger hardened for startup/offline resilience:
 * - Strict UNIQUE constraint on M-Pesa TransID (local_orders + dedup_transids) for dual C2B/SMS dedup.
 * - Explicit block bodies around synchronized(DB_LOCK) with return@synchronized (no Kotlin Unit/Any mismatch).
 * - Null/malformed-safe offer loader preserving verbatim `*`, `#`, and `BF` USSD templates.
 * - Local recent-orders JSON reader & offline Quick BF queue helper for full offline operation.
 */
class OrderDatabaseHelper(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "scanford_zion_orders.db", null, 4) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS local_orders (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                trans_id TEXT NOT NULL UNIQUE,
                customer_phone TEXT NOT NULL,
                customer_name TEXT,
                amount REAL NOT NULL,
                offer_name TEXT NOT NULL,
                ussd_code TEXT,
                sim_slot INTEGER NOT NULL DEFAULT 1,
                status TEXT NOT NULL DEFAULT 'queued',
                channel TEXT NOT NULL DEFAULT 'ussd_single_shot',
                sync_state TEXT NOT NULL DEFAULT 'pending_sync',
                last_error TEXT,
                execution_line TEXT,
                ussd_response TEXT,
                bingwa_price_kes REAL NOT NULL DEFAULT 0,
                safaricom_price_kes REAL NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_local_sync_state ON local_orders(sync_state)")
        createV3Tables(db)
        createV4Tables(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            try {
                db.execSQL("ALTER TABLE local_orders ADD COLUMN execution_line TEXT")
            } catch (_: Exception) {
                // Column may already exist on upgraded dev builds.
            }
        }
        if (oldVersion < 3) {
            createV3Tables(db)
        }
        if (oldVersion < 4) {
            val alters = listOf(
                "ALTER TABLE local_orders ADD COLUMN ussd_response TEXT",
                "ALTER TABLE local_orders ADD COLUMN bingwa_price_kes REAL NOT NULL DEFAULT 0",
                "ALTER TABLE local_orders ADD COLUMN safaricom_price_kes REAL NOT NULL DEFAULT 0"
            )
            for (stmt in alters) {
                try {
                    db.execSQL(stmt)
                } catch (_: Exception) {
                    // Column may already exist on upgraded dev builds.
                }
            }
            createV4Tables(db)
        }
    }

    private fun createV3Tables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS dedup_transids (
                trans_id TEXT PRIMARY KEY,
                source TEXT NOT NULL DEFAULT 'sms',
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS cached_offers (
                id INTEGER PRIMARY KEY,
                json TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    private fun createV4Tables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS test_ussd_logs (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                offer_id INTEGER NOT NULL,
                offer_name TEXT NOT NULL,
                sim_slot INTEGER NOT NULL DEFAULT 1,
                dialed_code TEXT NOT NULL,
                response_text TEXT,
                status TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    /** Returns true if this TransID was newly claimed, false if already seen (C2B or SMS). */
    fun claimTransId(transId: String, source: String = "sms"): Boolean {
        return synchronized(DB_LOCK) {
            val clean = transId.trim().uppercase()
            if (clean.isEmpty()) return@synchronized false
            try {
                val values = ContentValues().apply {
                    put("trans_id", clean)
                    put("source", source)
                    put("created_at", System.currentTimeMillis())
                }
                val row = writableDatabase.insertWithOnConflict(
                    "dedup_transids",
                    null,
                    values,
                    SQLiteDatabase.CONFLICT_IGNORE
                )
                row != -1L
            } catch (t: Throwable) {
                Log.w(TAG, "claimTransId error: ${t.message}")
                false
            }
        }
    }

    /** Returns rowId > 0 if newly inserted, or -1L if TransID already exists (deduplicated). */
    fun insertIfNew(order: LocalOrder): Long {
        return synchronized(DB_LOCK) {
            val cleanTid = order.transId.trim().uppercase()
            if (cleanTid.isEmpty()) return@synchronized -1L
            if (!claimTransId(cleanTid, "sms")) {
                return@synchronized -1L
            }
            try {
                val values = ContentValues().apply {
                    put("trans_id", cleanTid)
                    put("customer_phone", order.customerPhone)
                    put("customer_name", order.customerName)
                    put("amount", if (order.amount.isFinite()) order.amount else 0.0)
                    put("offer_name", order.offerName.ifBlank { "Offer" })
                    put("ussd_code", order.ussdCode)
                    put("sim_slot", order.simSlot.coerceIn(1, 2))
                    put("status", order.status.ifBlank { "queued" })
                    put("channel", order.channel.ifBlank { "ussd_single_shot" })
                    put("sync_state", order.syncState.ifBlank { "pending_sync" })
                    put("last_error", order.lastError)
                    put("execution_line", order.executionLine)
                    put("ussd_response", order.ussdResponse?.take(600))
                    put("bingwa_price_kes", if (order.bingwaPriceKes.isFinite()) order.bingwaPriceKes else 0.0)
                    put("safaricom_price_kes", if (order.safaricomPriceKes.isFinite()) order.safaricomPriceKes else 0.0)
                    put("created_at", System.currentTimeMillis())
                }
                writableDatabase.insertWithOnConflict(
                    "local_orders",
                    null,
                    values,
                    SQLiteDatabase.CONFLICT_IGNORE
                )
            } catch (t: Throwable) {
                Log.w(TAG, "insertIfNew error: ${t.message}")
                -1L
            }
        }
    }

    /** Saves an offline Quick BF order into local SQLite so it syncs to D1 when online. */
    fun saveOfflineQuickOrder(
        transId: String,
        phone: String,
        amount: Double,
        safaricomCost: Double,
        offerName: String,
        ussdCode: String,
        simSlot: Int,
        executionLine: String
    ): Boolean {
        return synchronized(DB_LOCK) {
            val cleanTid = transId.trim().uppercase()
            if (cleanTid.isEmpty()) return@synchronized false
            claimTransId(cleanTid, "quick_offline")
            try {
                val safeAmt = if (amount.isFinite() && amount > 0.0) amount else 0.0
                val safeCost = if (safaricomCost.isFinite() && safaricomCost >= 0.0) safaricomCost else 0.0
                val values = ContentValues().apply {
                    put("trans_id", cleanTid)
                    put("customer_phone", phone.trim())
                    put("customer_name", null as String?)
                    put("amount", safeAmt)
                    put("offer_name", offerName.trim().ifBlank { "Quick BF" })
                    put("ussd_code", ussdCode.trim())
                    put("sim_slot", simSlot.coerceIn(1, 2))
                    put("status", "dialing")
                    put("channel", "ussd_single_shot")
                    put("sync_state", "pending_sync")
                    put("last_error", null as String?)
                    put("execution_line", executionLine.trim().ifBlank { "SIM 1 · sub-1 · 0181678731" })
                    put("ussd_response", null as String?)
                    put("bingwa_price_kes", safeAmt)
                    put("safaricom_price_kes", safeCost)
                    put("created_at", System.currentTimeMillis())
                }
                val row = writableDatabase.insertWithOnConflict(
                    "local_orders",
                    null,
                    values,
                    SQLiteDatabase.CONFLICT_REPLACE
                )
                row != -1L
            } catch (t: Throwable) {
                Log.w(TAG, "saveOfflineQuickOrder error: ${t.message}")
                false
            }
        }
    }

    /** Saves non-empty offers JSON array into local SQLite. Never wipes existing non-empty cache. */
    fun saveCachedOffers(offersJson: String) {
        synchronized<Unit>(DB_LOCK) {
            val trimmed = offersJson.trim()
            if (trimmed.isEmpty()) return@synchronized
            val arr = try {
                JSONArray(trimmed)
            } catch (_: Throwable) {
                return@synchronized
            }
            if (arr.length() == 0) return@synchronized

            try {
                val db = writableDatabase
                val now = System.currentTimeMillis()
                db.beginTransaction()
                try {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val normalized = sanitizeOfferObject(obj, i + 1) ?: continue
                        val id = normalized.optInt("id", i + 1)
                        val values = ContentValues().apply {
                            put("id", id)
                            put("json", normalized.toString())
                            put("updated_at", now)
                        }
                        db.insertWithOnConflict(
                            "cached_offers",
                            null,
                            values,
                            SQLiteDatabase.CONFLICT_REPLACE
                        )
                    }
                    db.setTransactionSuccessful()
                } finally {
                    try { db.endTransaction() } catch (_: Throwable) {}
                }
            } catch (t: Throwable) {
                Log.w(TAG, "saveCachedOffers error: ${t.message}")
            }
        }
    }

    /** Returns cached offers JSON array string (or "[]" if empty/unreadable). */
    fun getCachedOffersJson(): String {
        return synchronized(DB_LOCK) {
            val arr = JSONArray()
            try {
                val cursor = readableDatabase.rawQuery(
                    "SELECT json FROM cached_offers ORDER BY id ASC",
                    null
                )
                cursor.use { c ->
                    var idx = 1
                    while (c.moveToNext()) {
                        val raw = try { c.getString(0) } catch (_: Throwable) { null } ?: continue
                        try {
                            val sanitized = sanitizeOfferObject(JSONObject(raw), idx++)
                            if (sanitized != null) arr.put(sanitized)
                        } catch (_: Throwable) {
                            // skip corrupt row
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "getCachedOffersJson error: ${t.message}")
            }
            arr.toString()
        }
    }

    /** Returns recent local orders as JSON array string for offline dashboard & Orders screen. */
    fun getRecentOrdersJson(limit: Int = 100): String {
        return synchronized(DB_LOCK) {
            val arr = JSONArray()
            try {
                val cursor = readableDatabase.rawQuery(
                    """
                    SELECT id, trans_id, customer_phone, customer_name, amount, offer_name,
                           ussd_code, sim_slot, status, channel, sync_state, last_error,
                           execution_line, ussd_response, bingwa_price_kes, safaricom_price_kes, created_at
                    FROM local_orders
                    ORDER BY created_at DESC
                    LIMIT ?
                    """.trimIndent(),
                    arrayOf(limit.coerceIn(1, 200).toString())
                )
                cursor.use { c ->
                    while (c.moveToNext()) {
                        val row = readOrderRowSafe(c) ?: continue
                        val createdAt = if (c.isNull(16)) System.currentTimeMillis() else c.getLong(16)
                        arr.put(
                            JSONObject().apply {
                                put("id", row.id)
                                put("trans_id", row.transId)
                                put("order_reference", row.transId)
                                put("customer_phone", row.customerPhone)
                                put("customer_name", row.customerName ?: "")
                                put("amount", row.amount)
                                put("offer_name", row.offerName)
                                put("ussd_code", row.ussdCode ?: "")
                                put("sim_slot", row.simSlot)
                                put("status", row.status)
                                put("channel", row.channel)
                                put("sync_state", row.syncState)
                                put("last_error", row.lastError ?: "")
                                put("execution_line", row.executionLine ?: "")
                                put("ussd_response", row.ussdResponse ?: "")
                                put("bingwa_price_kes", row.bingwaPriceKes)
                                put("safaricom_price_kes", row.safaricomPriceKes)
                                put("created_at", createdAt)
                            }
                        )
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "getRecentOrdersJson error: ${t.message}")
            }
            arr.toString()
        }
    }

    /** Atomically replaces cached_offers with the latest D1 catalog so deleted/old offers never linger. */
    fun replaceCachedOffers(offersJson: String, allowEmpty: Boolean = false) {
        synchronized<Unit>(DB_LOCK) {
            val trimmed = offersJson.trim()
            if (trimmed.isEmpty()) return@synchronized
            val arr = try {
                JSONArray(trimmed)
            } catch (_: Throwable) {
                return@synchronized
            }
            if (arr.length() == 0 && !allowEmpty) return@synchronized

            try {
                val db = writableDatabase
                val now = System.currentTimeMillis()
                db.beginTransaction()
                try {
                    db.delete("cached_offers", null, null)
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val normalized = sanitizeOfferObject(obj, i + 1) ?: continue
                        val id = normalized.optInt("id", i + 1)
                        val values = ContentValues().apply {
                            put("id", id)
                            put("json", normalized.toString())
                            put("updated_at", now)
                        }
                        db.insertWithOnConflict(
                            "cached_offers",
                            null,
                            values,
                            SQLiteDatabase.CONFLICT_REPLACE
                        )
                    }
                    db.setTransactionSuccessful()
                } finally {
                    try { db.endTransaction() } catch (_: Throwable) {}
                }
            } catch (t: Throwable) {
                Log.w(TAG, "replaceCachedOffers error: ${t.message}")
            }
        }
    }

    /** Clears all local dispatch history, deduplication keys, and test logs for a clean slate. */
    fun clearDispatchHistory() {
        synchronized<Unit>(DB_LOCK) {
            try {
                val db = writableDatabase
                db.beginTransaction()
                try {
                    db.delete("local_orders", null, null)
                    db.delete("dedup_transids", null, null)
                    db.delete("test_ussd_logs", null, null)
                    db.setTransactionSuccessful()
                } finally {
                    try { db.endTransaction() } catch (_: Throwable) {}
                }
            } catch (t: Throwable) {
                Log.w(TAG, "clearDispatchHistory error: ${t.message}")
            }
        }
    }

    /** One-time hard wipe of stale orders, dedup keys, logs, and cached offers on epoch upgrade. */
    fun clearAllCaches(): Boolean {
        return synchronized(DB_LOCK) {
            try {
                val db = writableDatabase
                db.beginTransaction()
                try {
                    db.delete("local_orders", null, null)
                    db.delete("dedup_transids", null, null)
                    db.delete("test_ussd_logs", null, null)
                    db.delete("cached_offers", null, null)
                    db.setTransactionSuccessful()
                } finally {
                    try { db.endTransaction() } catch (_: Throwable) {}
                }
                true
            } catch (t: Throwable) {
                Log.w(TAG, "clearAllCaches error: ${t.message}")
                false
            }
        }
    }

    /** Resolves an active offer strictly from D1-synced cached_offers by exact amount match. */
    fun findCachedOfferByAmount(amount: Double): CatalogOffer? {
        return synchronized(DB_LOCK) {
            if (!amount.isFinite() || amount <= 0.0) return@synchronized null
            try {
                val cursor = readableDatabase.rawQuery("SELECT json FROM cached_offers ORDER BY id ASC", null)
                val win = BingwaOffersCatalog.currentEatWindow()
                var fallback: CatalogOffer? = null
                cursor.use { c ->
                    while (c.moveToNext()) {
                        val raw = try { c.getString(0) } catch (_: Throwable) { null } ?: continue
                        val offer = parseCachedOfferJson(raw) ?: continue
                        if (kotlin.math.abs(offer.bingwaPriceKes - amount) < 0.01) {
                            if (offer.timeWindow == win) return@synchronized offer
                            if (fallback == null || (fallback!!.timeWindow != "all_day" && offer.timeWindow == "all_day")) {
                                fallback = offer
                            }
                        }
                    }
                }
                fallback
            } catch (t: Throwable) {
                Log.w(TAG, "findCachedOfferByAmount error: ${t.message}")
                null
            }
        }
    }

    /** Resolves an offer strictly from D1-synced cached_offers by ID. */
    fun findCachedOfferById(offerId: Int): CatalogOffer? {
        return synchronized(DB_LOCK) {
            try {
                val cursor = readableDatabase.rawQuery(
                    "SELECT json FROM cached_offers WHERE id = ? LIMIT 1",
                    arrayOf(offerId.toString())
                )
                cursor.use { c ->
                    if (!c.moveToFirst()) return@synchronized null
                    val raw = try { c.getString(0) } catch (_: Throwable) { null } ?: return@synchronized null
                    parseCachedOfferJson(raw, includeInactive = true)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "findCachedOfferById error: ${t.message}")
                null
            }
        }
    }

    private fun safeOptString(obj: JSONObject, vararg keys: String): String {
        for (k in keys) {
            if (!obj.has(k) || obj.isNull(k)) continue
            val v = obj.optString(k, "").trim()
            if (v.isNotEmpty() && !v.equals("null", ignoreCase = true)) return v
        }
        return ""
    }

    private fun safeOptDouble(obj: JSONObject, vararg keys: String): Double? {
        for (k in keys) {
            if (!obj.has(k) || obj.isNull(k)) continue
            val raw = obj.opt(k)
            val parsed = when (raw) {
                is Number -> raw.toDouble()
                is String -> raw.replace(",", "").trim().toDoubleOrNull()
                else -> null
            }
            if (parsed != null && parsed.isFinite()) return parsed
        }
        return null
    }

    /** Validates and normalizes an incoming offer JSON object while preserving `*`, `#`, and `BF` verbatim. */
    private fun sanitizeOfferObject(obj: JSONObject, fallbackId: Int): JSONObject? {
        return try {
            val ussd = safeOptString(obj, "ussd_template", "ussd_code", "ussd")
            if (ussd.isEmpty()) return null
            val price = safeOptDouble(obj, "agent_price_kes", "price", "bingwa_price_kes", "agent") ?: return null
            if (price <= 0.0) return null
            val safaricom = (safeOptDouble(obj, "safaricom_price_kes", "agent_kes", "safaricom") ?: 0.0)
                .coerceAtLeast(0.0)
            val category = safeOptString(obj, "category").lowercase().ifBlank { "data" }
            val name = safeOptString(obj, "name").ifBlank { "Offer $fallbackId" }
            val id = safeOptDouble(obj, "id")?.toInt()?.takeIf { it > 0 } ?: fallbackId
            val activeRaw = if (!obj.has("active") || obj.isNull("active")) true else obj.opt("active")
            val active = when (activeRaw) {
                is Boolean -> activeRaw
                is Number -> activeRaw.toInt() != 0
                is String -> activeRaw == "1" || activeRaw.equals("true", ignoreCase = true)
                else -> true
            }
            val simSlot = (safeOptDouble(obj, "sim_slot")?.toInt() ?: 1).coerceIn(1, 2)
            val timeWindow = safeOptString(obj, "time_window").ifBlank { "all_day" }
            val validity = safeOptString(obj, "validity")
            val code = safeOptString(obj, "code")

            JSONObject(obj.toString()).apply {
                put("id", id)
                if (code.isNotBlank()) put("code", code)
                put("name", name)
                put("category", category)
                put("price", price)
                put("agent_price_kes", price)
                put("bingwa_price_kes", price)
                put("agent_kes", safaricom)
                put("safaricom_price_kes", safaricom)
                put("ussd_code", ussd) // Preserve every *, #, and BF verbatim
                put("ussd_template", ussd)
                put("time_window", timeWindow)
                put("sim_slot", simSlot)
                put("validity", validity)
                put("active", if (active) 1 else 0)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun parseCachedOfferJson(raw: String, includeInactive: Boolean = false): CatalogOffer? {
        return try {
            val obj = sanitizeOfferObject(JSONObject(raw), 0) ?: return null
            val active = obj.optInt("active", 1) == 1
            if (!includeInactive && !active) return null
            val ussd = safeOptString(obj, "ussd_template", "ussd_code", "ussd")
            if (ussd.isEmpty()) return null
            val price = safeOptDouble(obj, "agent_price_kes", "price", "bingwa_price_kes", "agent") ?: return null
            if (price <= 0.0) return null
            val safaricom = (safeOptDouble(obj, "safaricom_price_kes", "agent_kes", "safaricom") ?: 0.0)
                .coerceAtLeast(0.0)
            CatalogOffer(
                id = obj.optInt("id", 0),
                code = safeOptString(obj, "code"),
                name = safeOptString(obj, "name").ifBlank { "Offer" },
                category = safeOptString(obj, "category").lowercase().ifBlank { "data" },
                bingwaPriceKes = price,
                safaricomPriceKes = safaricom,
                ussdTemplate = ussd,
                timeWindow = safeOptString(obj, "time_window").ifBlank { "all_day" },
                simSlot = obj.optInt("sim_slot", 1).coerceIn(1, 2),
                validity = safeOptString(obj, "validity")
            )
        } catch (_: Throwable) {
            null
        }
    }

    /** Resolves USSD template for an exact amount match from locally cached D1 offers. */
    fun findCachedOfferTemplateByAmount(amount: Double): Pair<String, Int>? {
        val offer = findCachedOfferByAmount(amount) ?: return null
        return Pair(offer.ussdTemplate, offer.simSlot)
    }

    /**
     * Upserts a server-queued order (e.g. Quick BF or Daraja C2B) into local SQLite.
     * Returns true when the order should be dispatched now on SIM 1, false if already in progress/done.
     */
    fun upsertQueuedFromServer(order: LocalOrder): Boolean {
        return synchronized(DB_LOCK) {
            val cleanTid = order.transId.trim().uppercase()
            if (cleanTid.isEmpty()) return@synchronized false
            val existingStatus = getOrderStatus(cleanTid)
            if (existingStatus != null) {
                return@synchronized existingStatus == "queued"
            }
            claimTransId(cleanTid, "server_queue")
            try {
                val values = ContentValues().apply {
                    put("trans_id", cleanTid)
                    put("customer_phone", order.customerPhone)
                    put("customer_name", order.customerName)
                    put("amount", if (order.amount.isFinite()) order.amount else 0.0)
                    put("offer_name", order.offerName.ifBlank { "Offer" })
                    put("ussd_code", order.ussdCode)
                    put("sim_slot", 1)
                    put("status", "queued")
                    put("channel", order.channel.ifBlank { "ussd_single_shot" })
                    put("sync_state", "synced")
                    put("last_error", order.lastError)
                    put("execution_line", order.executionLine)
                    put("ussd_response", order.ussdResponse?.take(600))
                    put("bingwa_price_kes", if (order.bingwaPriceKes.isFinite()) order.bingwaPriceKes else 0.0)
                    put("safaricom_price_kes", if (order.safaricomPriceKes.isFinite()) order.safaricomPriceKes else 0.0)
                    put("created_at", System.currentTimeMillis())
                }
                val row = writableDatabase.insertWithOnConflict(
                    "local_orders",
                    null,
                    values,
                    SQLiteDatabase.CONFLICT_IGNORE
                )
                row != -1L
            } catch (t: Throwable) {
                Log.w(TAG, "upsertQueuedFromServer error: ${t.message}")
                false
            }
        }
    }

    fun getOrderStatus(transId: String): String? {
        return synchronized(DB_LOCK) {
            try {
                val cursor = readableDatabase.rawQuery(
                    "SELECT status FROM local_orders WHERE trans_id = ? LIMIT 1",
                    arrayOf(transId.trim().uppercase())
                )
                cursor.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            } catch (t: Throwable) {
                Log.w(TAG, "getOrderStatus error: ${t.message}")
                null
            }
        }
    }

    /** Returns the oldest locally queued order (FIFO) across SMS, C2B, and Quick Dial sources. */
    fun getNextQueuedOrder(): LocalOrder? = getQueuedOrders(1).firstOrNull()

    private fun readOrderRowSafe(c: android.database.Cursor): LocalOrder? {
        return try {
            val transId = c.getString(1)?.trim().orEmpty()
            if (transId.isEmpty()) return null
            val amount = if (c.isNull(4)) 0.0 else c.getDouble(4).let { if (it.isFinite()) it else 0.0 }
            val bingwa = if (c.isNull(14)) 0.0 else c.getDouble(14).let { if (it.isFinite()) it else 0.0 }
            val safaricom = if (c.isNull(15)) 0.0 else c.getDouble(15).let { if (it.isFinite()) it else 0.0 }
            LocalOrder(
                id = if (c.isNull(0)) 0L else c.getLong(0),
                transId = transId,
                customerPhone = c.getString(2).orEmpty(),
                customerName = if (c.isNull(3)) null else c.getString(3),
                amount = amount,
                offerName = c.getString(5).orEmpty().ifBlank { "Offer" },
                ussdCode = if (c.isNull(6)) null else c.getString(6),
                simSlot = if (c.isNull(7)) 1 else c.getInt(7).coerceIn(1, 2),
                status = c.getString(8).orEmpty().ifBlank { "queued" },
                channel = c.getString(9).orEmpty().ifBlank { "ussd_single_shot" },
                syncState = c.getString(10).orEmpty().ifBlank { "pending_sync" },
                lastError = if (c.isNull(11)) null else c.getString(11),
                executionLine = if (c.isNull(12)) null else c.getString(12),
                ussdResponse = if (c.isNull(13)) null else c.getString(13),
                bingwaPriceKes = if (bingwa > 0.0) bingwa else amount,
                safaricomPriceKes = safaricom
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Skipped malformed order row: ${t.message}")
            null
        }
    }

    /** Returns queued orders (FIFO) awaiting SIM 1 USSD dispatch. */
    fun getQueuedOrders(limit: Int = 10): List<LocalOrder> {
        return synchronized(DB_LOCK) {
            val list = mutableListOf<LocalOrder>()
            try {
                val cursor = readableDatabase.rawQuery(
                    """
                    SELECT id, trans_id, customer_phone, customer_name, amount, offer_name,
                           ussd_code, sim_slot, status, channel, sync_state, last_error,
                           execution_line, ussd_response, bingwa_price_kes, safaricom_price_kes
                    FROM local_orders
                    WHERE status = 'queued'
                    ORDER BY created_at ASC
                    LIMIT ?
                    """.trimIndent(),
                    arrayOf(limit.coerceAtLeast(1).toString())
                )
                cursor.use { c ->
                    while (c.moveToNext()) {
                        readOrderRowSafe(c)?.let { list.add(it) }
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "getQueuedOrders error: ${t.message}")
            }
            list
        }
    }

    /** Computes today's (EAT / Africa/Nairobi) airtime used strictly from fulfilled local orders. */
    fun getDailyAirtimeUsedKes(): Double {
        return synchronized(DB_LOCK) {
            try {
                val eat = TimeZone.getTimeZone("Africa/Nairobi")
                val cal = Calendar.getInstance(eat).apply {
                    set(Calendar.HOUR_OF_DAY, 0)
                    set(Calendar.MINUTE, 0)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }
                val startOfDayMs = cal.timeInMillis
                val cursor = readableDatabase.rawQuery(
                    """
                    SELECT COALESCE(SUM(safaricom_price_kes), 0.0)
                    FROM local_orders
                    WHERE status = 'fulfilled' AND created_at >= ?
                    """.trimIndent(),
                    arrayOf(startOfDayMs.toString())
                )
                cursor.use { c ->
                    if (c.moveToFirst() && !c.isNull(0)) c.getDouble(0).let { if (it.isFinite()) it else 0.0 } else 0.0
                }
            } catch (t: Throwable) {
                Log.w(TAG, "getDailyAirtimeUsedKes error: ${t.message}")
                0.0
            }
        }
    }

    /** Persists a diagnostic log entry for manual / Quick BF Test USSD runs. */
    fun recordTestUssdLog(
        offerId: Int,
        offerName: String,
        simSlot: Int,
        dialedCode: String,
        responseText: String,
        status: String
    ) {
        synchronized<Unit>(DB_LOCK) {
            try {
                val values = ContentValues().apply {
                    put("offer_id", offerId)
                    put("offer_name", offerName.take(120))
                    put("sim_slot", simSlot.coerceIn(1, 2))
                    put("dialed_code", dialedCode.take(64))
                    put("response_text", responseText.take(600))
                    put("status", status.take(32))
                    put("created_at", System.currentTimeMillis())
                }
                writableDatabase.insert("test_ussd_logs", null, values)
            } catch (t: Throwable) {
                Log.w(TAG, "recordTestUssdLog error: ${t.message}")
            }
        }
    }

    fun updateStatus(
        transId: String,
        status: String,
        channel: String,
        lastError: String? = null,
        executionLine: String? = null,
        ussdResponse: String? = null
    ) {
        synchronized<Unit>(DB_LOCK) {
            try {
                val values = ContentValues().apply {
                    put("status", status)
                    put("channel", channel)
                    put("last_error", lastError)
                    if (!executionLine.isNullOrBlank()) {
                        put("execution_line", executionLine)
                    }
                    if (ussdResponse != null) {
                        put("ussd_response", ussdResponse.take(600))
                    }
                    put("sync_state", "pending_sync")
                }
                writableDatabase.update(
                    "local_orders",
                    values,
                    "trans_id = ?",
                    arrayOf(transId.trim().uppercase())
                )
            } catch (t: Throwable) {
                Log.w(TAG, "updateStatus error: ${t.message}")
            }
        }
    }

    fun markSyncedExact(transId: String, expectedStatus: String) {
        synchronized<Unit>(DB_LOCK) {
            try {
                val values = ContentValues().apply { put("sync_state", "synced") }
                writableDatabase.update(
                    "local_orders",
                    values,
                    "trans_id = ? AND status = ?",
                    arrayOf(transId.trim().uppercase(), expectedStatus)
                )
            } catch (t: Throwable) {
                Log.w(TAG, "markSyncedExact error: ${t.message}")
            }
        }
    }

    fun markSynced(transIds: List<String>) {
        synchronized<Unit>(DB_LOCK) {
            if (transIds.isEmpty()) return@synchronized
            try {
                val db = writableDatabase
                db.beginTransaction()
                try {
                    val values = ContentValues().apply { put("sync_state", "synced") }
                    for (tid in transIds) {
                        db.update("local_orders", values, "trans_id = ?", arrayOf(tid))
                    }
                    db.setTransactionSuccessful()
                } finally {
                    try { db.endTransaction() } catch (_: Throwable) {}
                }
            } catch (t: Throwable) {
                Log.w(TAG, "markSynced error: ${t.message}")
            }
        }
    }

    fun getPendingSyncOrders(limit: Int = 50): List<LocalOrder> {
        return synchronized(DB_LOCK) {
            val list = mutableListOf<LocalOrder>()
            try {
                val cursor = readableDatabase.rawQuery(
                    """
                    SELECT id, trans_id, customer_phone, customer_name, amount, offer_name,
                           ussd_code, sim_slot, status, channel, sync_state, last_error,
                           execution_line, ussd_response, bingwa_price_kes, safaricom_price_kes
                    FROM local_orders
                    WHERE sync_state IN ('pending_sync', 'local_only')
                    ORDER BY created_at ASC
                    LIMIT ?
                    """.trimIndent(),
                    arrayOf(limit.coerceAtLeast(1).toString())
                )
                cursor.use { c ->
                    while (c.moveToNext()) {
                        readOrderRowSafe(c)?.let { list.add(it) }
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "getPendingSyncOrders error: ${t.message}")
            }
            list
        }
    }

    companion object {
        private const val TAG = "OrderDatabaseHelper"
        private val DB_LOCK = Any()
    }
}
