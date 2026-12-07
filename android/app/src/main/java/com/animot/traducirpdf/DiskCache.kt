package com.animot.traducirpdf

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.security.MessageDigest

/**
 * Caché de traducciones en disco (sobrevive a cierres de la app, apagones y cancelaciones).
 * Es lo que permite reanudar: lo ya traducido se reutiliza al instante.
 * La clave incluye el motor, así que un resultado de Google nunca se mezcla con uno de Claude u offline.
 */
class DiskCache(ctx: Context) {
    private val db: SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(File(ctx.filesDir, "traducciones.sqlite"), null)

    init {
        db.execSQL("CREATE TABLE IF NOT EXISTS t (k TEXT PRIMARY KEY, v TEXT NOT NULL, ts INTEGER NOT NULL)")
        trim()
    }

    private fun key(tag: String, text: String): String {
        val d = MessageDigest.getInstance("SHA-1").digest("$tag\u0000$text".toByteArray())
        return d.joinToString("") { "%02x".format(it) }
    }

    @Synchronized
    fun getMany(tag: String, texts: List<String>): Map<String, String> {
        val out = HashMap<String, String>()
        for (t in texts) {
            db.rawQuery("SELECT v FROM t WHERE k=?", arrayOf(key(tag, t))).use { c ->
                if (c.moveToFirst()) out[t] = c.getString(0)
            }
        }
        return out
    }

    @Synchronized
    fun putMany(tag: String, pairs: List<Pair<String, String>>) {
        if (pairs.isEmpty()) return
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            val st = db.compileStatement("INSERT OR REPLACE INTO t (k, v, ts) VALUES (?, ?, ?)")
            for ((a, b) in pairs) {
                st.clearBindings()
                st.bindString(1, key(tag, a))
                st.bindString(2, b)
                st.bindLong(3, now)
                st.executeInsert()
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Mantiene el caché acotado: si pasa de 300 000 textos, borra los 60 000 más viejos. */
    @Synchronized
    private fun trim() {
        try {
            val n = db.rawQuery("SELECT COUNT(*) FROM t", null).use { if (it.moveToFirst()) it.getLong(0) else 0L }
            if (n > 300_000) db.execSQL("DELETE FROM t WHERE k IN (SELECT k FROM t ORDER BY ts ASC LIMIT 60000)")
        } catch (e: Exception) {}
    }

    @Synchronized
    fun close() { try { db.close() } catch (e: Exception) {} }
}
