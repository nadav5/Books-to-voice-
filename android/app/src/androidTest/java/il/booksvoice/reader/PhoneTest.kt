package il.booksvoice.reader

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Uses the real app on the phone from beginning to end: the screen, the bridge, the player and the notification. */
@RunWith(AndroidJUnit4::class)
class PhoneTest {
    private val ctx = Kit.inst.targetContext

    private fun activity(): Activity? {
        var a: Activity? = null
        Kit.inst.runOnMainSync { a = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).firstOrNull() }
        return a
    }
    private fun find(v: View): WebView? = if (v is WebView) v else (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
    private fun js(code: String): String {
        val a = activity() ?: return ""
        val done = CountDownLatch(1); var out = ""
        Kit.inst.runOnMainSync { find(a.window.decorView)!!.evaluateJavascript("(()=>{$code})()") { out = it; done.countDown() } }
        done.await(10, TimeUnit.SECONDS); return out.trim('"')
    }
    private fun text(id: String) = js("return document.getElementById('$id').textContent")
    private fun click(sel: String) { js("document.querySelector(\"$sel\").click()"); Thread.sleep(500) }
    private fun shown(id: String) = js("return document.getElementById('$id').offsetParent!==null") == "true"

    /** What is really on the screen, which the page itself cannot tell. */
    private fun pixels(): List<Int> { val b = Kit.inst.uiAutomation.takeScreenshot(); val s = b.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
        return (100 until s.height - 100 step 12).flatMap { y -> (4 until s.width step 12).map { x -> s.getPixel(x, y) } } }
    private fun colours() = pixels().toSet().size
    private fun yellow() = pixels().count { android.graphics.Color.red(it) > 230 && android.graphics.Color.green(it) > 230 && android.graphics.Color.blue(it) < 90 }

    private fun share(title: String): Uri {
        val v = ContentValues().apply { put(MediaStore.Downloads.DISPLAY_NAME, "$title.epub"); put(MediaStore.Downloads.MIME_TYPE, "application/epub+zip") }
        val u = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)!!
        ctx.contentResolver.openOutputStream(u)!!.use { it.write(Kit.epub(title)) }
        return u
    }

    @Test fun aWholeEvening() {
        Store.init(ctx); Store.voice = Kit.VOICE
        val t0 = System.currentTimeMillis()
        ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        Kit.until("the library opens", 40_000) { js("return !document.getElementById('home').classList.contains('wait')") == "true" }
        Kit.until("something is drawn", 30_000) { colours() > 20 }
        Kit.log("DRAWN after ${System.currentTimeMillis() - t0} ms"); Thread.sleep(500); Kit.shot("phone-1-empty")
        Kit.log("WEBVIEW " + js("return navigator.userAgent.match(/Chrome.[0-9]+/)[0]+' '+innerWidth+'x'+innerHeight+' oklch='+CSS.supports('color','oklch(0 0 0)')+' hl='+!!window.Highlight"))

        // a book opened from the phone's files
        ctx.startActivity(Intent(ctx, MainActivity::class.java).setAction(Intent.ACTION_VIEW).setDataAndType(share("מבוא לניצחון"), "application/epub+zip").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        Kit.until("the book opens", 40_000) { shown("player") && text("chTitle").contains("הקדמה") }
        val id = Store.list().first { it.title == "מבוא לניצחון" }.id
        assertEquals(8, Store.load(id)!!.chapters.size); assertTrue("cover or hue", Store.has(id))
        click("#voiceBtn"); Kit.until("voices found", 30_000) { js("return document.querySelectorAll('#voiceList .v').length").toInt() >= 3 }
        Kit.log("VOICES " + Store.voices); Thread.sleep(3000); Kit.shot("phone-2-settings"); assertEquals("yellow patches", 0, yellow())
        js("[...document.querySelectorAll('#voiceList .eng')].find(e=>e.textContent==='Test voice').nextSibling.querySelector('.go').click()"); Thread.sleep(500)
        assertEquals("the voice that was picked", Kit.VOICE, Store.voice); click("#voiceSheet [data-close]")

        // listening
        click("#chaptersBtn"); click("#chList li:nth-child(4) button")
        click(".c[data-i='3']"); Kit.until("reading") { text("chTitle").contains("בסיס האימונים") && ReaderService.stateJson.contains("\"playing\":true") }
        Kit.until("words are marked", 15_000) { js("return CSS.highlights?[...CSS.highlights.get('word')].join().length:9").toInt() > 0 }
        Kit.shot("phone-3-player"); assertEquals("yellow patches", 0, yellow())
        assertEquals("one seek bar", "1", js("return document.querySelectorAll('#player input[type=range]').length"))
        fun at() = Store.load(id)!!.let { b -> Store.getPos(id).split(",").map { it.toInt() }.let { (c, i) -> b.charsBefore(c, i, Store.getOff(id, c, i)) } }
        click("#play"); Kit.until("paused") { ReaderService.stateJson.contains("\"playing\":false") }
        val a = at(); click("#fwd15"); Kit.until("forward") { at() > a + 100 }; val f = at(); click("#back15"); Kit.until("back") { at() < f - 100 }
        click("#markBtn"); click("#play"); Kit.until("reading") { ReaderService.stateJson.contains("\"playing\":true") }
        click("#viewBtn"); Thread.sleep(500); Kit.shot("phone-4-cover"); click("#viewBtn")

        // leaving: back to the library, then out of the app; the book goes on
        Kit.inst.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
        Kit.until("library") { shown("hero") && text("heroKick") == "מתנגן עכשיו" }; Thread.sleep(500); Kit.shot("phone-5-library")
        Kit.shell("input keyevent HOME"); Thread.sleep(2500)
        val p = at(); Thread.sleep(6000); assertTrue("goes on in the background", at() > p + 30)
        Kit.shell("cmd statusbar expand-notifications"); Thread.sleep(2500); Kit.shot("phone-6-notification"); Kit.shell("cmd statusbar collapse")
        Kit.log("BUTTONS " + Kit.shell("dumpsys media_session").lines().filter { it.contains("edia button session") || it.contains("ast MediaButtonReceiver") }.joinToString("|"))
        Kit.shell("input keyevent 85"); Kit.until("headphone button pauses") { ReaderService.stateJson.contains("\"playing\":false") }
        Kit.shell("input keyevent 85"); Kit.until("and continues") { ReaderService.stateJson.contains("\"playing\":true") }

        // coming back shows where the reading got to
        ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        Kit.until("back in the app") { shown("hero") }; click("#heroOpen")
        Kit.until("same place on the screen") { js("return document.querySelector('.c.now').dataset.i").toInt() == Store.getPos(id).split(",")[1].toInt() }
        // the phone's dark theme
        Kit.shell("cmd uimode night yes"); Thread.sleep(2000); assertEquals("dark", js("return document.documentElement.dataset.theme")); Kit.shot("phone-7-dark")
        click("#sleepBtn"); Thread.sleep(500); Kit.shot("phone-8-sleep"); click("#sleepOpts button:nth-child(4)"); Kit.until("timer is set") { ReaderService.stateJson.contains("\"sleep\":\"time\"") }
        // the system throws the screen away and builds it again
        Kit.inst.runOnMainSync { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).first().recreate() }
        Kit.until("a new screen shows the book playing", 30_000) { shown("hero") && text("heroKick") == "מתנגן עכשיו" }
        click("#heroPlay"); Kit.until("paused from the library") { ReaderService.stateJson.contains("\"playing\":false") }
        Kit.shell("cmd uimode night no")
        assertTrue("marks are kept", Store.marks(id).contains("\"c\":3"))
        ctx.contentResolver.delete(MediaStore.Downloads.EXTERNAL_CONTENT_URI, null, null)
    }
}
