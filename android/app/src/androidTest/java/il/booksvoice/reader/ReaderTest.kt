package il.booksvoice.reader

import android.content.ComponentName
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaControllerCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Drives the player the way Android Auto does: through the media browser and session. */
@RunWith(AndroidJUnit4::class)
class ReaderTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val id = "test.epub|1"
    private val line = "This is one reasonably long sentence of the test book, spoken by the engine one word at a time."
    private lateinit var controller: MediaControllerCompat

    @Before
    fun setUp() {
        Store.init(ctx)
        val chapters = JSONArray()
        for (c in 1..3) chapters.put(
            JSONObject().put("title", "Chapter $c").put("chunks", JSONArray(List(20) { "$it. $line" }))
        )
        Store.save(id, JSONObject().put("title", "Test").put("author", "A").put("chapters", chapters).toString())
        val connected = CountDownLatch(1)
        lateinit var browser: MediaBrowserCompat
        inst.runOnMainSync {
            browser = MediaBrowserCompat(ctx, ComponentName(ctx, ReaderService::class.java),
                object : MediaBrowserCompat.ConnectionCallback() {
                    override fun onConnected() { connected.countDown() }
                }, null)
            browser.connect()
        }
        assertTrue("the car could not connect", connected.await(20, TimeUnit.SECONDS))
        inst.runOnMainSync { controller = MediaControllerCompat(ctx, browser.sessionToken) }
        controller.transportControls.pause()
        pause()
    }

    private fun pause(ms: Long = 1500) = Thread.sleep(ms)

    @Test
    fun pickingTheCurrentChapterContinuesInsteadOfRestarting() {
        Store.savePos(id, 1, 7)
        controller.transportControls.playFromMediaId("c:$id:1", null)
        pause(400)
        controller.transportControls.pause()
        pause()
        val (c, i) = Store.getPos(id).split(",").map { it.toInt() }
        assertEquals(1, c)
        assertTrue("went back to chunk $i", i >= 7)
    }

    @Test
    fun theCarProgressBarCanBeDragged() {
        Store.savePos(id, 0, 0)
        controller.transportControls.playFromMediaId("r:$id", null)
        pause()
        controller.transportControls.pause()
        pause()
        assertNotEquals(0L, controller.playbackState.actions and PlaybackStateCompat.ACTION_SEEK_TO)
        val duration = controller.metadata.getLong(MediaMetadataCompat.METADATA_KEY_DURATION)
        controller.transportControls.seekTo(duration / 2)
        pause()
        val i = Store.getPos(id).split(",")[1].toInt()
        assertTrue("landed on chunk $i", i in 8..11)
    }

    @Test
    fun resumeStartsJustBeforeTheLastWordHeard() {
        val text = "one two three four five six seven eight nine ten eleven twelve"
        assertEquals(0, resumeAt(text, 0))
        val at = resumeAt(text, text.indexOf("eleven"))
        assertTrue(at > 0 && at < text.indexOf("eleven"))
        assertEquals(' ', text[at - 1])
    }

    /** Needs a working speech engine; on an image without one it only logs. */
    @Test
    fun speakingSavesTheExactPlace() {
        Store.savePos(id, 0, 0)
        controller.transportControls.playFromMediaId("r:$id", null)
        pause(20_000)
        controller.transportControls.pause()
        pause()
        val (c, i) = Store.getPos(id).split(",").map { it.toInt() }
        val off = Store.getOff(id, c, i)
        Log.i("ReaderTest", "SPEECH chunk=$i offset=$off state=${controller.playbackState.state}")
        if (i == 0 && off == 0) return
        controller.transportControls.play()
        pause(500)
        controller.transportControls.pause()
        pause()
        assertTrue("resume moved backwards", Store.getPos(id).split(",")[1].toInt() >= i)
    }
}
