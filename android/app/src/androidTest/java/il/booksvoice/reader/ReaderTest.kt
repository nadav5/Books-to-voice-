package il.booksvoice.reader

import android.content.ComponentName
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaControllerCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.media.utils.MediaConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Drives the player exactly the way Android Auto does: through its media browser and media session. */
@RunWith(AndroidJUnit4::class)
class ReaderTest {
    private val inst = Kit.inst
    private val ctx = inst.targetContext
    private val id = "test.epub|1"
    private lateinit var browser: MediaBrowserCompat
    private lateinit var controller: MediaControllerCompat
    private val go get() = controller.transportControls
    private val st get() = controller.playbackState
    private val pos get() = Store.getPos(id).split(",").map { it.toInt() }

    private fun onMain(f: () -> Unit) = inst.runOnMainSync(f)
    private fun svc(f: (ReaderService) -> Unit) = onMain { f(ReaderService.instance!!) }
    private fun playing() = st.state == PlaybackStateCompat.STATE_PLAYING
    private fun waitPlaying() = Kit.until("playing") { playing() }
    private fun waitPaused() = Kit.until("paused") { st.state == PlaybackStateCompat.STATE_PAUSED }
    private fun duration() = controller.metadata.getLong(MediaMetadataCompat.METADATA_KEY_DURATION)
    private fun car(on: Boolean) { ReaderService.forceCar = on; svc { it.refreshCar() }; Thread.sleep(300) }

    @Before
    fun setUp() {
        Store.init(ctx)
        Store.delete(id)
        Kit.book(id)
        Store.carBar = "book"
        ReaderService.forceCar = false
        val connected = CountDownLatch(1)
        onMain {
            browser = MediaBrowserCompat(ctx, ComponentName(ctx, ReaderService::class.java),
                object : MediaBrowserCompat.ConnectionCallback() { override fun onConnected() { connected.countDown() } },
                Bundle().apply { putInt("androidx.media.MediaBrowserCompat.Extras.KEY_ROOT_CHILDREN_LIMIT", 4) })
            browser.connect()
        }
        assertTrue("the car could not connect", connected.await(20, TimeUnit.SECONDS))
        onMain { controller = MediaControllerCompat(ctx, browser.sessionToken) }
        svc { it.forget(id); it.refreshCar(); it.useVoice(Kit.VOICE); it.setSpeed(1f); it.setSleep("", 0) }
        Kit.book(id)
    }

    @After fun tearDown() { svc { it.pausePlayback() }; onMain { browser.disconnect() }; ReaderService.forceCar = null }

    private fun children(parent: String): List<MediaBrowserCompat.MediaItem> {
        val done = CountDownLatch(1); var out: List<MediaBrowserCompat.MediaItem> = emptyList()
        onMain { browser.subscribe(parent, object : MediaBrowserCompat.SubscriptionCallback() {
            override fun onChildrenLoaded(p: String, c: MutableList<MediaBrowserCompat.MediaItem>) { out = c; done.countDown() }
        }) }
        assertTrue("no answer for $parent", done.await(10, TimeUnit.SECONDS)); onMain { browser.unsubscribe(parent) }; return out
    }

    // ---------- what the car lists ----------

    @Test fun theCarGetsFourTabsAndEveryOneHasContent() {
        Store.savePos(id, 2, 5); Store.addHist(id, 1, 3, 0, "sleep"); Store.addMark(id, 4, 2, "סימנייה")
        val tabs = children(browser.root)
        assertEquals(listOf("המשך", "פרקים", "מקומות", "ספרים"), tabs.map { it.description.title })
        for (t in tabs) {
            assertTrue(t.isBrowsable); assertNotNull(t.description.iconUri)
            val p = t.description.iconUri!!.pathSegments
            assertNotNull("no icon", ctx.getDrawable(ctx.resources.getIdentifier(p[1], p[0], ctx.packageName)))
            assertTrue("empty tab ${t.description.title}", children(t.mediaId!!).isNotEmpty())
        }
        val chapters = children("t:chapters")
        assertEquals("two to continue with, then all eight", 10, chapters.size); assertEquals("כאן עצרת", chapters[0].description.subtitle); assertEquals("c:$id:2", chapters[0].mediaId)
        ctx.contentResolver.openInputStream(chapters[0].description.iconUri!!)!!.use { assertTrue(it.readBytes().size > 500) }
        val now = children("t:now").first { it.mediaId == "r:$id" }
        val done = now.description.extras!!.getDouble(MediaConstants.DESCRIPTION_EXTRAS_KEY_COMPLETION_PERCENTAGE)
        assertTrue("progress $done", done in .25..0.30)
        assertEquals(2, children("t:places").size)
        ctx.contentResolver.openInputStream(now.description.iconUri!!)!!.use { assertTrue("no cover", it.readBytes().size > 1000) }
    }

