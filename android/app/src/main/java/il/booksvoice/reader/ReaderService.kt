package il.booksvoice.reader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaDescriptionCompat
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.car.app.connection.CarConnection
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Observer
import androidx.media.MediaBrowserServiceCompat
import androidx.media.app.NotificationCompat.MediaStyle
import androidx.media.session.MediaButtonReceiver
import androidx.media.utils.MediaConstants
import org.json.JSONObject

/**
 * Reads books aloud from a foreground service, so it keeps going with the screen off, and exposes a
 * media browser + session so the car, headphones and the lock screen can list and control it.
 * All state lives on the main thread.
 */
class ReaderService : MediaBrowserServiceCompat(), Speech.Listener {

    companion object {
        @Volatile var instance: ReaderService? = null
        @Volatile var sink: ((String) -> Unit)? = null
        /** What is playing right now, for a screen that has just been opened. */
        @Volatile var stateJson: String = ""
        /** Tests set this to see what a connected car would see. */
        @Volatile var forceCar: Boolean? = null
        private val pending = ArrayList<(ReaderService) -> Unit>()
        private const val CHANNEL = "reader"
        private const val NOTIF_ID = 1
        private const val GO_ON = "goOn"
        private const val RECENT_MS = 3 * 60_000L
        const val BACK = "back15"
        const val FORWARD = "fwd15"
        const val SPEED = "speed"
        val SPEEDS = listOf(0.75f, 0.9f, 1f, 1.1f, 1.25f, 1.5f, 1.75f, 2f)

        fun run(ctx: Context, f: (ReaderService) -> Unit) {
            val s = instance
            if (s != null) { s.handler.post { f(s) }; return }
            synchronized(pending) { pending.add(f) }
            try { ctx.applicationContext.startService(Intent(ctx.applicationContext, ReaderService::class.java)) }
            catch (e: Exception) {}
        }
    }

    val handler = Handler(Looper.getMainLooper())
    private lateinit var session: MediaSessionCompat
    private var speech: Speech? = null
    private var wantPlay = false

    private var book: Book? = null
    private var chap = 0
    private var idx = 0
    private var off = 0          // characters of passage idx already spoken
    private var exact = false    // start at off itself (after a jump), not a few words before it (after a pause)
    private var offSaved = 0L
    private var playing = false
    private var rate = 1f
    private var voiceId = ""
    private var cps = 14f
    private var gen = 0
    private var queued = -1
    private var startedAt = 0L   // when the current passage began, if it was heard from its first character
    private var playedSince = 0L // when this stretch of listening began

    private var sleepMode = ""
    private var sleepAt = 0L
    private var stopAfterPassage = false

    private var resumeOnFocus = false
    private var foreground = false
    private var fails = 0
    private var offlineUntil = 0L
    private var inCar = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var focusReq: AudioFocusRequest? = null
    private var art: Bitmap? = null
    private var artFor = ""
    private var shownMeta = ""
    private var problem: String? = null

