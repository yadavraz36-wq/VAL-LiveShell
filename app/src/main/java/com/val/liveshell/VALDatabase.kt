package com.`val`.liveshell

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Environment
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class VALDatabase(private val context: Context) {
    private val dbs = mutableMapOf<String, SQLiteDatabase>()

    private fun getDbDir(): File {
        val dir = if (Environment.isExternalStorageManager()) {
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "VAL_OS/db")
        } else {
            File(context.filesDir, "db")
        }
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    @Synchronized
    private fun open(name: String): SQLiteDatabase {
        val safeName = name.replace(Regex("[^a-zA-Z0-9_.-]"), "_")
        val fileName = if (safeName.endsWith(".db")) safeName else "$safeName.db"
        dbs[fileName]?.let { if (it.isOpen) return it }
        val file = File(getDbDir(), fileName)
        val db = SQLiteDatabase.openOrCreateDatabase(file, null)
        db.enableWriteAheadLogging()
        db.execSQL("PRAGMA synchronous=NORMAL;")
        dbs[fileName] = db
        return db
    }

    fun exec(dbName: String, sql: String): String {
        return try {
            open(dbName).execSQL(sql)
            "OK"
        } catch (e: Exception) {
            "ERROR: ${e.message}"
        }
    }

    fun query(dbName: String, sql: String): String {
        return try {
            val arr = JSONArray()
            open(dbName).rawQuery(sql, null).use { cursor ->
                val cols = cursor.columnNames
                while (cursor.moveToNext()) {
                    val row = JSONObject()
                    for (i in cols.indices) {
                        when (cursor.getType(i)) {
                            android.database.Cursor.FIELD_TYPE_INTEGER -> row.put(cols[i], cursor.getLong(i))
                            android.database.Cursor.FIELD_TYPE_FLOAT -> row.put(cols[i], cursor.getDouble(i))
                            android.database.Cursor.FIELD_TYPE_STRING -> row.put(cols[i], cursor.getString(i))
                            android.database.Cursor.FIELD_TYPE_NULL -> row.put(cols[i], JSONObject.NULL)
                            else -> row.put(cols[i], cursor.getString(i))
                        }
                    }
                    arr.put(row)
                }
            }
            arr.toString()
        } catch (e: Exception) {
            "ERROR: ${e.message}"
        }
    }

    fun closeAll() {
        dbs.values.forEach { runCatching { it.close() } }
        dbs.clear()
    }
}
