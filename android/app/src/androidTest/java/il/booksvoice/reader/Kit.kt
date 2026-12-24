package il.booksvoice.reader

import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Shared by the tests: a Hebrew sample book, pictures, waiting. */
object Kit {
    val inst get() = InstrumentationRegistry.getInstrumentation()
    const val VOICE = "il.booksvoice.reader.test/he-fake-local"
    const val NET_VOICE = "il.booksvoice.reader.test/he-fake-network"
    val names = listOf("הקדמה", "ילדות בשכונה", "הצעד הראשון", "בסיס האימונים", "קצין וג׳נטלמן", "לילה במדבר", "המסע הארוך", "הניצחון")
    val lines = listOf(
        "במשך חודשים, כדי לחזק את הגב שלי, ישנתי על הרצפה במקום במיטות הקפיצים שבהן ישנו שותפיי לחדר.",
        "המדבר היה חם מאוד בקיץ וקפוא בחורף, ולמדנו לזהות כל צליל, כל תנועה וכל שינוי ברוח.",
        "לא עניתי מיד, כי ידעתי שהתשובה תלווה אותי עוד שנים רבות, הרבה אחרי שהמסע יסתיים.",
        "בערב ישבנו מסביב למדורה ודיברנו על הבית, על המשפחה ועל מה שנעשה ביום שאחרי.")

    fun shell(cmd: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand(cmd)).use { String(it.readBytes()) }

    /** Kept outside the app, so the pictures survive after it is removed. */
    fun shot(name: String) { shell("mkdir -p /data/local/tmp/shots"); shell("screencap -p /data/local/tmp/shots/$name.png") }

    fun until(what: String, ms: Long = 15_000, test: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (try { test() } catch (e: Exception) { false }) return; Thread.sleep(100) }
        shot("fail-" + System.currentTimeMillis())
        throw AssertionError("did not happen: $what")
    }

    fun book(id: String, title: String = "מבוא לניצחון", mark: String = "") {
        val cs = JSONArray()
        names.forEachIndexed { c, n -> cs.put(JSONObject().put("title", "${c + 1}. $n").put("chunks", JSONArray(List(24) { (if (c == 2 && it == 3) mark else "") + lines[(c + it) % 4] }))) }
        Store.save(id, JSONObject().put("title", title).put("author", "ישראל ישראלי").put("chapters", cs).toString())
    }

    fun epub(title: String): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            fun put(n: String, s: String) { z.putNextEntry(ZipEntry(n)); z.write(s.toByteArray()); z.closeEntry() }
            put("META-INF/container.xml", "<container><rootfiles><rootfile full-path=\"c.opf\"/></rootfiles></container>")
            put("c.opf", "<package xmlns=\"http://www.idpf.org/2007/opf\"><metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\"><dc:title>$title</dc:title><dc:creator>ישראל ישראלי</dc:creator></metadata><manifest>" +
                names.indices.joinToString("") { "<item id=\"c$it\" href=\"c$it.html\" media-type=\"application/xhtml+xml\"/>" } + "</manifest><spine>" + names.indices.joinToString("") { "<itemref idref=\"c$it\"/>" } + "</spine></package>")
            names.forEachIndexed { c, n -> put("c$c.html", "<html><body><h1>${c + 1}. $n</h1>" + (0 until 24).joinToString("") { "<p>${lines[(c + it) % 4]}</p>" } + "</body></html>") }
        }
        return out.toByteArray()
    }
    fun log(s: String) { Log.i("ReaderTest", s) }
}
