package com.example.dualposkiosk

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject

/**
 * Crash-safe local SQLite storage for offline orders and menu/configuration snapshots.
 * Survives power cuts, OS cache clears, and app force-closes.
 */
class OfflineOrderDb private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS offline_orders (
                id TEXT PRIMARY KEY,
                order_no TEXT NOT NULL,
                payload TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                synced INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS app_snapshots (
                snap_key TEXT PRIMARY KEY,
                data TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Future schema migrations
    }

    /**
     * Enqueues or updates an offline order payload.
     */
    @Synchronized
    fun enqueueOrder(id: String, orderNo: String, payloadJson: String): Boolean {
        return try {
            val db = writableDatabase
            val values = ContentValues().apply {
                put("id", id)
                put("order_no", orderNo)
                put("payload", payloadJson)
                put("created_at", System.currentTimeMillis())
                put("synced", 0)
            }
            val rowId = db.insertWithOnConflict(
                "offline_orders",
                null,
                values,
                SQLiteDatabase.CONFLICT_REPLACE
            )
            rowId != -1L
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Returns all unsynced orders ordered chronologically (FIFO).
     */
    @Synchronized
    fun getPendingOrders(): String {
        val array = JSONArray()
        try {
            val db = readableDatabase
            val cursor = db.rawQuery(
                "SELECT id, order_no, payload, created_at FROM offline_orders WHERE synced = 0 ORDER BY created_at ASC",
                null
            )
            cursor.use {
                while (it.moveToNext()) {
                    val item = JSONObject().apply {
                        put("id", it.getString(0))
                        put("orderNo", it.getString(1))
                        put("payload", it.getString(2))
                        put("createdAt", it.getLong(3))
                    }
                    array.put(item)
                }
            }
        } catch (_: Exception) {}
        return array.toString()
    }

    /**
     * Marks an order as successfully synced to the cloud server, or deletes it if removeOnSync is true.
     */
    @Synchronized
    fun markOrderSynced(id: String, removeOnSync: Boolean = true): Boolean {
        return try {
            val db = writableDatabase
            if (removeOnSync) {
                db.delete("offline_orders", "id = ?", arrayOf(id)) > 0
            } else {
                val values = ContentValues().apply { put("synced", 1) }
                db.update("offline_orders", values, "id = ?", arrayOf(id)) > 0
            }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Saves a JSON snapshot (e.g. 'menu_config', 'outlet_profile', 'categories').
     */
    @Synchronized
    fun saveSnapshot(key: String, dataJson: String): Boolean {
        return try {
            val db = writableDatabase
            val values = ContentValues().apply {
                put("snap_key", key)
                put("data", dataJson)
                put("updated_at", System.currentTimeMillis())
            }
            val rowId = db.insertWithOnConflict(
                "app_snapshots",
                null,
                values,
                SQLiteDatabase.CONFLICT_REPLACE
            )
            rowId != -1L
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Retrieves a stored JSON snapshot by key. Returns "{}" if not found.
     */
    @Synchronized
    fun getSnapshot(key: String): String {
        var result = "{}"
        try {
            val db = readableDatabase
            val cursor = db.rawQuery(
                "SELECT data FROM app_snapshots WHERE snap_key = ?",
                arrayOf(key)
            )
            cursor.use {
                if (it.moveToFirst()) {
                    result = it.getString(0)
                }
            }
        } catch (_: Exception) {}
        return result
    }

    companion object {
        private const val DB_NAME = "dualpos_offline.db"
        private const val DB_VERSION = 1

        @Volatile
        private var instance: OfflineOrderDb? = null

        fun getInstance(context: Context): OfflineOrderDb {
            return instance ?: synchronized(this) {
                instance ?: OfflineOrderDb(context).also { instance = it }
            }
        }
    }
}