    @Test fun aBookOpensToItsChapters() {
        val list = children("b:$id"); assertEquals("r:$id", list[0].mediaId); assertEquals("c:$id:7", list.last().mediaId)
    }

    @Test fun pickingTheCurrentChapterContinuesInsteadOfRestarting() {
        Store.savePos(id, 1, 7); go.playFromMediaId("c:$id:1", null); waitPlaying(); go.pause(); waitPaused()
        assertEquals(listOf(1, 7), pos)
    }

    @Test fun chaptersAreAlsoTheQueue() {
        go.playFromMediaId("r:$id", null); waitPlaying()
        Kit.until("queue") { controller.queue?.size == 8 }
        go.skipToQueueItem(3); Kit.until("chapter 4") { pos == listOf(3, 0) && playing() }
        Kit.until("the car marks chapter 4", 3000) { st.activeQueueItemId == 3L }
    }

    @Test fun voiceRequestsFindTheRightPlace() {
        Store.savePos(id, 1, 7)
        go.playFromSearch("נגן פרק 5", null); Kit.until("chapter 5") { pos[0] == 4 && playing() }
        go.playFromSearch("לילה במדבר", null); Kit.until("chapter by name") { pos[0] == 5 }
        go.pause(); waitPaused(); val at = pos
        go.playFromSearch("", null); waitPlaying(); assertEquals("just play continues", at[0], pos[0])
    }

    // ---------- the progress bar ----------

    @Test fun inTheCarTheBarIsTheWholeBook() {
        Store.savePos(id, 0, 0); go.playFromMediaId("r:$id", null); waitPlaying()
        val chapter = duration(); car(true); val book = duration()
        assertTrue("whole book $book, chapter $chapter", book > chapter * 7)
        go.seekTo(book / 2); Kit.until("middle of the book") { pos[0] in 3..4 }
        assertTrue("bar is at ${st.position} of $book", Math.abs(st.position - book / 2) < 8000)
        assertTrue("still playing", playing())
        go.pause(); waitPaused()
        val back = JSONArray(Store.history(id)).getJSONObject(0)
        assertEquals("the place before the jump is kept", 0, back.getInt("c"))
        Store.carBar = "chapter"; car(true); assertTrue("one chapter when asked", duration() < book / 6)
    }

    @Test fun onThePhoneTheBarIsTheChapter() {
        Store.savePos(id, 3, 0); go.playFromMediaId("r:$id", null); waitPlaying(); go.pause(); waitPaused()
        go.seekTo(duration() / 2); Kit.until("middle of the chapter") { pos[0] == 3 && pos[1] in 10..13 }
        go.seekTo(duration() * 2); Kit.until("end of the chapter, not the next one") { pos == listOf(3, 23) }
    }

    // ---------- 15 seconds ----------

    @Test fun fifteenSecondsAreFifteenSeconds() {
        Store.savePos(id, 2, 6); go.playFromMediaId("r:$id", null); waitPlaying(); car(true); go.pause(); waitPaused()
        val a = st.position; go.sendCustomAction(ReaderService.FORWARD, null)
        Kit.until("moved") { st.position != a }; val f = st.position - a
        assertTrue("forward moved $f ms", f in 13_000..16_000)
        go.sendCustomAction(ReaderService.BACK, null); Kit.until("moved back") { st.position != a + f }
        assertTrue("and back to within a word", Math.abs(st.position - a) < 2000)
        Store.savePos(id, 2, 0); go.playFromMediaId("r:$id", null); waitPlaying()
        go.rewind(); Kit.until("back into the chapter before") { pos[0] == 1 && pos[1] >= 20 }; assertTrue(playing())
    }

    // ---------- navigation prompts and calls ----------

    private fun other(gain: Int): AudioFocusRequest = AudioFocusRequest.Builder(gain).setOnAudioFocusChangeListener({ }, android.os.Handler(ctx.mainLooper)).build()
    private val am get() = ctx.getSystemService(android.content.Context.AUDIO_SERVICE) as AudioManager

