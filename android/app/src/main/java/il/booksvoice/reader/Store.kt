package il.booksvoice.reader

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

class Chapter(val title: String, val chunks: List<String>) {
    val length: Int = chunks.sumOf { it.length }
}
class Spot(val chap: Int, val idx: Int, val off: Int)

class Book(val id: String, val title: String, val author: String, val chapters: List<Chapter>) {
    val length: Int = chapters.sumOf { it.length }

    /** Characters from the start of the book to a place in it. */
    fun charsBefore(chap: Int, idx: Int = 0, off: Int = 0): Int {
        var n = 0
        for (c in 0 until chap.coerceIn(0, chapters.size)) n += chapters[c].length
        val ch = chapters.getOrNull(chap) ?: return n
        for (i in 0 until idx.coerceIn(0, ch.chunks.size)) n += ch.chunks[i].length
        return n + off
    }

    /** The place that is [chars] characters into the book, at the start of a word. */
    fun spotAt(chars: Int): Spot {
        var left = chars.coerceIn(0, maxOf(0, length - 1))
        for ((c, ch) in chapters.withIndex()) {
            if (left >= ch.length) { left -= ch.length; continue }
            for ((i, t) in ch.chunks.withIndex()) {
                if (left < t.length) return Spot(c, i, wordStart(t, left))
                left -= t.length
            }
        }
        return Spot(chapters.size - 1, maxOf(0, chapters.last().chunks.size - 1), 0)
    }
}
class Meta(val id: String, val title: String, val author: String, val titles: List<String>)

/** Books sent over by the web UI, kept as files so the player works without the UI (Android Auto). */
object Store {
    private lateinit var dir: File
    private lateinit var covers: File
    private lateinit var prefs: android.content.SharedPreferences
    private lateinit var db: SQLiteDatabase

    private class Helper(ctx: Context) : SQLiteOpenHelper(ctx, "progress.db", null, 1) {
        override fun onCreate(d: SQLiteDatabase) {
            d.execSQL("CREATE TABLE pos(id TEXT PRIMARY KEY, title TEXT, chap INTEGER, idx INTEGER, updated INTEGER)")
        }
        override fun onUpgrade(d: SQLiteDatabase, o: Int, n: Int) {}
    }

