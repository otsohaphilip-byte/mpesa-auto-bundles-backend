package com.scanfordzion.bingwa

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray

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
    val executionLine: String? = null
)

/**
 * Local SQLite ledger with:
 * - Strict UNIQUE constraint on M-Pesa TransID (local_orders + dedup_transids) for dual C2B/SMS dedup.
 * - Persistent cached_offers table (additive, never wipes existing non-empty cache when incoming list is empty).
 */
class OrderDatabaseHelper(context: Context) :
    SQLiteOpenHelper(context, "scanford_zion_orders.db", null, 3) {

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
        createV3Tables(db)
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
        if (oldVersion < 3) {
            createV3Tables(db)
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

    /** Returns true if this TransID was newly claimed, false if already seen (C2B or SMS). */
    fun claimTransId(transId: String, source: String = "sms"): Boolean {
        val clean = transId.trim().uppercase()
        if (clean.isEmpty()) return false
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
        return row != -1L
    }

    /** Returns rowId > 0 if newly inserted, or -1L if TransID already exists (deduplicated). */
    fun insertIfNew(order: LocalOrder): Long {
        val cleanTid = order.transId.trim().uppercase()
        if (!claimTransId(cleanTid, "sms")) {
            return -1L
        }
        val values = ContentValues().apply {
            put("trans_id", cleanTid)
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
            put("created_at", System.currentTimeMillis())
        }
        return writableDatabase.insertWithOnConflict(
            "local_orders",
            null,
            values,
            SQLiteDatabase.CONFLICT_IGNORE
        )
    }

    /** Saves non-empty offers JSON array into local SQLite. Never wipes existing non-empty cache. */
    fun saveCachedOffers(offersJson: String) {
        val trimmed = offersJson.trim()
        if (trimmed.isEmpty()) return
        val arr = try {
            JSONArray(trimmed)
        } catch (_: Exception) {
            return
        }
        if (arr.length() == 0) return

        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optInt("id", i + 1)
                val values = ContentValues().apply {
                    put("id", id)
                    put("json", obj.toString())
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
            db.endTransaction()
        }
    }

    /** Returns cached offers JSON array string (or "[]" if empty). */
    fun getCachedOffersJson(): String {
        val arr = JSONArray()
        val cursor = readableDatabase.rawQuery(
            "SELECT json FROM cached_offers ORDER BY id ASC",
            null
        )
        cursor.use { c ->
            while (c.moveToNext()) {
                val raw = c.getString(0) ?: continue
                try {
                    arr.put(org.json.JSONObject(raw))
                } catch (_: Exception) {
                    // skip corrupt row
                }
            }
        }
        return arr.toString()
    }

    /** Resolves USSD template for an exact amount match from locally cached D1 offers. */
    fun findCachedOfferTemplateByAmount(amount: Double): Pair<String, Int>? {
        val cursor = readableDatabase.rawQuery("SELECT json FROM cached_offers", null)
        cursor.use { c ->
            while (c.moveToNext()) {
                val raw = c.getString(0) ?: continue
                try {
                    val obj = org.json.JSONObject(raw)
                    val active = obj.optInt("active", 1) == 1 || obj.optBoolean("active", true)
                    if (!active) continue
                    val price = obj.optDouble("price", -1.0)
                    if (kotlin.math.abs(price - amount) < 0.01) {
                        val ussd = obj.optString("ussd_code", "").trim()
                        val sim = 1
                        if (ussd.isNotEmpty()) return Pair(ussd, sim)
                    }
                } catch (_: Exception) {
                    // skip
                }
            }
        }
        return null
    }

    /**
     * Upserts a server-queued order (e.g. Quick BF or Daraja C2B) into local SQLite.
     * Returns true when the order should be dispatched now on SIM 1, false if already in progress/done.
     */
    fun upsertQueuedFromServer(order: LocalOrder): Boolean {
        val cleanTid = order.transId.trim().uppercase()
        if (cleanTid.isEmpty()) return false
        val existingStatus = getOrderStatus(cleanTid)
        if (existingStatus != null) {
            return existingStatus == "queued"
        }
        claimTransId(cleanTid, "server_queue")
        val values = ContentValues().apply {
            put("trans_id", cleanTid)
            put("customer_phone", order.customerPhone)
            put("customer_name", order.customerName)
            put("amount", order.amount)
            put("offer_name", order.offerName)
            put("ussd_code", order.ussdCode)
            put("sim_slot", 1)
            put("status", "queued")
            put("channel", order.channel)
            put("sync_state", "synced")
            put("last_error", order.lastError)
            put("execution_line", order.executionLine)
            put("created_at", System.currentTimeMillis())
        }
        val row = writableDatabase.insertWithOnConflict(
            "local_orders",
            null,
            values,
            SQLiteDatabase.CONFLICT_IGNORE
        )
        return row != -1L
    }

    fun getOrderStatus(transId: String): String? {
        val cursor = readableDatabase.rawQuery(
            "SELECT status FROM local_orders WHERE trans_id = ? LIMIT 1",
            arrayOf(transId.trim().uppercase())
        )
        cursor.use { c ->
            return if (c.moveToFirst()) c.getString(0) else null
        }
    }

    /** Returns the oldest locally queued order (FIFO) across SMS, C2B, and Quick Dial sources. */
    fun getNextQueuedOrder(): LocalOrder? {
        val cursor = readableDatabase.rawQuery(
            """
            SELECT id, trans_id, customer_phone, customer_name, amount, offer_name,
                   ussd_code, sim_slot, status, channel, sync_state, last_error, execution_line
            FROM local_orders
            WHERE status = 'queued'
            ORDER BY created_at ASC
            LIMIT 1
            """.trimIndent(),
            null
        )
        cursor.use { c ->
            if (!c.moveToFirst()) return null
            return LocalOrder(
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
                executionLine = c.getString(12)
            )
        }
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

    fun markSyncedExact(transId: String, expectedStatus: String) {
        val values = ContentValues().apply { put("sync_state", "synced") }
        writableDatabase.update(
            "local_orders",
            values,
            "trans_id = ? AND status = ?",
            arrayOf(transId.trim().uppercase(), expectedStatus)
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
        val list = mutableListOf<LocalOrder>()
        val cursor = readableDatabase.rawQuery(
            """
            SELECT id, trans_id, customer_phone, customer_name, amount, offer_name,
                   ussd_code, sim_slot, status, channel, sync_state, last_error, execution_line
            FROM local_orders
            WHERE sync_state IN ('pending_sync', 'local_only')
            ORDER BY created_at ASC
            LIMIT ?
            """.trimIndent(),
            arrayOf(limit.toString())
        )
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
                        executionLine = c.getString(12)
                    )
                )
            }
        }
        return list
    }
}