    @Test fun aNavigationPromptPausesAndThenTheBookGoesOn() {
        Store.savePos(id, 2, 5); go.playFromMediaId("r:$id", null); waitPlaying(); Thread.sleep(4000)
        val at = Store.info(id); val nav = other(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        am.requestAudioFocus(nav); waitPaused()
        assertTrue("must stay a foreground service, or Android will not let it continue", Kit.shell("dumpsys activity services il.booksvoice.reader").contains("isForeground=true"))
        Thread.sleep(2000); am.abandonAudioFocusRequest(nav); waitPlaying()
        assertEquals("same place", org.json.JSONObject(at).getInt("i"), pos[1])
    }

    @Test fun anotherPlayerStopsTheBookForGood() {
        go.playFromMediaId("r:$id", null); waitPlaying()
        val music = other(AudioManager.AUDIOFOCUS_GAIN); am.requestAudioFocus(music); waitPaused()
        am.abandonAudioFocusRequest(music); Thread.sleep(1500); assertTrue("must not start by itself", !playing())
    }

    // ---------- the saved place ----------

    @Test fun resumeStartsJustBeforeTheLastWordHeard() {
        val text = "one two three four five six seven eight nine ten eleven twelve"
        assertEquals(0, resumeAt(text, 0))
        val at = resumeAt(text, text.indexOf("eleven"))
        assertTrue(at > 0 && at < text.indexOf("eleven")); assertEquals(' ', text[at - 1])
    }

    @Test fun speakingSavesTheExactPlace() {
        Store.savePos(id, 0, 0); go.playFromMediaId("r:$id", null)
        Kit.until("second sentence", 30_000) { pos[1] >= 1 }; Thread.sleep(3000); go.pause(); waitPaused()
        val (c, i) = pos; val off = Store.getOff(id, c, i)
        Kit.log("SPEECH chunk=$i offset=$off"); assertTrue("the word is saved too", off > 0)
        go.play(); waitPlaying(); Thread.sleep(700); go.pause(); waitPaused()
        val now = Store.getOff(id, c, i)
        assertEquals(i, pos[1]); assertTrue("resumed at $now after $off", now in (off - 45)..(off + 40))
    }

    @Test fun chaptersFollowEachOther() {
        Store.savePos(id, 1, 23); go.playFromMediaId("r:$id", null)
        Kit.until("next chapter", 30_000) { pos[0] == 2 && playing() }
        Kit.until("the title of the new chapter", 3000) { controller.metadata.getString(MediaMetadataCompat.METADATA_KEY_TITLE).startsWith("3.") }
    }

    // ---------- night ----------

    @Test fun theSleepTimerFinishesTheSentence() {
        Store.savePos(id, 3, 2); go.playFromMediaId("r:$id", null); waitPlaying()
        svc { it.setSleep("time", 1) }; Kit.until("asleep", 90_000) { !playing() }
        assertEquals("stopped between sentences", 0, Store.getOff(id, pos[0], pos[1]))
        assertTrue("the place where the timer was set is kept", Store.history(id).contains("\"why\":\"sleep\""))
    }

    @Test fun sleepAtTheEndOfTheChapter() {
        Store.savePos(id, 3, 23); go.playFromMediaId("r:$id", null); waitPlaying()
        svc { it.setSleep("chapter", 0) }; Kit.until("asleep", 30_000) { !playing() }
        assertEquals("ready at the next chapter", listOf(4, 0), pos)
    }

    // ---------- when things go wrong ----------

    @Test fun aVoiceThatLostTheInternetIsReplaced() {
        Kit.book(id, mark = "NETFAIL "); svc { it.useVoice(Kit.NET_VOICE) }
        Store.savePos(id, 2, 2); go.playFromMediaId("r:$id", null)
        Kit.until("went past the failure", 45_000) { pos[1] >= 4 && playing() }
    }

    @Test fun aCrashedEngineIsStartedAgain() {
        Kit.book(id, mark = "CRASH "); Store.savePos(id, 2, 2); go.playFromMediaId("r:$id", null)
        Kit.until("went on after the crash", 90_000) { pos[1] >= 4 && playing() }
    }

    @Test fun aSpeechEngineThatDoesNotStartAtFirst() {
        svc { it.useVoice(""); SystemSpeech.refusals = 2; it.useVoice(Kit.VOICE) }
        go.playFromMediaId("r:$id", null); waitPlaying()
        // and one that is gone for a while: the button works again as soon as the engine does
        go.pause(); waitPaused(); svc { it.useVoice(""); SystemSpeech.refusals = 1000; it.useVoice(Kit.VOICE) }
        go.play(); Kit.until("says that it cannot read", 30_000) { controller.playbackState.state == PlaybackStateCompat.STATE_ERROR }
        SystemSpeech.refusals = 0; svc { it.useVoice(Kit.VOICE) }; go.play(); waitPlaying()
    }

    @Test fun theSpeedButtonGoesRound() {
        go.playFromMediaId("r:$id", null); waitPlaying(); val slow = duration()
        go.sendCustomAction(ReaderService.SPEED, null); Kit.until("faster") { duration() < slow }
        assertEquals(1.1f, Store.rate); assertTrue(playing())
        repeat(5) { go.sendCustomAction(ReaderService.SPEED, null); Thread.sleep(400) }; assertEquals(.75f, Store.rate)
    }

    @Test fun footnoteMarksAreNotReadAndNothingMoves() {
        for ((a, b) in listOf("הוא הלך.12 ואז" to "הוא הלך.   ואז", "ראה [3] שם" to "ראה     שם", "בשנת 1948 קמה" to "בשנת 1948 קמה")) {
            assertEquals(b, speakable(a)); assertEquals(a.length, speakable(a).length)
        }
    }
}