    private val sleepRun = Runnable {
        // Finish the sentence instead of cutting it in the middle, but never keep going for long.
        stopAfterPassage = true
        if (!playing) sleepNow() else handler.postDelayed(sleepForce, 25_000)
    }
    private val sleepForce = Runnable { if (stopAfterPassage) sleepNow() }
    private val watchdog = Runnable { if (playing) speechFailed(false) }
    private val settle = Runnable { if (!playing && !wantPlay && !resumeOnFocus) leaveForeground() }
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) { if (playing || resumeOnFocus) pausePlayback() }
    }
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> if (playing || resumeOnFocus) pausePlayback()
            // A navigation prompt asks other apps to "duck". Two voices at once cannot be followed, so wait instead.
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK ->
                if (playing) pausePlayback(waiting = true)
            AudioManager.AUDIOFOCUS_GAIN -> if (resumeOnFocus) { resumeOnFocus = false; startSpeaking() }
        }
    }
    private lateinit var carType: CarConnection
    private val carWatch = Observer<Int> { t -> setCar(t != CarConnection.CONNECTION_TYPE_NOT_CONNECTED) }

    // ---------- lifecycle ----------

    override fun onCreate() {
        super.onCreate()
        Store.init(this)
        rate = Store.rate; voiceId = Store.voice // so a start from the car sounds like the last one
        cps = Store.cps(voiceId)
        instance = this
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (android.os.Build.VERSION.SDK_INT >= 26)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "הקראה", NotificationManager.IMPORTANCE_LOW))

        session = MediaSessionCompat(this, "BooksToVoice").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() { if (book == null) resumeLast(); if (book != null) startSpeaking() else noBooks() }
                override fun onPause() { pausePlayback() }
                override fun onStop() { pausePlayback(); leaveForeground(remove = true) }
                override fun onSkipToNext() { ensureBook(); skipChapter(1) }
                override fun onSkipToPrevious() { ensureBook(); skipChapter(-1) }
                override fun onFastForward() { ensureBook(); skipSeconds(15) }
                override fun onRewind() { ensureBook(); skipSeconds(-15) }
                override fun onSeekTo(pos: Long) { ensureBook(); seekToMs(pos) }
                override fun onSkipToQueueItem(id: Long) { ensureBook(); jump(Spot(id.toInt(), 0, 0)); if (!playing) startSpeaking() }
                override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) { playFromMediaId(mediaId) }
                override fun onPlayFromSearch(query: String?, extras: Bundle?) { playFromSearch(query ?: "") }
                override fun onCustomAction(action: String?, extras: Bundle?) {
                    ensureBook()
                    when (action) {
                        BACK -> skipSeconds(-15)
                        FORWARD -> skipSeconds(15)
                        SPEED -> setSpeed(SPEEDS.firstOrNull { it > rate + .01f } ?: SPEEDS.first())
                    }
                }
            })
            setSessionActivity(openAppIntent())
            isActive = true
        }
        sessionToken = session.sessionToken
        updateSession()

        ContextCompat.registerReceiver(this, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_EXPORTED)
        carType = CarConnection(this)
        carType.type.observeForever(carWatch)
        openSpeech()
        val todo: List<(ReaderService) -> Unit>
        synchronized(pending) { todo = ArrayList(pending); pending.clear() }
        todo.forEach { f -> handler.post { f(this) } }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A headphone or notification button starts us as a foreground service: Android kills the app
        // if the notification does not appear, whatever the button was and even while speech is loading.
        if (intent?.action == Intent.ACTION_MEDIA_BUTTON) {
            if (book == null) resumeLast()
            enterForeground()
            handler.removeCallbacks(settle); handler.postDelayed(settle, 3000)
        }
        // Whoever asked us to read hung up before this start arrived, and the one who was reading is gone with them.
        if (intent?.hasExtra(GO_ON) == true && book == null) {
            resumeLast(); enterForeground()
            if (intent.getBooleanExtra(GO_ON, false) && book != null) startSpeaking() else handler.post(settle)
        }
        // No intent: the system closed the whole app and has now started us again.
        if (intent == null && book == null && !goOnAfterKill()) { stopSelf(startId); return START_NOT_STICKY }
        MediaButtonReceiver.handleIntent(session, intent)
        return START_STICKY
    }

    /**
     * Android may close the app in the middle of a sentence through no fault of ours, for instance when Google Play
     * services update themselves. The book then goes on by itself, but only at once: it must never start talking later.
     */
    private fun goOnAfterKill(): Boolean {
        val now = System.currentTimeMillis()
        if (now - Store.readingAt !in 0..RECENT_MS) return false
        val (mode, at) = Store.sleep.split("|").let { it[0] to (it.getOrNull(1)?.toLongOrNull() ?: 0) }
        if (mode == "time" && at <= now) return false
        resumeLast()
        if (book == null) return false
        sleepMode = mode; sleepAt = at
        if (mode == "time") handler.postDelayed(sleepRun, at - now)
        android.util.Log.i("Reader", "closed by the system while reading, going on")
        enterForeground(); startSpeaking()
        return true
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!playing && !resumeOnFocus && !wantPlay) { leaveForeground(remove = true); stopSelf() }
    }

    override fun onDestroy() {
        save()
        instance = null
        stateJson = ""
        handler.removeCallbacksAndMessages(null)
        try { unregisterReceiver(noisy) } catch (e: Exception) {}
        carType.type.removeObserver(carWatch)
        speech?.shutdown()
        releaseWake()
        session.isActive = false
        session.release()
        super.onDestroy()
    }

    private fun setCar(on: Boolean) { val v = forceCar ?: on; if (v != inCar) { inCar = v; updateSession() } }
    fun refreshCar() { inCar = forceCar ?: false; shownMeta = ""; updateSession() }
    private val wholeBook get() = inCar && Store.carBar == "book"

    // ---------- the car's lists ----------

    override fun onGetRoot(clientPackageName: String, clientUid: Int, rootHints: Bundle?): BrowserRoot {
        if (rootHints?.getBoolean(BrowserRoot.EXTRA_RECENT) == true)
            return BrowserRoot("recent", Bundle().apply { putBoolean(BrowserRoot.EXTRA_RECENT, true) })
        return BrowserRoot("root", Bundle().apply {
            putBoolean(MediaConstants.BROWSER_SERVICE_EXTRAS_KEY_SEARCH_SUPPORTED, true)
            putInt(MediaConstants.DESCRIPTION_EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, MediaConstants.DESCRIPTION_EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM)
            putInt(MediaConstants.DESCRIPTION_EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, MediaConstants.DESCRIPTION_EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM)
        })
    }

    override fun onLoadChildren(parentId: String, result: Result<MutableList<MediaBrowserCompat.MediaItem>>) {
        val books = Store.listByRecent()
        val out = ArrayList<MediaBrowserCompat.MediaItem>()
        when {
            parentId == "recent" -> books.firstOrNull { Store.fraction(it.id) >= 0 }?.let { out.add(bookItem(it)) }
            // The car shows at most four tabs, so the books themselves cannot be the first level.
            parentId == "root" -> if (books.isNotEmpty()) {
                out.add(tab("t:now", "המשך", R.drawable.ic_tab_now, grid = true))
                out.add(tab("t:chapters", "פרקים", R.drawable.ic_tab_chapters))
                out.add(tab("t:places", "מקומות", R.drawable.ic_tab_places))
                out.add(tab("t:books", "ספרים", R.drawable.ic_tab_books, grid = true))
            }
            parentId == "t:now" -> books.filter { Store.fraction(it.id) >= 0 }.ifEmpty { books }.take(12).forEach { out.add(bookItem(it)) }
            parentId == "t:books" -> books.forEach { out.add(bookItem(it, browse = true)) }
            parentId == "t:chapters" -> currentMeta(books)?.let { m -> chapterItems(m, out) }
            parentId == "t:places" -> currentMeta(books)?.let { m -> placeItems(m, out) }
            parentId.startsWith("b:") -> books.firstOrNull { it.id == parentId.substring(2) }?.let { m ->
                out.add(item("r:${m.id}", "המשך מהמקום האחרון", m.title, false, icon = Covers.uri(m.id)))
                chapterItems(m, out)
            }
        }
        result.sendResult(out)
    }

    override fun onSearch(query: String, extras: Bundle?, result: Result<MutableList<MediaBrowserCompat.MediaItem>>) {
        val q = query.trim()
        val out = ArrayList<MediaBrowserCompat.MediaItem>()
        val books = Store.listByRecent()
        books.filter { it.title.contains(q, true) || it.author.contains(q, true) }.forEach { out.add(bookItem(it)) }
        currentMeta(books)?.let { m ->
            m.titles.forEachIndexed { i, t -> if (t.contains(q, true) && out.size < 30) out.add(item("c:${m.id}:$i", chapterName(t, i), m.title, false)) }
        }
        result.sendResult(out)
    }

    private fun currentMeta(books: List<Meta>): Meta? { val id = book?.id ?: Store.last(); return books.firstOrNull { it.id == id } ?: books.firstOrNull() }
    private fun chapterName(t: String, i: Int) = t.ifBlank { "פרק ${i + 1}" }

    private fun item(id: String, title: String, sub: String, browse: Boolean, icon: Uri? = null, extras: Bundle? = null) =
        MediaBrowserCompat.MediaItem(
            MediaDescriptionCompat.Builder().setMediaId(id).setTitle(title).setSubtitle(sub).setIconUri(icon).setExtras(extras).build(),
            if (browse) MediaBrowserCompat.MediaItem.FLAG_BROWSABLE else MediaBrowserCompat.MediaItem.FLAG_PLAYABLE
        )

    private fun tab(id: String, title: String, icon: Int, grid: Boolean = false) = item(id, title, "", true,
        Uri.Builder().scheme(ContentResolver.SCHEME_ANDROID_RESOURCE).authority(resources.getResourcePackageName(icon))
            .appendPath(resources.getResourceTypeName(icon)).appendPath(resources.getResourceEntryName(icon)).build(),
        Bundle().apply {
            val style = if (grid) MediaConstants.DESCRIPTION_EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM else MediaConstants.DESCRIPTION_EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
            putInt(MediaConstants.DESCRIPTION_EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, style)
            putInt(MediaConstants.DESCRIPTION_EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, style)
        })

    private fun done(fraction: Double) = Bundle().apply {
        putInt(MediaConstants.DESCRIPTION_EXTRAS_KEY_COMPLETION_STATUS, when {
            fraction < 0 -> MediaConstants.DESCRIPTION_EXTRAS_VALUE_COMPLETION_STATUS_NOT_PLAYED
            fraction > .995 -> MediaConstants.DESCRIPTION_EXTRAS_VALUE_COMPLETION_STATUS_FULLY_PLAYED
            else -> MediaConstants.DESCRIPTION_EXTRAS_VALUE_COMPLETION_STATUS_PARTIALLY_PLAYED
        })
        if (fraction >= 0) putDouble(MediaConstants.DESCRIPTION_EXTRAS_KEY_COMPLETION_PERCENTAGE, fraction)
    }

    private fun bookItem(m: Meta, browse: Boolean = false): MediaBrowserCompat.MediaItem {
        val f = Store.fraction(m.id)
        val c = Store.getPos(m.id).substringBefore(',').toIntOrNull() ?: 0
        val sub = if (f < 0) m.author.ifBlank { "${m.titles.size} פרקים" } else "${(f * 100).toInt()}% · פרק ${c + 1} מתוך ${m.titles.size}"
        return item((if (browse) "b:" else "r:") + m.id, m.title, sub, browse, Covers.uri(m.id), done(f))
    }

    /** The chapter you are in comes first: nobody should scroll through forty chapters while driving. */
    private fun chapterItems(m: Meta, out: ArrayList<MediaBrowserCompat.MediaItem>) {
        val now = Store.getPos(m.id).substringBefore(',').toIntOrNull() ?: -1
        fun add(i: Int, group: String) {
            val x = done(if (i < now) 1.0 else if (i == now) .5 else -1.0)
            x.putString(MediaConstants.DESCRIPTION_EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, group)
            out.add(item("c:${m.id}:$i", chapterName(m.titles[i], i), if (i == now) "כאן עצרת" else "פרק ${i + 1}", false, Covers.number(m.id, i + 1), x))
        }
        if (now in m.titles.indices) for (i in now..minOf(now + 1, m.titles.size - 1)) add(i, "ממשיכים מכאן")
        for (i in m.titles.indices.take(400)) add(i, "כל הפרקים")
    }

    private fun placeItems(m: Meta, out: ArrayList<MediaBrowserCompat.MediaItem>) {
        fun add(json: String, group: String, sub: (JSONObject) -> String) {
            val a = org.json.JSONArray(json)
            for (k in 0 until minOf(a.length(), 15)) {
                val o = a.getJSONObject(k)
                val c = o.getInt("c")
                out.add(item("p:${m.id}:$c:${o.getInt("i")}", chapterName(m.titles.getOrElse(c) { "" }, c), sub(o), false, Covers.number(m.id, c + 1), Bundle().apply {
                    putString(MediaConstants.DESCRIPTION_EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, group)
                }))
            }
        }
        val time = java.text.SimpleDateFormat("d.M HH:mm", java.util.Locale.ROOT)
        add(Store.history(m.id), "מקומות אחרונים") { o ->
            time.format(java.util.Date(o.getLong("t"))) + " · " + when (o.getString("why")) {
                "sleep" -> "הפעלת טיימר השינה"; "jump" -> "לפני קפיצה"; else -> "עצירה"
            }
        }
        add(Store.marks(m.id), "סימניות") { it.optString("x") }
    }

    fun libraryChanged() { for (t in listOf("root", "t:now", "t:books", "t:chapters", "t:places")) notifyChildrenChanged(t) }

    private fun playFromMediaId(mediaId: String?) {
        val id = mediaId ?: return
        when {
            id.startsWith("r:") || id.startsWith("b:") -> openBook(id.substring(2), null)
            id.startsWith("c:") -> {
                val bid = id.substring(2).substringBeforeLast(':')
                val c = id.substringAfterLast(':').toIntOrNull() ?: return
                // Picking the chapter you are already in continues it rather than starting it over.
                if (Store.getPos(bid).substringBefore(',') == c.toString()) openBook(bid, null)
                else { Store.noteJump(bid, c, 0); openBook(bid, Spot(c, 0, 0)) }
            }
            id.startsWith("p:") -> {
                val i = id.substringAfterLast(':').toIntOrNull() ?: return
                val rest = id.substring(2).substringBeforeLast(':')
                val c = rest.substringAfterLast(':').toIntOrNull() ?: return
                val bid = rest.substringBeforeLast(':')
                Store.noteJump(bid, c, i); openBook(bid, Spot(c, i, 0))
            }
            else -> return
        }
        if (book != null) startSpeaking()
    }

    /** "play <book>", "chapter 7", or just "play". */
    private fun playFromSearch(query: String) {
        val q = query.trim()
        val books = Store.listByRecent()
        val n = Regex("""פרק\s+(?:מספר\s+)?(\d{1,3})|chapter\s+(\d{1,3})""", RegexOption.IGNORE_CASE).find(q)
            ?.let { it.groupValues[1].ifEmpty { it.groupValues[2] }.toInt() - 1 }
        val hit = if (q.isEmpty()) null else books.firstOrNull { it.title.isNotBlank() && (it.title.contains(q, true) || q.contains(it.title, true)) }
            ?: books.firstOrNull { it.author.isNotBlank() && (it.author.contains(q, true) || q.contains(it.author, true)) }
        val m = hit ?: currentMeta(books)
        val named = if (hit == null && n == null && q.length > 2) m?.titles?.indexOfFirst { it.contains(q, true) } ?: -1 else -1
        val c = n ?: named
        if (m != null && c in m.titles.indices) { Store.noteJump(m.id, c, 0); openBook(m.id, Spot(c, 0, 0)) }
        else if (m != null) openBook(m.id, null)
        if (book != null) startSpeaking() else noBooks()
    }

    private fun noBooks() {
        problem = "עדיין אין ספרים. מוסיפים ספר באפליקציה בטלפון."
        updateSession(); problem = null
    }

    // ---------- commands (main thread) ----------

    /** Loads a book; with no spot, continues from the saved position. */
    private fun openBook(id: String, at: Spot?) {
        val b = if (book?.id == id) book else Store.load(id)
        if (b == null || b.chapters.isEmpty()) { emitToast("הספר לא נמצא."); return }
        val other = book?.id != id
        if (other) { if (playing) pausePlayback(); fails = 0 }
        book = b
        if (at != null) { chap = at.chap; idx = at.idx; off = at.off; exact = true; clamp() }
        else {
            val p = Store.getPos(id).split(",").mapNotNull { it.toIntOrNull() }
            chap = p.getOrElse(0) { 0 }; idx = p.getOrElse(1) { 0 }
            clamp()
            off = Store.getOff(b.id, chap, idx); exact = false
        }
        save()
        if (other) { setQueue(b); notifyChildrenChanged("t:chapters"); notifyChildrenChanged("t:places") }
    }

    private fun setQueue(b: Book) {
        session.setQueueTitle(b.title)
        session.setQueue(b.chapters.take(400).mapIndexed { i, c ->
            MediaSessionCompat.QueueItem(MediaDescriptionCompat.Builder().setMediaId("c:${b.id}:$i")
                .setTitle(chapterName(c.title, i)).setSubtitle("פרק ${i + 1}").build(), i.toLong())
        })
    }

    /** The book is being deleted. */
    fun forget(id: String) {
        if (book?.id != id) return
        pausePlayback(); leaveForeground(remove = true)
        book = null; stateJson = ""; shownMeta = ""
        session.setQueue(null); session.setMetadata(null)
        Store.delete(id) // the pause above has just saved a position for it
        updateSession()
    }

    private fun ensureBook() { if (book == null) resumeLast() }
    private fun resumeLast() { Store.last()?.let { openBook(it, null) } }
    private fun save() { book?.let { Store.savePos(it.id, chap, idx, off) } }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun clamp() {
        val b = book ?: return
        chap = chap.coerceIn(0, b.chapters.size - 1)
        idx = idx.coerceIn(0, maxOf(0, b.chapters[chap].chunks.size - 1))
        off = off.coerceIn(0, maxOf(0, (b.chapters[chap].chunks.getOrNull(idx)?.length ?: 1) - 1))
    }

    /** [fresh] = from the start of that passage; otherwise from the exact word if it is the saved passage. */
    fun playAt(id: String, c: Int, i: Int, r: Float, voice: String, fresh: Boolean) {
        rate = r; Store.rate = r
        useVoice(voice)
        val same = Store.getPos(id) == "$c,$i"
        if (!same) Store.noteJump(id, c, i)
        openBook(id, if (same && !fresh) null else Spot(c, i, 0))
        if (book != null) startSpeaking()
    }

    /** The UI saved a new position while we are idle: keep our copy in step. */
    fun externalPos(id: String, c: Int, i: Int) {
        if (!playing && book?.id == id) { chap = c; idx = i; off = 0; exact = true; clamp(); updateSession() }
    }

    fun skipIn(id: String, c: Int, i: Int, sec: Int) {
        if (book?.id != id) openBook(id, if (Store.getPos(id) == "$c,$i") null else Spot(c, i, 0))
        skipSeconds(sec)
    }

    fun setSpeed(r: Float) {
        if (r == rate) return
        rate = r; Store.rate = r
        emit(JSONObject().put("t", "rate").put("r", r.toDouble()))
        if (playing) { exact = true; startSpeaking() } else publish(true)
    }

    fun useVoice(id: String) {
        if (id == voiceId) return
        val engine = engineOf(voiceId)
        voiceId = id; Store.voice = id; cps = Store.cps(id); offlineUntil = 0; fails = 0
        if (engineOf(id) != engine) { openTries = 0; openSpeech() }
    }

    fun changeVoice(id: String) { useVoice(id); if (playing) { exact = true; startSpeaking() } }

    fun setSleep(mode: String, minutes: Int) {
        handler.removeCallbacks(sleepRun); handler.removeCallbacks(sleepForce)
        stopAfterPassage = false
        sleepMode = mode; sleepAt = 0
        if (mode == "time" && minutes > 0) {
            sleepAt = System.currentTimeMillis() + minutes * 60_000L
            handler.postDelayed(sleepRun, minutes * 60_000L)
        }
        Store.sleep = "$sleepMode|$sleepAt"
        // So the listener can go back to where they were still awake.
        if (mode.isNotEmpty()) book?.let { Store.addHist(it.id, chap, idx, off, "sleep") }
        publish(false)
    }

    private fun sleepNow() {
        handler.removeCallbacks(sleepRun); handler.removeCallbacks(sleepForce)
        stopAfterPassage = false; sleepMode = ""; sleepAt = 0; Store.sleep = "|0"
        emit(JSONObject().put("t", "sleepEnd"))
        pausePlayback()
    }

    private var tester: Speech? = null
    fun stopTest() { tester?.shutdown(); tester = null }
    /** Plays a sample of a voice without touching the voice the book is read in. */
    fun testVoice(id: String, r: Float) {
        if (playing || resumeOnFocus) pausePlayback()
        tester?.shutdown()
        var sp: SystemSpeech? = null
        sp = SystemSpeech(applicationContext, engineOf(id), handler, object : Speech.Listener {
            override fun onStart(id: String) {}
            override fun onRange(id: String, start: Int, end: Int) {}
            override fun onDone(id: String) { emit(JSONObject().put("t", "testEnd")); if (tester === sp) { sp?.shutdown(); tester = null } }
            override fun onError(id: String, network: Boolean) {
                emit(JSONObject().put("t", "testEnd"))
                emitToast(if (network) "לקול הזה דרוש אינטרנט." else "הקול הזה לא זמין כרגע.")
            }
        }) { ok ->
            if (!ok) { emit(JSONObject().put("t", "testEnd")); emitToast("הקול הזה לא זמין כרגע.") }
            else sp?.let { it.applyVoice(nameOf(id), false); it.setRate(r); it.enqueue(SAMPLE, "test") }
        }
        tester = sp
    }

    private fun skipChapter(d: Int) {
        val b = book ?: return
        val into = b.charsBefore(chap, idx, off) - b.charsBefore(chap)
        if (d < 0 && (into > 15 * cps * rate || chap == 0)) jump(Spot(chap, 0, 0))
        else if (chap + d in b.chapters.indices) jump(Spot(chap + d, 0, 0))
    }

    private fun skipSeconds(sec: Int) {
        val b = book ?: return
        jump(b.spotAt(b.charsBefore(chap, idx, off) + (sec * cps * rate).toInt()))
    }

    private fun jump(s: Spot) {
        val b = book ?: return
        Store.noteJump(b.id, s.chap, s.idx)
        chap = s.chap; idx = s.idx; off = s.off; exact = true
        clamp(); save()
        if (playing) startSpeaking() else publish(true)
    }

    /** Characters as time, the way the progress bar counts: estimated listening time at the current speed. */
    private fun msOf(chars: Int): Long = (chars * 1000L / (cps * rate)).toLong()

    private fun seekToMs(ms: Long) {
        val b = book ?: return
        val chars = (ms / 1000.0 * cps * rate).toInt()
        jump(if (wholeBook) b.spotAt(chars)
        else b.spotAt((b.charsBefore(chap) + chars).coerceAtMost(b.charsBefore(chap) + maxOf(0, b.chapters[chap].length - 1))))
    }

    // ---------- speech ----------

    private fun engineOf(id: String): String? = if (id.contains('/')) id.substringBefore('/') else null
    private fun nameOf(id: String): String = id.substringAfter('/')

    private var openTries = 0
    private var speechDead = false

    /** An engine may refuse at first, for instance when it was closed a moment ago, so it gets a few more chances. */
    private fun openSpeech() {
        speech?.shutdown()
        speechDead = false
        var mine: SystemSpeech? = null
        mine = SystemSpeech(applicationContext, engineOf(voiceId), handler, this) { ok ->
            if (speech !== mine) return@SystemSpeech
            if (!ok) {
                android.util.Log.w("Reader", "speech engine did not start: ${engineOf(voiceId)}, try $openTries")
                if (openTries < 3) { openTries++; handler.postDelayed({ if (speech === mine) openSpeech() }, 700L * openTries); return@SystemSpeech }
                openTries = 0
                if (engineOf(voiceId) != null) { voiceId = ""; openSpeech(); return@SystemSpeech } // that engine was removed
                problem = "לא נמצא מנוע הקראה במכשיר."
                speechDead = true
                emitToast(problem!!); wantPlay = false; publish(true)
                return@SystemSpeech
            }
            openTries = 0
            if (wantPlay) { wantPlay = false; startSpeaking() }
        }
        speech = mine
    }

    private fun startSpeaking() {
        val b = book ?: return
        val t = speech
        problem = null
        if (t == null || !t.ready) { wantPlay = true; if (t == null || speechDead) openSpeech(); publish(true); return }
        clamp()
        if (b.chapters[chap].chunks.isEmpty()) { chapterEnded(); return }
        if (!requestFocus()) { emitToast("אי אפשר להקריא בזמן שיחה."); wantPlay = false; publish(true); return }
        acquireWake()
        if (!playing) { playedSince = SystemClock.elapsedRealtime(); claimButtons() }
        playing = true; wantPlay = false; resumeOnFocus = false
        Store.readingAt = System.currentTimeMillis()
        gen++
        t.stop()
        cps = Store.cps(voiceId)
        val spoken = (t as? SystemSpeech)?.applyVoice(nameOf(voiceId), System.currentTimeMillis() < offlineUntil) ?: true
        if (!spoken) emitToast("לא נמצא קול עברי. אפשר להתקין אחד דרך ההגדרות.")
        t.setRate(rate)
        startedAt = 0
        queued = idx - 1
        fill()
        guard()
        publish(true)
    }

    private fun fill() {
        val b = book ?: return
        val t = speech ?: return
        val chunks = b.chapters[chap].chunks
        val target = minOf(idx + 2, chunks.size - 1)
        while (queued < target) {
            queued++
            val base = if (queued != idx) 0 else if (exact) off else resumeAt(chunks[queued], off)
            t.enqueue(speakable(chunks[queued]).substring(base), "$gen:$queued:$base")
        }
    }

    /** Some engines die silently in the middle of the night. If nothing is heard for far too long, start again. */
    private fun guard() {
        handler.removeCallbacks(watchdog)
        val len = book?.chapters?.getOrNull(chap)?.chunks?.getOrNull(idx)?.length ?: 200
        handler.postDelayed(watchdog, msOf(len) * 2 + 15_000)
    }

    /** [waiting] = something else is speaking for a moment and we will go on by ourselves when it ends. */
    fun pausePlayback(waiting: Boolean = false) {
        val was = playing
        wantPlay = false
        playing = false
        Store.readingAt = 0
        resumeOnFocus = waiting
        gen++
        handler.removeCallbacks(watchdog)
        speech?.stop()
        exact = false
        if (!waiting) {
            abandonFocus(); releaseWake()
            val b = book
            if (was && b != null && SystemClock.elapsedRealtime() - playedSince > 60_000) {
                Store.addHist(b.id, chap, idx, off, "stop"); notifyChildrenChanged("t:places")
            }
            if (was) notifyChildrenChanged("t:now")
        }
        save()
        if (was || book != null) publish(true)
    }

    private fun chapterEnded() {
        val b = book ?: return
        val more = chap + 1 < b.chapters.size
        if (more) { chap++; idx = 0; off = 0; exact = true }
        else { idx = maxOf(0, b.chapters[chap].chunks.size - 1); off = 0 }
        save()
        if (sleepMode == "chapter" || stopAfterPassage) { sleepNow(); return }
        if (more) startSpeaking() else { pausePlayback(); emitToast("הספר הסתיים.") }
    }

    private fun speechFailed(network: Boolean) {
        if (network) {
            if (System.currentTimeMillis() >= offlineUntil) emitToast("אין אינטרנט. ממשיכים בקול שבמכשיר.")
            offlineUntil = System.currentTimeMillis() + 3 * 60_000
        }
        fails++
        exact = false
        when {
            fails == 1 -> { if (!network) offlineUntil = System.currentTimeMillis() + 60_000; startSpeaking() }
            fails <= 3 -> { gen++; wantPlay = true; openSpeech() } // the engine itself may have crashed
            else -> { fails = 0; pausePlayback(); problem = "ההקראה נכשלה. כדאי לבחור קול אחר."; android.util.Log.w("Reader", "speech failed again and again"); updateSession(); emitToast(problem!!) }
        }
    }

    private class Utt(val gen: Int, val i: Int, val base: Int)
    private fun parse(id: String): Utt? {
        val p = id.split(":").mapNotNull { it.toIntOrNull() }
        return if (p.size == 3 && p[0] == gen && playing) Utt(p[0], p[1], p[2]) else null
    }

    override fun onStart(id: String) {
        val u = parse(id) ?: return
        val now = SystemClock.elapsedRealtime()
        if (u.i != idx) {
            // One whole passage was heard: that is how fast this voice really speaks, pauses included.
            val len = book?.chapters?.getOrNull(chap)?.chunks?.getOrNull(idx)?.length ?: 0
            if (startedAt > 0 && u.i == idx + 1 && len > 80) Store.learnCps(voiceId, len * 1000f / (now - startedAt) / rate)
            idx = u.i; off = 0
        }
        startedAt = if (u.base == 0) now else 0
        exact = false
        Store.readingAt = System.currentTimeMillis()
        save(); fill(); guard(); publish(false)
    }

    override fun onRange(id: String, start: Int, end: Int) {
        val u = parse(id) ?: return
        if (u.i != idx) return
        off = u.base + start
        fails = 0
        val now = SystemClock.elapsedRealtime()
        if (now - offSaved >= 1000) { offSaved = now; save() }
        if (sink != null) emit(JSONObject().put("t", "word").put("idx", idx).put("s", off).put("e", u.base + end))
    }

    override fun onDone(id: String) {
        val u = parse(id) ?: return
        fails = 0
        val last = (book?.chapters?.getOrNull(chap)?.chunks?.size ?: 0) - 1
        if (u.i >= last) chapterEnded()
        else if (stopAfterPassage) { idx = u.i + 1; off = 0; sleepNow() }
    }

    override fun onError(id: String, network: Boolean) { if (parse(id) != null) speechFailed(network) }

    /** Looks for Hebrew voices in every engine on the phone and tells the UI. */
    fun findVoices() {
        SystemSpeech.scan(applicationContext, handler) { list ->
            if (list.isNotEmpty() || Store.voices == "[]") Store.voices = SystemSpeech.toJson(list)
            emit(JSONObject().put("t", "voices").put("list", org.json.JSONArray(Store.voices)))
        }
    }

    // ---------- audio focus / wake lock ----------

    private fun requestFocus(): Boolean {
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        val r = if (android.os.Build.VERSION.SDK_INT >= 26) {
            am.requestAudioFocus(focusReq ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(SystemSpeech.speechAttributes()).setWillPauseWhenDucked(true)
                .setOnAudioFocusChangeListener(focusListener, handler).build().also { focusReq = it })
        } else {
            @Suppress("DEPRECATION")
            am.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        }
        return r == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    /**
     * Android sends headphone buttons to the app that played sound last. The speech engine is another app, so without
     * a moment of (silent) sound of our own the button would go to whatever music player was used before.
     */
    private fun claimButtons() {
        try {
            val n = 8000 / 5
            val t = AudioTrack.Builder().setAudioAttributes(SystemSpeech.speechAttributes())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(8000).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(n * 2).build()
            t.write(ShortArray(n), 0, n)
            t.play()
            handler.postDelayed({ try { t.release() } catch (e: Exception) {} }, 1500)
        } catch (e: Exception) { android.util.Log.w("Reader", "silent sound failed", e) }
    }

    private fun abandonFocus() {
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        if (android.os.Build.VERSION.SDK_INT >= 26) focusReq?.let { am.abandonAudioFocusRequest(it) }
        else @Suppress("DEPRECATION") am.abandonAudioFocus(focusListener)
    }

    private fun acquireWake() {
        val w = wakeLock ?: (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BooksToVoice:speech").apply { setReferenceCounted(false) }.also { wakeLock = it }
        w.acquire(2 * 60 * 60 * 1000L) // renewed at every chapter and jump
    }

    private fun releaseWake() { try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (e: Exception) {} }

    // ---------- publishing state ----------

    fun emitState() = publish(false)

    private fun artwork(b: Book): Bitmap? {
        val k = b.id + Covers.uri(b.id)
        if (k != artFor) { artFor = k; art = try { Covers.bitmap(b.id, b.title, b.author) } catch (e: Throwable) { null } }
        return art
    }

    private fun custom(id: String, name: String, icon: Int) = PlaybackStateCompat.CustomAction.Builder(id, name, icon).build()

    private fun speedIcon() = when (rate) {
        0.75f -> R.drawable.ic_speed_075; 0.9f -> R.drawable.ic_speed_09; 1.1f -> R.drawable.ic_speed_11
        1.25f -> R.drawable.ic_speed_125; 1.5f -> R.drawable.ic_speed_15; 1.75f -> R.drawable.ic_speed_175
        2f -> R.drawable.ic_speed_2; 1f -> R.drawable.ic_speed_1; else -> R.drawable.ic_speed
    }

    private fun updateSession() {
        val b = book
        val here = b?.charsBefore(chap, idx, off) ?: 0
        val from = if (b == null || wholeBook) 0 else b.charsBefore(chap)
        val total = if (b == null) 0 else if (wholeBook) b.length else b.chapters[chap].length
        val actions = PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or
            PlaybackStateCompat.ACTION_PLAY_PAUSE or PlaybackStateCompat.ACTION_STOP or
            PlaybackStateCompat.ACTION_SKIP_TO_NEXT or PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
            PlaybackStateCompat.ACTION_FAST_FORWARD or PlaybackStateCompat.ACTION_REWIND or
            PlaybackStateCompat.ACTION_SEEK_TO or PlaybackStateCompat.ACTION_SKIP_TO_QUEUE_ITEM or
            PlaybackStateCompat.ACTION_PLAY_FROM_MEDIA_ID or PlaybackStateCompat.ACTION_PLAY_FROM_SEARCH
        val bad = problem
        val st = if (bad != null) PlaybackStateCompat.STATE_ERROR
        else if (playing) PlaybackStateCompat.STATE_PLAYING
        else if (wantPlay) PlaybackStateCompat.STATE_BUFFERING
        else if (b != null) PlaybackStateCompat.STATE_PAUSED else PlaybackStateCompat.STATE_NONE
        val ps = PlaybackStateCompat.Builder().setActions(actions)
            .addCustomAction(custom(BACK, "15 שניות אחורה", R.drawable.ic_back15))
            .addCustomAction(custom(FORWARD, "15 שניות קדימה", R.drawable.ic_fwd15))
            .addCustomAction(custom(SPEED, "מהירות", speedIcon()))
            .setState(st, msOf(here - from), if (playing) 1f else 0f)
            .setActiveQueueItemId(chap.toLong())
        if (bad != null) ps.setErrorMessage(PlaybackStateCompat.ERROR_CODE_APP_ERROR, bad)
        if (b != null) ps.setExtras(Bundle().apply { putString(MediaConstants.PLAYBACK_STATE_EXTRAS_KEY_MEDIA_ID, "r:${b.id}") })
        session.setPlaybackState(ps.build())
        if (b == null) return
        val art = artwork(b)
        // Sending the picture again for every sentence makes the car's screen flicker.
        val key = "${b.id}|$artFor|$chap|$total|$cps|$rate|$wholeBook"
        if (key == shownMeta) return
        shownMeta = key
        session.setMetadata(
            MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_MEDIA_ID, "r:${b.id}")
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, chapterName(b.chapters[chap].title, chap))
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, "${b.title} · פרק ${chap + 1} מתוך ${b.chapters.size}")
                .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, b.author.ifBlank { b.title })
                .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, msOf(total))
                .putLong(MediaMetadataCompat.METADATA_KEY_TRACK_NUMBER, chap + 1L)
                .putLong(MediaMetadataCompat.METADATA_KEY_NUM_TRACKS, b.chapters.size.toLong())
                .putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, art)
                .putString(MediaMetadataCompat.METADATA_KEY_ALBUM_ART_URI, Covers.uri(b.id).toString())
                .build()
        )
    }

    private fun buildNotification(): Notification {
        val b = book
        fun act(icon: Int, label: String, a: Long) =
            NotificationCompat.Action(icon, label, MediaButtonReceiver.buildMediaButtonPendingIntent(this, a))
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(if (b == null) "מקריא ספרים" else chapterName(b.chapters[chap].title, chap))
            .setContentText(b?.title ?: "")
            .setContentIntent(openAppIntent())
            .setDeleteIntent(MediaButtonReceiver.buildMediaButtonPendingIntent(this, PlaybackStateCompat.ACTION_STOP))
            .setLargeIcon(if (b == null) null else artwork(b))
            .setOnlyAlertOnce(true)
            .setOngoing(playing || resumeOnFocus)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(act(R.drawable.ic_prev, "הפרק הקודם", PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS))
            .addAction(act(R.drawable.ic_back15, "15 שניות אחורה", PlaybackStateCompat.ACTION_REWIND))
            .addAction(
                if (playing) act(R.drawable.ic_pause, "השהיה", PlaybackStateCompat.ACTION_PAUSE)
                else act(R.drawable.ic_play, "הפעלה", PlaybackStateCompat.ACTION_PLAY)
            )
            .addAction(act(R.drawable.ic_fwd15, "15 שניות קדימה", PlaybackStateCompat.ACTION_FAST_FORWARD))
            .addAction(act(R.drawable.ic_next, "הפרק הבא", PlaybackStateCompat.ACTION_SKIP_TO_NEXT))
            .setStyle(MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(1, 2, 3))
            .build()
    }

    private fun enterForeground() {
        // Also "started", not only bound: otherwise we would die when the car or the app disconnects.
        if (!foreground) try { ContextCompat.startForegroundService(this, Intent(this, ReaderService::class.java).putExtra(GO_ON, playing || wantPlay)) }
        catch (e: Exception) { android.util.Log.w("Reader", "start refused", e) }
        try {
            ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            foreground = true
        } catch (e: Exception) { android.util.Log.w("Reader", "foreground refused", e) }
    }

    private fun leaveForeground(remove: Boolean = false) {
        ServiceCompat.stopForeground(this, if (remove) ServiceCompat.STOP_FOREGROUND_REMOVE else ServiceCompat.STOP_FOREGROUND_DETACH)
        foreground = false
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (remove) nm.cancel(NOTIF_ID) else if (book != null) nm.notify(NOTIF_ID, buildNotification())
    }

    /** Pushes state to the session, notification and web UI. full = also refresh the notification. */
    private fun publish(full: Boolean) {
        updateSession()
        // While waiting for a call or a navigation prompt we stay in the foreground: Android would not let us back in.
        if (full && book != null) { if (playing || resumeOnFocus || wantPlay) enterForeground() else leaveForeground() }
        val b = book ?: return
        val o = JSONObject().put("t", "pos").put("book", b.id).put("chap", chap).put("idx", idx).put("off", off)
            .put("playing", playing || resumeOnFocus || wantPlay).put("cps", cps.toDouble()).put("rate", rate.toDouble())
            .put("sleep", sleepMode).put("sleepAt", sleepAt)
        stateJson = o.toString()
        emit(o)
    }

    private fun emit(o: JSONObject) { sink?.invoke(o.toString()) }
    private fun emitToast(m: String) = emit(JSONObject().put("t", "toast").put("m", m))
}

const val SAMPLE = "שלום, כך נשמע הקול הזה כשהוא מקריא את הספר שלך."
