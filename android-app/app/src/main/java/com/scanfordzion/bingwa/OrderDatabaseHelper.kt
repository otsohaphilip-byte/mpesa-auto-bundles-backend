package com.scanfordzion.bingwa

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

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
    val bingwaPriceKes: Double = amount,
    val safaricomPriceKes: Double = 0.0,
    val ussdResponse: String? = null,
    val createdAtMs: Long = System.currentTimeMillis()
)

data class ChartBucket(
    val label: String,
    val total: Int,
    val fulfilled: Int,
    val revenueKes: Double
)

data class QueueSummary(
    val total: Int,
    val fulfilled: Int,
    val queued: Int,
    val failed: Int,
    val pendingSync: Int,
    val successRatePct: Int,
    val dailyAirtimeUsedKes: Double
)

data class SmsInboxRecord(
    val id: Long,
    val transId: String?,
    val sender: String,
    val rawBody: String,
    val amountKes: Double?,
    val customerMsisdn: String?,
    val receivedAtMs: Long,
    val matchStatus: String,
    val orderStatus: String,
    val lastError: String?
)

/**
 * Local SQLite ledger (schema v5) with strict UNIQUE constraint on M-Pesa TransID, dual-price
 * tracking (bingwa_price_kes / agent_price vs safaricom_price_kes / safaricom_price),
 * D1-mirrored `cached_offers` table (never seeded locally), raw `sms_inbox_history` archive,
 * MMI response logging, and strictly additive migrations.
 */
