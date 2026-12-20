package il.booksvoice.reader

import android.content.Context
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
    private lateinit var prefs: android.content.SharedPreferences

    @Synchronized
    fun init(ctx: Context) {
        if (::dir.isInitialized) return
        dir = File(ctx.applicationContext.filesDir, "books").also { it.mkdirs() }
        prefs = ctx.applicationContext.getSharedPreferences("pos", Context.MODE_PRIVATE)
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
    }

    fun delete(id: String) {
        File(dir, key(id) + ".book").delete()
        File(dir, key(id) + ".meta").delete()
        prefs.edit().remove(key(id)).apply()
        if (prefs.getString("last", null) == id) prefs.edit().remove("last").apply()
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

    fun savePos(id: String, chap: Int, idx: Int) {
        prefs.edit().putString(key(id), "$chap,$idx").putString("last", id).apply()
    }

    fun getPos(id: String): String = prefs.getString(key(id), "") ?: ""
    fun last(): String? = prefs.getString("last", null)
}
