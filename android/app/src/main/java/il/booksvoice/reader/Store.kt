package il.booksvoice.reader

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

class Chapter(val title: String, val chunks: List<String>)
class Book(val id: String, val title: String, val author: String, val chapters: List<Chapter>)
class Meta(val id: String, val title: String, val author: String, val titles: List<String>)

/** Books sent over by the web UI, kept as files so the player works without the UI (Android Auto). */
object Store {
    private lateinit var dir: File
    private lateinit var prefs: android.content.SharedPreferences // legacy, migrated into the database
    private lateinit var db: SQLiteDatabase

    private class Helper(ctx: Context) : SQLiteOpenHelper(ctx, "progress.db", null, 1) {
        override fun onCreate(d: SQLiteDatabase) {
            d.execSQL("CREATE TABLE pos(id TEXT PRIMARY KEY, title TEXT, chap INTEGER, idx INTEGER, updated INTEGER)")
        }
        override fun onUpgrade(d: SQLiteDatabase, o: Int, n: Int) {}
    }

    @Synchronized
    fun init(ctx: Context) {
        if (::dir.isInitialized) return
        dir = File(ctx.applicationContext.filesDir, "books").also { it.mkdirs() }
        prefs = ctx.applicationContext.getSharedPreferences("pos", Context.MODE_PRIVATE)
        db = Helper(ctx.applicationContext).writableDatabase
        // How far into the current chunk the voice got. A separate table, so the existing positions are untouched.
        db.execSQL("CREATE TABLE IF NOT EXISTS part(id TEXT PRIMARY KEY, chap INTEGER, idx INTEGER, off INTEGER)")
        migrate()
    }

    private fun migrate() {
        for (m in list()) {
            val old = prefs.getString(key(m.id), null) ?: continue
            if (has(m.id) && getPos(m.id).isEmpty()) {
                val p = old.split(",").mapNotNull { it.toIntOrNull() }
                if (p.size == 2) savePos(m.id, p[0], p[1])
            }
            prefs.edit().remove(key(m.id)).apply()
        }
    }

    private fun key(id: String): String =
        MessageDigest.getInstance("SHA-1").digest(id.toByteArray()).joinToString("") { "%02x".format(it) }.take(20)

    fun has(id: String) = File(dir, key(id) + ".book").exists()

    fun save(id: String, json: String) {
        val o = JSONObject(json)
        val chapters = o.getJSONArray("chapters")
        val titles = JSONArray()
        for (i in 0 until chapters.length()) titles.put(chapters.getJSONObject(i).optString("title"))
        val meta = JSONObject().put("id", id).put("title", o.optString("title"))
            .put("author", o.optString("author")).put("titles", titles)
        val tmp = File(dir, key(id) + ".tmp")
        tmp.writeText(json)
        tmp.renameTo(File(dir, key(id) + ".book"))
        File(dir, key(id) + ".meta").writeText(meta.toString())
        lengths.remove(id)
    }

    fun delete(id: String) {
        File(dir, key(id) + ".book").delete()
        File(dir, key(id) + ".meta").delete()
        db.delete("pos", "id=?", arrayOf(id))
        db.delete("part", "id=?", arrayOf(id))
        lengths.remove(id)
    }

    fun list(): List<Meta> =
        (dir.listFiles { f -> f.name.endsWith(".meta") } ?: emptyArray()).sortedBy { it.name }.mapNotNull { f ->
            try {
                val o = JSONObject(f.readText())
                val t = o.getJSONArray("titles")
                Meta(o.getString("id"), o.optString("title"), o.optString("author"), List(t.length()) { t.getString(it) })
            } catch (e: Exception) { null }
        }

    fun load(id: String): Book? = try {
        val o = JSONObject(File(dir, key(id) + ".book").readText())
        val cs = o.getJSONArray("chapters")
        Book(id, o.optString("title"), o.optString("author"), List(cs.length()) { i ->
            val c = cs.getJSONObject(i)
            val ch = c.getJSONArray("chunks")
            Chapter(c.optString("title"), List(ch.length()) { ch.getString(it) })
        })
    } catch (e: Exception) { null }

    @Synchronized
    fun savePos(id: String, chap: Int, idx: Int, off: Int = 0) {
        val v = ContentValues().apply {
            put("id", id); put("chap", chap); put("idx", idx); put("updated", System.currentTimeMillis())
        }
        db.insertWithOnConflict("pos", null, v, SQLiteDatabase.CONFLICT_REPLACE)
        val p = ContentValues().apply { put("id", id); put("chap", chap); put("idx", idx); put("off", off) }
        db.insertWithOnConflict("part", null, p, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /** Characters already spoken inside this chunk, or 0 if the saved offset belongs to another place. */
    @Synchronized
    fun getOff(id: String, chap: Int, idx: Int): Int =
        db.rawQuery("SELECT off FROM part WHERE id=? AND chap=? AND idx=?", arrayOf(id, "$chap", "$idx")).use {
            if (it.moveToFirst()) it.getInt(0) else 0
        }

    private val lengths = java.util.concurrent.ConcurrentHashMap<String, List<IntArray>>()

    /** Saved position plus characters left / total, for the library screen. Empty if never played. */
    fun info(id: String): String {
        val cs = lengths[id] ?: load(id)?.chapters?.map { c -> IntArray(c.chunks.size) { c.chunks[it].length } }
            ?.also { lengths[id] = it } ?: return ""
        synchronized(this) {
            db.rawQuery("SELECT chap, idx, updated FROM pos WHERE id=?", arrayOf(id)).use {
                if (!it.moveToFirst()) return ""
                val c = it.getInt(0); val i = it.getInt(1)
                var total = 0L; var left = 0L
                cs.forEachIndexed { ci, chunks ->
                    chunks.forEachIndexed { k, n -> total += n; if (ci > c || (ci == c && k >= i)) left += n }
                }
                return JSONObject().put("c", c).put("i", i).put("t", it.getLong(2))
                    .put("r", left).put("n", total).toString()
            }
        }
    }

    @Synchronized
    fun getPos(id: String): String =
        db.rawQuery("SELECT chap, idx FROM pos WHERE id=?", arrayOf(id)).use {
            if (it.moveToFirst()) "${it.getInt(0)},${it.getInt(1)}" else ""
        }

    var rate: Float
        get() = prefs.getFloat("rate", 1f)
        set(v) { prefs.edit().putFloat("rate", v).apply() }
    var voice: String
        get() = prefs.getString("voice", "") ?: ""
        set(v) { prefs.edit().putString("voice", v).apply() }

    @Synchronized
    fun last(): String? =
        db.rawQuery("SELECT id FROM pos ORDER BY updated DESC LIMIT 1", null).use {
            if (it.moveToFirst()) it.getString(0) else null
        }
}
