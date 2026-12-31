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
    val successRatePct: Int
)

/**
 * Local SQLite ledger with strict UNIQUE constraint on M-Pesa TransID so duplicate
 * SMS_RECEIVED broadcasts or retries never trigger double bundle fulfillment.
 */
class OrderDatabaseHelper(context: Context) :
    SQLiteOpenHelper(context, "scanford_zion_orders.db", null, 2) {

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
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_local_sync_state ON local_orders(sync_state)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Additive migrations only in production.
        if (oldVersion < 2) {
            try {
                db.execSQL("ALTER TABLE local_orders ADD COLUMN execution_line TEXT")
            } catch (_: Exception) {
                // Column may already exist on upgraded dev builds.
            }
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
        executionLine: String? = null
    ) {
        val values = ContentValues().apply {
            put("status", status)
            put("channel", channel)
            put("last_error", lastError)
            if (!executionLine.isNullOrBlank()) {
                put("execution_line", executionLine)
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
            "SELECT id, trans_id, customer_phone, customer_name, amount, offer_name, ussd_code, sim_slot, status, channel, sync_state, last_error, execution_line, created_at FROM local_orders WHERE sync_state IN ('pending_sync', 'local_only') ORDER BY created_at ASC LIMIT ?",
            arrayOf(limit.toString())
        )
    }

    fun getQueuedOrders(limit: Int = 25): List<LocalOrder> {
        return queryOrders(
            "SELECT id, trans_id, customer_phone, customer_name, amount, offer_name, ussd_code, sim_slot, status, channel, sync_state, last_error, execution_line, created_at FROM local_orders WHERE status = 'queued' ORDER BY created_at ASC LIMIT ?",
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
        val attempted = fulfilled + failed
        val rate = if (attempted > 0) ((fulfilled * 100.0) / attempted).toInt().coerceIn(0, 100) else 0
        return QueueSummary(total, fulfilled, queued, failed, pendingSync, rate)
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
            val label = "${fmt.format(Date(baseMs + i * bucketMs))}h"
            ChartBucket(label, totals[i], fulfilled[i], revenue[i])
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
            val label = fmt.format(Date(startMs + i * dayMs))
            ChartBucket(label, totals[i], fulfilled[i], revenue[i])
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
                        createdAtMs = c.getLong(13)
                    )
                )
            }
        }
        return list
    }
}