    @Synchronized
    fun init(ctx: Context) {
        if (::db.isInitialized) return
        dir = File(ctx.applicationContext.filesDir, "books").also { it.mkdirs() }
        covers = File(ctx.applicationContext.filesDir, "covers").also { it.mkdirs() }
        prefs = ctx.applicationContext.getSharedPreferences("pos", Context.MODE_PRIVATE)
        val d = Helper(ctx.applicationContext).writableDatabase
        // Extra tables only: the positions table of earlier versions is never altered.
        d.execSQL("CREATE TABLE IF NOT EXISTS part(id TEXT PRIMARY KEY, chap INTEGER, idx INTEGER, off INTEGER)")
        d.execSQL("CREATE TABLE IF NOT EXISTS hist(id TEXT, chap INTEGER, idx INTEGER, off INTEGER, t INTEGER, why TEXT)")
        d.execSQL("CREATE TABLE IF NOT EXISTS marks(id TEXT, chap INTEGER, idx INTEGER, t INTEGER, txt TEXT)")
        db = d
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

    fun key(id: String): String =
        MessageDigest.getInstance("SHA-1").digest(id.toByteArray()).joinToString("") { "%02x".format(it) }.take(20)

    fun has(id: String) = File(dir, key(id) + ".book").exists()

    fun save(id: String, json: String) {
        val o = JSONObject(json)
        val chapters = o.getJSONArray("chapters")
        val titles = JSONArray()
        for (i in 0 until chapters.length()) titles.put(chapters.getJSONObject(i).optString("title"))
        val meta = JSONObject().put("id", id).put("title", o.optString("title"))
            .put("author", o.optString("author")).put("titles", titles)
        replace(File(dir, key(id) + ".book"), json.toByteArray())
        replace(File(dir, key(id) + ".meta"), meta.toString().toByteArray())
        lengths.remove(id)
    }

    /** Never leaves a half-written file behind, even if the phone dies in the middle. */
    private fun replace(f: File, data: ByteArray) {
        val tmp = File(f.path + ".tmp")
        tmp.outputStream().use { it.write(data); it.fd.sync() }
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
    }

    @Synchronized
    fun delete(id: String) {
        File(dir, key(id) + ".book").delete()
        File(dir, key(id) + ".meta").delete()
        coverFile(id).delete()
        for (t in listOf("pos", "part", "hist", "marks")) db.delete(t, "id=?", arrayOf(id))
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

    /** Most recently heard first, then the rest. */
    fun listByRecent(): List<Meta> {
        val at = HashMap<String, Long>()
        synchronized(this) {
            db.rawQuery("SELECT id, updated FROM pos", null).use { while (it.moveToNext()) at[it.getString(0)] = it.getLong(1) }
        }
        return list().sortedByDescending { at[it.id] ?: 0L }
    }

    fun load(id: String): Book? = try {
        val o = JSONObject(File(dir, key(id) + ".book").readText())
        val cs = o.getJSONArray("chapters")
        Book(id, o.optString("title"), o.optString("author"), List(cs.length()) { i ->
            val c = cs.getJSONObject(i)
            val ch = c.getJSONArray("chunks")
            Chapter(c.optString("title"), List(ch.length()) { ch.getString(it) })
        }).also { b -> lengths[id] = b.chapters.map { c -> IntArray(c.chunks.size) { c.chunks[it].length } } }
    } catch (e: Exception) { null }

    // ---------- covers ----------

    fun coverFile(id: String) = File(covers, key(id) + ".jpg")
    fun coverByKey(key: String): File? = File(covers, "$key.jpg").takeIf { key.matches(Regex("[0-9a-f]{20}")) && it.exists() }
    fun saveCover(id: String, jpeg: ByteArray) = replace(coverFile(id), jpeg)

    // ---------- position ----------

    @Synchronized
    fun savePos(id: String, chap: Int, idx: Int, off: Int = 0) {
        db.beginTransaction()
        try {
            val v = ContentValues().apply {
                put("id", id); put("chap", chap); put("idx", idx); put("updated", System.currentTimeMillis())
            }
            db.insertWithOnConflict("pos", null, v, SQLiteDatabase.CONFLICT_REPLACE)
            val p = ContentValues().apply { put("id", id); put("chap", chap); put("idx", idx); put("off", off) }
            db.insertWithOnConflict("part", null, p, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    /** Characters already spoken inside this chunk, or 0 if the saved offset belongs to another place. */
    @Synchronized
    fun getOff(id: String, chap: Int, idx: Int): Int =
        db.rawQuery("SELECT off FROM part WHERE id=? AND chap=? AND idx=?", arrayOf(id, "$chap", "$idx")).use {
            if (it.moveToFirst()) it.getInt(0) else 0
        }

    private val lengths = java.util.concurrent.ConcurrentHashMap<String, List<IntArray>>()
    private fun lens(id: String): List<IntArray>? = lengths[id] ?: run { load(id); lengths[id] }

    private fun charsTo(cs: List<IntArray>, chap: Int, idx: Int): Long {
        var n = 0L
        cs.forEachIndexed { ci, chunks -> chunks.forEachIndexed { k, len -> if (ci < chap || (ci == chap && k < idx)) n += len } }
        return n
    }

    /** Saved position plus characters left / total, for the library screen. Empty if never played. */
    fun info(id: String): String {
        val cs = lens(id) ?: return ""
        synchronized(this) {
            db.rawQuery("SELECT chap, idx, updated FROM pos WHERE id=?", arrayOf(id)).use {
                if (!it.moveToFirst()) return ""
                val c = it.getInt(0); val i = it.getInt(1)
                val total = cs.sumOf { a -> a.sum().toLong() }
                return JSONObject().put("c", c).put("i", i).put("t", it.getLong(2))
                    .put("r", total - charsTo(cs, c, i)).put("n", total).toString()
            }
        }
    }

    /** 0.0 to 1.0, or -1 if the book was never started. */
    fun fraction(id: String): Double = try {
        val o = JSONObject(info(id)); 1 - o.getDouble("r") / maxOf(1.0, o.getDouble("n"))
    } catch (e: Exception) { -1.0 }

    @Synchronized
    fun getPos(id: String): String =
        db.rawQuery("SELECT chap, idx FROM pos WHERE id=?", arrayOf(id)).use {
            if (it.moveToFirst()) "${it.getInt(0)},${it.getInt(1)}" else ""
        }

    @Synchronized
    fun last(): String? =
        db.rawQuery("SELECT id FROM pos ORDER BY updated DESC", null).use {
            while (it.moveToNext()) { val id = it.getString(0); if (has(id)) return it.getString(0) }
            null
        }

    // ---------- earlier places and bookmarks ----------

    private const val NEAR = 400 // characters, about half a minute: closer than this counts as the same place

    /** Remembers a place the listener was at, so any jump, long session or night can be undone. */
    @Synchronized
    fun addHist(id: String, chap: Int, idx: Int, off: Int, why: String) {
        val cs = lens(id) ?: return
        val here = charsTo(cs, chap, idx)
        db.rawQuery("SELECT rowid, chap, idx FROM hist WHERE id=? ORDER BY t DESC, rowid DESC LIMIT 1", arrayOf(id)).use {
            if (it.moveToFirst() && Math.abs(charsTo(cs, it.getInt(1), it.getInt(2)) - here) < NEAR)
                db.delete("hist", "rowid=?", arrayOf(it.getLong(0).toString()))
        }
        db.insert("hist", null, ContentValues().apply {
            put("id", id); put("chap", chap); put("idx", idx); put("off", off); put("t", System.currentTimeMillis()); put("why", why)
        })
        db.execSQL("DELETE FROM hist WHERE id=? AND rowid NOT IN (SELECT rowid FROM hist WHERE id=? ORDER BY t DESC, rowid DESC LIMIT 20)", arrayOf(id, id))
    }

    /** Called before the position is overwritten by a jump: keeps the old place if the jump is a far one. */
    @Synchronized
    fun noteJump(id: String, chap: Int, idx: Int) {
        val p = getPos(id).split(",").mapNotNull { it.toIntOrNull() }
        if (p.size != 2) return
        val cs = lens(id) ?: return
        if (Math.abs(charsTo(cs, p[0], p[1]) - charsTo(cs, chap, idx)) > 5 * NEAR) addHist(id, p[0], p[1], getOff(id, p[0], p[1]), "jump")
    }

    @Synchronized
    fun history(id: String): String = JSONArray().also { a ->
        db.rawQuery("SELECT chap, idx, off, t, why FROM hist WHERE id=? ORDER BY t DESC, rowid DESC", arrayOf(id)).use {
            while (it.moveToNext()) a.put(JSONObject().put("c", it.getInt(0)).put("i", it.getInt(1)).put("o", it.getInt(2))
                .put("t", it.getLong(3)).put("why", it.getString(4)))
        }
    }.toString()

    @Synchronized
    fun addMark(id: String, chap: Int, idx: Int, txt: String) {
        db.delete("marks", "id=? AND chap=? AND idx=?", arrayOf(id, "$chap", "$idx"))
        db.insert("marks", null, ContentValues().apply {
            put("id", id); put("chap", chap); put("idx", idx); put("t", System.currentTimeMillis()); put("txt", txt.take(160))
        })
    }

    @Synchronized
    fun delMark(id: String, chap: Int, idx: Int) { db.delete("marks", "id=? AND chap=? AND idx=?", arrayOf(id, "$chap", "$idx")) }

    @Synchronized
    fun marks(id: String): String = JSONArray().also { a ->
        db.rawQuery("SELECT chap, idx, t, txt FROM marks WHERE id=? ORDER BY chap, idx", arrayOf(id)).use {
            while (it.moveToNext()) a.put(JSONObject().put("c", it.getInt(0)).put("i", it.getInt(1)).put("t", it.getLong(2)).put("x", it.getString(3)))
        }
    }.toString()

    // ---------- settings the player needs without the UI ----------

    var rate: Float
        get() = prefs.getFloat("rate", 1f)
        set(v) { prefs.edit().putFloat("rate", v).apply() }
    /** When something was last read aloud; 0 once it was stopped on purpose. */
    var readingAt: Long
        get() = prefs.getLong("readingAt", 0)
        set(v) { prefs.edit().putLong("readingAt", v).apply() }
    /** The sleep timer as "mode|when", so it outlives the app being closed by the system. */
    var sleep: String
        get() = prefs.getString("sleep", "|0") ?: "|0"
        set(v) { prefs.edit().putString("sleep", v).apply() }
    var voice: String
        get() = prefs.getString("voice", "") ?: ""
        set(v) { prefs.edit().putString("voice", v).apply() }
    /** Hebrew voices found the last time the phone was scanned. */
    var voices: String
        get() = prefs.getString("voices", "[]") ?: "[]"
        set(v) { prefs.edit().putString("voices", v).apply() }
    /** In the car, the progress bar covers the whole book ("book") or only the chapter ("chapter"). */
    var carBar: String
        get() = prefs.getString("carBar", "book") ?: "book"
        set(v) { prefs.edit().putString("carBar", v).apply() }

    /** Characters per second at normal speed, measured for each voice while it reads. */
    fun cps(voice: String): Float = prefs.getFloat("cps:$voice", 14f)
    fun learnCps(voice: String, measured: Float) {
        if (measured < 6f || measured > 30f) return
        prefs.edit().putFloat("cps:$voice", cps(voice) * 0.9f + measured * 0.1f).apply()
    }
}