class OrderDatabaseHelper(context: Context) :
    SQLiteOpenHelper(context, "scanford_zion_orders.db", null, 5) {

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
                bingwa_price_kes REAL NOT NULL DEFAULT 0,
                safaricom_price_kes REAL NOT NULL DEFAULT 0,
                ussd_response TEXT,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_local_sync_state ON local_orders(sync_state)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS test_ussd_logs (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                offer_id INTEGER NOT NULL,
                offer_name TEXT NOT NULL,
                sim_slot INTEGER NOT NULL,
                dialed_code TEXT NOT NULL,
                mmi_response TEXT,
                status TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        createCachedOffersTable(db)
        createSmsInboxHistoryTable(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            safeExec(db, "ALTER TABLE local_orders ADD COLUMN execution_line TEXT")
        }
        if (oldVersion < 3) {
            safeExec(db, "ALTER TABLE local_orders ADD COLUMN bingwa_price_kes REAL NOT NULL DEFAULT 0")
            safeExec(db, "ALTER TABLE local_orders ADD COLUMN safaricom_price_kes REAL NOT NULL DEFAULT 0")
            safeExec(db, "ALTER TABLE local_orders ADD COLUMN ussd_response TEXT")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS test_ussd_logs (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    offer_id INTEGER NOT NULL,
                    offer_name TEXT NOT NULL,
                    sim_slot INTEGER NOT NULL,
                    dialed_code TEXT NOT NULL,
                    mmi_response TEXT,
                    status TEXT NOT NULL,
                    created_at INTEGER NOT NULL
                )
                """.trimIndent()
            )
        }
        if (oldVersion < 4) {
            createCachedOffersTable(db)
        }
        if (oldVersion < 5) {
            createSmsInboxHistoryTable(db)
        }
    }

    private fun createCachedOffersTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS cached_offers (
                id INTEGER PRIMARY KEY,
                code TEXT NOT NULL UNIQUE,
                name TEXT NOT NULL,
                category TEXT NOT NULL,
                agent_price REAL NOT NULL,
                safaricom_price REAL NOT NULL DEFAULT 0,
                ussd_code TEXT NOT NULL,
                time_window TEXT NOT NULL DEFAULT 'all_day',
                sim INTEGER NOT NULL DEFAULT 1,
                validity TEXT NOT NULL DEFAULT '',
                active INTEGER NOT NULL DEFAULT 1,
                retry_limit INTEGER NOT NULL DEFAULT 2,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    private fun createSmsInboxHistoryTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS sms_inbox_history (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                trans_id TEXT UNIQUE,
                sender TEXT NOT NULL DEFAULT '',
                raw_body TEXT NOT NULL,
                amount_kes REAL,
                customer_msisdn TEXT,
                received_at INTEGER NOT NULL,
                match_status TEXT NOT NULL DEFAULT 'received',
                order_status TEXT NOT NULL DEFAULT 'pending',
                last_error TEXT
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_sms_inbox_received_at ON sms_inbox_history(received_at DESC)")
    }

    /**
     * Immediately persists an incoming raw M-Pesa SMS before any network/auth/dial call.
     * Returns newly inserted row id > 0, or -1L if a row with the same non-null trans_id exists.
     */
    fun insertRawSms(
        sender: String,
        rawBody: String,
        transId: String? = null,
        amountKes: Double? = null,
        customerMsisdn: String? = null,
        receivedAtMs: Long = System.currentTimeMillis(),
        matchStatus: String = "received",
        orderStatus: String = "pending",
        lastError: String? = null
    ): Long {
        val values = ContentValues().apply {
            val cleanTid = transId?.trim()?.uppercase()?.takeIf { it.isNotBlank() }
            if (cleanTid != null) put("trans_id", cleanTid) else putNull("trans_id")
            put("sender", sender.take(80))
            put("raw_body", rawBody.take(1600))
            if (amountKes != null && amountKes.isFinite()) put("amount_kes", amountKes) else putNull("amount_kes")
            if (!customerMsisdn.isNullOrBlank()) put("customer_msisdn", customerMsisdn.take(32)) else putNull("customer_msisdn")
            put("received_at", receivedAtMs)
            put("match_status", matchStatus.take(40))
            put("order_status", orderStatus.take(40))
            if (!lastError.isNullOrBlank()) put("last_error", lastError.take(500)) else putNull("last_error")
        }
        return writableDatabase.insertWithOnConflict(
            "sms_inbox_history",
            null,
            values,
            SQLiteDatabase.CONFLICT_IGNORE
        )
    }

    fun updateSmsHistoryById(
        id: Long,
        transId: String? = null,
        amountKes: Double? = null,
        customerMsisdn: String? = null,
        matchStatus: String,
        orderStatus: String,
        lastError: String? = null
    ) {
        if (id <= 0L) return
        val values = ContentValues().apply {
            val cleanTid = transId?.trim()?.uppercase()?.takeIf { it.isNotBlank() }
            if (cleanTid != null) put("trans_id", cleanTid)
            if (amountKes != null && amountKes.isFinite()) put("amount_kes", amountKes)
            if (!customerMsisdn.isNullOrBlank()) put("customer_msisdn", customerMsisdn.take(32))
            put("match_status", matchStatus.take(40))
            put("order_status", orderStatus.take(40))
            if (!lastError.isNullOrBlank()) put("last_error", lastError.take(500)) else putNull("last_error")
        }
        try {
            writableDatabase.update("sms_inbox_history", values, "id = ?", arrayOf(id.toString()))
        } catch (_: Exception) {
            // If trans_id uniqueness collides on update, update status fields only without touching trans_id.
            values.remove("trans_id")
            try {
                writableDatabase.update("sms_inbox_history", values, "id = ?", arrayOf(id.toString()))
            } catch (_: Exception) {}
        }
    }

    fun updateSmsHistoryByTransId(
        transId: String,
        matchStatus: String? = null,
        orderStatus: String,
        lastError: String? = null
    ) {
        val cleanTid = transId.trim().uppercase()
        if (cleanTid.isBlank()) return
        val values = ContentValues().apply {
            if (!matchStatus.isNullOrBlank()) put("match_status", matchStatus.take(40))
            put("order_status", orderStatus.take(40))
            if (!lastError.isNullOrBlank()) put("last_error", lastError.take(500)) else putNull("last_error")
        }
        writableDatabase.update("sms_inbox_history", values, "trans_id = ?", arrayOf(cleanTid))
    }

    fun getSmsInboxHistory(limit: Int = 100): List<SmsInboxRecord> {
        val list = mutableListOf<SmsInboxRecord>()
        val safeLimit = limit.coerceIn(1, 300)
        val cursor = readableDatabase.rawQuery(
            "SELECT id, trans_id, sender, raw_body, amount_kes, customer_msisdn, received_at, match_status, order_status, last_error FROM sms_inbox_history ORDER BY received_at DESC, id DESC LIMIT ?",
            arrayOf(safeLimit.toString())
        )
        cursor.use { c ->
            while (c.moveToNext()) {
                list.add(
                    SmsInboxRecord(
                        id = c.getLong(0),
                        transId = if (c.isNull(1)) null else c.getString(1),
                        sender = c.getString(2) ?: "",
                        rawBody = c.getString(3) ?: "",
                        amountKes = if (c.isNull(4)) null else c.getDouble(4),
                        customerMsisdn = if (c.isNull(5)) null else c.getString(5),
                        receivedAtMs = c.getLong(6),
                        matchStatus = c.getString(7) ?: "received",
                        orderStatus = c.getString(8) ?: "pending",
                        lastError = if (c.isNull(9)) null else c.getString(9)
                    )
                )
            }
        }
        return list
    }

    fun clearSmsInboxHistory(): Int {
        return writableDatabase.delete("sms_inbox_history", null, null)
    }

    fun clearQueuedOrders(): Int {
        return writableDatabase.delete("local_orders", "status IN ('queued', 'dialing')", null)
    }

    fun clearFailedReviewOrders(): Int {
        return writableDatabase.delete("local_orders", "status IN ('failed', 'manual_review')", null)
    }

    /** Atomically mirrors verified D1 offers into SQLite cache (never called with empty/error lists). */
    fun replaceCachedOffers(offers: List<CatalogOffer>) {
        if (offers.isEmpty()) return
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            db.delete("cached_offers", null, null)
            for (o in offers) {
                val values = ContentValues().apply {
                    put("id", o.id)
                    put("code", o.code)
                    put("name", o.name)
                    put("category", o.category)
                    put("agent_price", o.agentPrice)
                    put("safaricom_price", o.safaricomPrice)
                    put("ussd_code", o.ussdTemplate)
                    put("time_window", o.timeWindow)
                    put("sim", if (o.sim == 2) 2 else 1)
                    put("validity", o.validity)
                    put("active", if (o.active) 1 else 0)
                    put("retry_limit", o.retryLimit)
                    put("updated_at", now)
                }
                db.insertWithOnConflict("cached_offers", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getCachedOffers(): List<CatalogOffer> {
        val list = mutableListOf<CatalogOffer>()
        val cursor = readableDatabase.rawQuery(
            "SELECT id, code, name, category, agent_price, safaricom_price, ussd_code, time_window, sim, validity, active, retry_limit FROM cached_offers ORDER BY category ASC, agent_price ASC",
            null
        )
        cursor.use { c ->
            while (c.moveToNext()) {
                list.add(
                    CatalogOffer(
                        id = c.getInt(0),
                        code = c.getString(1),
                        name = c.getString(2),
                        category = c.getString(3),
                        agentPrice = c.getDouble(4),
                        safaricomPrice = c.getDouble(5),
                        ussdTemplate = c.getString(6),
                        timeWindow = c.getString(7),
                        sim = c.getInt(8),
                        validity = c.getString(9) ?: "",
                        active = c.getInt(10) == 1,
                        retryLimit = c.getInt(11)
                    )
                )
            }
        }
        return list
    }

    fun getCachedOfferCount(): Int {
        val cursor = readableDatabase.rawQuery("SELECT COUNT(*) FROM cached_offers", null)
        return cursor.use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
    }

    /** Serializes cached D1 offers to a JSON array string for the WebView bridge. */
    fun getCachedOffersJson(): String {
        val arr = JSONArray()
        for (o in getCachedOffers()) {
            arr.put(
                JSONObject().apply {
                    put("id", o.id)
                    put("code", o.code)
                    put("name", o.name)
                    put("category", o.category)
                    put("agent_price", o.agentPrice)
                    put("safaricom_price", o.safaricomPrice)
                    put("bingwa_price_kes", o.agentPrice)
                    put("safaricom_price_kes", o.safaricomPrice)
                    put("price", o.agentPrice)
                    put("agent_kes", o.safaricomPrice)
                    put("ussd_code", o.ussdTemplate)
                    put("time_window", o.timeWindow)
                    put("sim", 1)
                    put("sim_slot", 1)
                    put("validity", o.validity)
                    put("active", o.active)
                    put("retry_limit", o.retryLimit)
                }
            )
        }
        return arr.toString()
    }

    /** Parses verified offers JSON from the WebView/API and atomically mirrors it into cached_offers. */
    fun saveCachedOffers(offersJson: String) {
        val trimmed = offersJson.trim()
        if (trimmed.isEmpty()) return
        val arr = try {
            JSONArray(trimmed)
        } catch (_: Exception) {
            return
        }
        if (arr.length() == 0) return

        val parsed = mutableListOf<CatalogOffer>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optInt("id", i + 1)
            val code = obj.optString("code", "").trim()
            val name = obj.optString("name", "").trim()
            val ussd = obj.optString("ussd_code", obj.optString("ussdTemplate", "")).trim()
            if (code.isEmpty() || name.isEmpty() || ussd.isEmpty()) continue
            val agentPrice = when {
                obj.has("agent_price") && !obj.isNull("agent_price") -> obj.optDouble("agent_price", 0.0)
                obj.has("bingwa_price_kes") && !obj.isNull("bingwa_price_kes") -> obj.optDouble("bingwa_price_kes", 0.0)
                else -> obj.optDouble("price", 0.0)
            }
            if (!agentPrice.isFinite() || agentPrice <= 0.0) continue
            val safaricomPrice = when {
                obj.has("safaricom_price") && !obj.isNull("safaricom_price") -> obj.optDouble("safaricom_price", 0.0)
                obj.has("safaricom_price_kes") && !obj.isNull("safaricom_price_kes") -> obj.optDouble("safaricom_price_kes", 0.0)
                else -> obj.optDouble("agent_kes", 0.0)
            }.let { if (it.isFinite() && it >= 0.0) it else 0.0 }
            val activeVal = if (obj.has("active")) {
                val raw = obj.opt("active")
                raw == true || raw == 1 || raw == "1" || raw == "true"
            } else {
                true
            }
            parsed.add(
                CatalogOffer(
                    id = id,
                    code = code,
                    name = name,
                    category = obj.optString("category", "data").trim().lowercase(Locale.US),
                    agentPrice = agentPrice,
                    safaricomPrice = safaricomPrice,
                    ussdTemplate = ussd,
                    timeWindow = obj.optString("time_window", "all_day").trim(),
                    sim = 1,
                    validity = obj.optString("validity", "").trim(),
                    active = activeVal,
                    retryLimit = obj.optInt("retry_limit", 2).coerceIn(0, 5)
                )
            )
        }
        if (parsed.isNotEmpty()) {
            replaceCachedOffers(parsed)
        }
    }

    /** Resolves an active USSD template matching amount (EAT window preferred, SIM 1 locked). */
    fun findCachedOfferTemplateByAmount(amount: Double): Pair<String, Int>? {
        val win = BingwaOffersCatalog.currentEatWindow()
        val activeOffers = getCachedOffers().filter { it.active && it.ussdTemplate.isNotBlank() }
        val primaryMatches = activeOffers.filter { kotlin.math.abs(it.agentPrice - amount) < 0.01 }
        val match = primaryMatches.firstOrNull { it.timeWindow == win }
            ?: primaryMatches.firstOrNull { it.timeWindow == "all_day" }
            ?: primaryMatches.firstOrNull()
            ?: activeOffers.filter {
                it.safaricomPrice > 0.0 && kotlin.math.abs(it.safaricomPrice - amount) < 0.01
            }.let { sec ->
                sec.firstOrNull { it.timeWindow == win }
                    ?: sec.firstOrNull { it.timeWindow == "all_day" }
                    ?: sec.firstOrNull()
            }
        return match?.let { Pair(it.ussdTemplate, 1) }
    }

    private fun safeExec(db: SQLiteDatabase, sql: String) {
        try {
            db.execSQL(sql)
        } catch (_: Exception) {
            // Additive column may already exist on upgraded dev builds.
        }
    }

    /** Returns rowId > 0 if newly inserted, or -1L if TransID already exists (deduplicated). */
    fun insertIfNew(order: LocalOrder): Long {
        val values = ContentValues().apply {
            put("trans_id", order.transId.trim().uppercase())
            put("customer_phone", order.customerPhone)
            put("customer_name", order.customerName)
            put("amount", order.amount)
            put("offer_name", order.offerName)
            put("ussd_code", order.ussdCode)
            put("sim_slot", order.simSlot)
            put("status", order.status)
            put("channel", order.channel)
            put("sync_state", order.syncState)
            put("last_error", order.lastError)
            put("execution_line", order.executionLine)
            put("bingwa_price_kes", order.bingwaPriceKes)
            put("safaricom_price_kes", order.safaricomPriceKes)
            put("ussd_response", order.ussdResponse)
            put("created_at", order.createdAtMs)
        }
        return writableDatabase.insertWithOnConflict(
            "local_orders",
            null,
            values,
            SQLiteDatabase.CONFLICT_IGNORE
        )
    }

    fun updateStatus(
        transId: String,
        status: String,
        channel: String,
        lastError: String? = null,
        executionLine: String? = null,
        ussdResponse: String? = null
    ) {
        val values = ContentValues().apply {
            put("status", status)
            put("channel", channel)
            put("last_error", lastError)
            if (!executionLine.isNullOrBlank()) {
                put("execution_line", executionLine)
            }
            if (!ussdResponse.isNullOrBlank()) {
                put("ussd_response", ussdResponse.take(400))
            }
            put("sync_state", "pending_sync")
        }
        writableDatabase.update(
            "local_orders",
            values,
            "trans_id = ?",
            arrayOf(transId.trim().uppercase())
        )
    }

    fun recordTestUssdLog(
        offerId: Int,
        offerName: String,
        simSlot: Int,
        dialedCode: String,
        mmiResponse: String?,
        status: String
    ) {
        val values = ContentValues().apply {
            put("offer_id", offerId)
            put("offer_name", offerName)
            put("sim_slot", simSlot)
            put("dialed_code", dialedCode)
            put("mmi_response", mmiResponse?.take(400))
            put("status", status)
            put("created_at", System.currentTimeMillis())
        }
        writableDatabase.insert("test_ussd_logs", null, values)
    }

    /**
     * Upserts a server-queued order (Quick BF / Daraja C2B) into local SQLite deduplicated by trans_id.
     * Returns true if queued for dispatch on SIM 1, false if already dialing/fulfilled/failed/review.
     */
    fun upsertQueuedFromServer(order: LocalOrder): Boolean {
        val cleanTid = order.transId.trim().uppercase(Locale.US)
        if (cleanTid.isEmpty()) return false
        val existingStatus = getOrderStatus(cleanTid)
        if (existingStatus != null) {
            if (existingStatus == "queued") return true
            if (existingStatus == "failed" || existingStatus == "manual_review") {
                val values = ContentValues().apply {
                    put("status", "queued")
                    put("sync_state", "synced")
                    putNull("last_error")
                    put("sim_slot", 1)
                    if (!order.ussdCode.isNullOrBlank()) put("ussd_code", order.ussdCode)
                    if (order.offerName.isNotBlank()) put("offer_name", order.offerName)
                    if (!order.executionLine.isNullOrBlank()) put("execution_line", order.executionLine)
                }
                writableDatabase.update("local_orders", values, "trans_id = ?", arrayOf(cleanTid))
                return true
            }
            return false
        }
        val rowId = insertIfNew(
            order.copy(
                transId = cleanTid,
                simSlot = 1,
                status = "queued",
                syncState = "synced"
            )
        )
        return rowId != -1L
    }

    fun getOrderStatus(transId: String): String? {
        val cursor = readableDatabase.rawQuery(
            "SELECT status FROM local_orders WHERE trans_id = ? LIMIT 1",
            arrayOf(transId.trim().uppercase(Locale.US))
        )
        return cursor.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }

    /** Returns the oldest locally queued order (FIFO) across SMS, C2B, and Quick Dial sources. */
    fun getNextQueuedOrder(): LocalOrder? = getQueuedOrders(1).firstOrNull()

    /** Marks a row synced only if its local status still matches the status reported to D1. */
    fun markSyncedExact(transId: String, expectedStatus: String) {
        val values = ContentValues().apply { put("sync_state", "synced") }
        writableDatabase.update(
            "local_orders",
            values,
            "trans_id = ? AND status = ?",
            arrayOf(transId.trim().uppercase(Locale.US), expectedStatus)
        )
    }

    fun markSynced(transIds: List<String>) {
        if (transIds.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            val values = ContentValues().apply { put("sync_state", "synced") }
            for (tid in transIds) {
                db.update("local_orders", values, "trans_id = ?", arrayOf(tid))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getPendingSyncOrders(limit: Int = 50): List<LocalOrder> {
        return queryOrders(
            "SELECT id, trans_id, customer_phone, customer_name, amount, offer_name, ussd_code, sim_slot, status, channel, sync_state, last_error, execution_line, bingwa_price_kes, safaricom_price_kes, ussd_response, created_at FROM local_orders WHERE sync_state IN ('pending_sync', 'local_only') ORDER BY created_at ASC LIMIT ?",
            arrayOf(limit.toString())
        )
    }

    fun getQueuedOrders(limit: Int = 25): List<LocalOrder> {
        return queryOrders(
            "SELECT id, trans_id, customer_phone, customer_name, amount, offer_name, ussd_code, sim_slot, status, channel, sync_state, last_error, execution_line, bingwa_price_kes, safaricom_price_kes, ussd_response, created_at FROM local_orders WHERE status = 'queued' ORDER BY created_at ASC LIMIT ?",
            arrayOf(limit.toString())
        )
    }

    fun getQueueSummary(): QueueSummary {
        var total = 0
        var fulfilled = 0
        var queued = 0
        var failed = 0
        var pendingSync = 0
        val cursor = readableDatabase.rawQuery(
            """
            SELECT
                COUNT(*),
                SUM(CASE WHEN status = 'fulfilled' THEN 1 ELSE 0 END),
                SUM(CASE WHEN status = 'queued' THEN 1 ELSE 0 END),
                SUM(CASE WHEN status = 'failed' THEN 1 ELSE 0 END),
                SUM(CASE WHEN sync_state IN ('pending_sync', 'local_only') THEN 1 ELSE 0 END)
            FROM local_orders
            """.trimIndent(),
            null
        )
        cursor.use { c ->
            if (c.moveToFirst()) {
                total = c.getInt(0)
                fulfilled = c.getInt(1)
                queued = c.getInt(2)
                failed = c.getInt(3)
                pendingSync = c.getInt(4)
            }
        }
        val dailyAirtime = getDailyAirtimeUsedKes()
        val attempted = fulfilled + failed
        val rate = if (attempted > 0) ((fulfilled * 100.0) / attempted).toInt().coerceIn(0, 100) else 0
        return QueueSummary(total, fulfilled, queued, failed, pendingSync, rate, dailyAirtime)
    }

    fun getDailyAirtimeUsedKes(): Double {
        val eatTz = java.util.TimeZone.getTimeZone("Africa/Nairobi")
        val cal = Calendar.getInstance(eatTz).apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val cursor = readableDatabase.rawQuery(
            """
            SELECT COALESCE(SUM(CASE WHEN safaricom_price_kes > 0 THEN safaricom_price_kes ELSE 0 END), 0)
            FROM local_orders
            WHERE status = 'fulfilled'
              AND channel != 'action_call_fallback'
              AND LOWER(COALESCE(last_error, '')) NOT LIKE '%invalid choice%'
              AND LOWER(COALESCE(last_error, '')) NOT LIKE '%code=-1%'
              AND LOWER(COALESCE(ussd_response, '')) NOT LIKE '%invalid choice%'
              AND LOWER(COALESCE(ussd_response, '')) NOT LIKE '%code=-1%'
              AND UPPER(COALESCE(trans_id, '')) NOT LIKE 'TEST_%'
              AND created_at >= ?
            """.trimIndent(),
            arrayOf(cal.timeInMillis.toString())
        )
        return cursor.use { c -> if (c.moveToFirst()) c.getDouble(0) else 0.0 }
    }

    fun getWeeklyEatBarSeries(): List<ChartBucket> {
        val eatTz = java.util.TimeZone.getTimeZone("Africa/Nairobi")
        val cal = Calendar.getInstance(eatTz).apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            val dow = get(Calendar.DAY_OF_WEEK)
            val offsetToMon = if (dow == Calendar.SUNDAY) -6 else Calendar.MONDAY - dow
            add(Calendar.DAY_OF_YEAR, offsetToMon)
        }
        val startMs = cal.timeInMillis
        val dayMs = 24 * 60 * 60 * 1000L
        val labels = arrayOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
        val counts = IntArray(7)
        val sales = DoubleArray(7)
        val cursor = readableDatabase.rawQuery(
            """
            SELECT created_at, amount
            FROM local_orders
            WHERE status = 'fulfilled'
              AND channel != 'action_call_fallback'
              AND LOWER(COALESCE(last_error, '')) NOT LIKE '%invalid choice%'
              AND LOWER(COALESCE(last_error, '')) NOT LIKE '%code=-1%'
              AND LOWER(COALESCE(ussd_response, '')) NOT LIKE '%invalid choice%'
              AND LOWER(COALESCE(ussd_response, '')) NOT LIKE '%code=-1%'
              AND UPPER(COALESCE(trans_id, '')) NOT LIKE 'TEST_%'
              AND created_at >= ? AND created_at < ?
            """.trimIndent(),
            arrayOf(startMs.toString(), (startMs + 7 * dayMs).toString())
        )
        cursor.use { c ->
            while (c.moveToNext()) {
                val ts = c.getLong(0)
                val amt = c.getDouble(1)
                val idx = ((ts - startMs) / dayMs).toInt()
                if (idx in 0..6) {
                    counts[idx] += 1
                    sales[idx] += amt
                }
            }
        }
        return (0..6).map { i -> ChartBucket(labels[i], counts[i], counts[i], sales[i]) }
    }

    fun getChartSeries(range: String): List<ChartBucket> {
        val now = System.currentTimeMillis()
        return when (range) {
            "24H" -> buildHourlyBuckets(now)
            "30D" -> buildDailyBuckets(30, "MM-dd")
            else -> buildDailyBuckets(7, "EEE")
        }
    }

    private fun buildHourlyBuckets(nowMs: Long): List<ChartBucket> {
        val bucketMs = 2 * 60 * 60 * 1000L
        val startMs = nowMs - 11 * bucketMs
        val cal = Calendar.getInstance().apply {
            timeInMillis = startMs
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            val h = get(Calendar.HOUR_OF_DAY)
            set(Calendar.HOUR_OF_DAY, h - (h % 2))
        }
        val baseMs = cal.timeInMillis
        val totals = IntArray(12)
        val fulfilled = IntArray(12)
        val revenue = DoubleArray(12)
        val cursor = readableDatabase.rawQuery(
            "SELECT created_at, status, amount FROM local_orders WHERE created_at >= ?",
            arrayOf(baseMs.toString())
        )
        cursor.use { c ->
            while (c.moveToNext()) {
                val ts = c.getLong(0)
                val status = c.getString(1)
                val amt = c.getDouble(2)
                val idx = ((ts - baseMs) / bucketMs).toInt()
                if (idx in 0..11) {
                    totals[idx] += 1
                    if (status == "fulfilled") {
                        fulfilled[idx] += 1
                        revenue[idx] += amt
                    }
                }
            }
        }
        val fmt = SimpleDateFormat("HH", Locale.US)
        return (0..11).map { i ->
            ChartBucket("${fmt.format(Date(baseMs + i * bucketMs))}h", totals[i], fulfilled[i], revenue[i])
        }
    }

    private fun buildDailyBuckets(days: Int, pattern: String): List<ChartBucket> {
        val dayMs = 24 * 60 * 60 * 1000L
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            add(Calendar.DAY_OF_YEAR, -(days - 1))
        }
        val startMs = cal.timeInMillis
        val totals = IntArray(days)
        val fulfilled = IntArray(days)
        val revenue = DoubleArray(days)
        val cursor = readableDatabase.rawQuery(
            "SELECT created_at, status, amount FROM local_orders WHERE created_at >= ?",
            arrayOf(startMs.toString())
        )
        cursor.use { c ->
            while (c.moveToNext()) {
                val ts = c.getLong(0)
                val status = c.getString(1)
                val amt = c.getDouble(2)
                val idx = ((ts - startMs) / dayMs).toInt()
                if (idx in 0 until days) {
                    totals[idx] += 1
                    if (status == "fulfilled") {
                        fulfilled[idx] += 1
                        revenue[idx] += amt
                    }
                }
            }
        }
        val fmt = SimpleDateFormat(pattern, Locale.US)
        return (0 until days).map { i ->
            ChartBucket(fmt.format(Date(startMs + i * dayMs)), totals[i], fulfilled[i], revenue[i])
        }
    }

    private fun queryOrders(sql: String, args: Array<String>): List<LocalOrder> {
        val list = mutableListOf<LocalOrder>()
        val cursor = readableDatabase.rawQuery(sql, args)
        cursor.use { c ->
            while (c.moveToNext()) {
                list.add(
                    LocalOrder(
                        id = c.getLong(0),
                        transId = c.getString(1),
                        customerPhone = c.getString(2),
                        customerName = c.getString(3),
                        amount = c.getDouble(4),
                        offerName = c.getString(5),
                        ussdCode = c.getString(6),
                        simSlot = c.getInt(7),
                        status = c.getString(8),
                        channel = c.getString(9),
                        syncState = c.getString(10),
                        lastError = c.getString(11),
                        executionLine = c.getString(12),
                        bingwaPriceKes = c.getDouble(13),
                        safaricomPriceKes = c.getDouble(14),
                        ussdResponse = c.getString(15),
                        createdAtMs = c.getLong(16)
                    )
                )
            }
        }
        return list
    }
}
