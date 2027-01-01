package com.scanfordzion.bingwa

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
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

/**
 * Local SQLite ledger (schema v4) with strict UNIQUE constraint on M-Pesa TransID, dual-price
 * tracking (bingwa_price_kes / agent_price vs safaricom_price_kes / safaricom_price),
 * D1-mirrored `cached_offers` table (never seeded locally), MMI response logging, and additive migrations.
 */
class OrderDatabaseHelper(context: Context) :
    SQLiteOpenHelper(context, "scanford_zion_orders.db", null, 4) {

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
