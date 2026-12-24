package il.booksvoice.reader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaDescriptionCompat
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media.MediaBrowserServiceCompat
import androidx.media.app.NotificationCompat.MediaStyle
import androidx.media.session.MediaButtonReceiver
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Reads books aloud with the system TextToSpeech engine from a foreground service, so it keeps going
 * with the screen off, and exposes a media browser + session so Android Auto can list and control it.
 * All state lives on the main thread.
 */
class ReaderService : MediaBrowserServiceCompat() {

    companion object {
        @Volatile var instance: ReaderService? = null
        @Volatile var sink: ((String) -> Unit)? = null
        @Volatile var voicesJson: String = "[]"
        private val pending = ArrayList<(ReaderService) -> Unit>()
        private const val CHANNEL = "reader"
        private const val NOTIF_ID = 1
        private const val CPS = 14 // Hebrew characters spoken per second at 1x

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
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var wantPlay = false

    private var book: Book? = null
    private var chap = 0
    private var idx = 0
    private var off = 0 // characters of chunk idx already spoken
    private var offSaved = 0L
    private var playing = false
    private var rate = 1f
    private var voiceName = ""
    private var gen = 0
    private var queued = -1
    private var sleepMode = ""
    private var resumeOnFocus = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var focusReq: AudioFocusRequest? = null
    private var art: Bitmap? = null

    private val sleepRun = Runnable { sleepMode = ""; emit(JSONObject().put("t", "sleepEnd")); pausePlayback() }
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) { if (playing) pausePlayback() }
    }
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> { resumeOnFocus = false; if (playing) pausePlayback() }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> if (playing) { resumeOnFocus = true; pausePlayback(keepFocus = true) }
            AudioManager.AUDIOFOCUS_GAIN -> if (resumeOnFocus) { resumeOnFocus = false; startSpeaking() }
        }
    }

    // ---------- lifecycle ----------

    override fun onCreate() {
        super.onCreate()
        Store.init(this)
        rate = Store.rate; voiceName = Store.voice // so a start from the car sounds like the last one
        instance = this
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (android.os.Build.VERSION.SDK_INT >= 26)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "הקראה", NotificationManager.IMPORTANCE_LOW))

        session = MediaSessionCompat(this, "BooksToVoice").apply {
            setFlags(MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS or MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS)
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() { if (book == null) resumeLast(); if (book != null) startSpeaking() }
                override fun onPause() { pausePlayback() }
                override fun onStop() { pausePlayback() }
                override fun onSkipToNext() { skipChapter(1) }
                override fun onSkipToPrevious() { skipChapter(-1) }
                override fun onFastForward() { skipSeconds(15) }
                override fun onRewind() { skipSeconds(-15) }
                override fun onSeekTo(pos: Long) { seekToMs(pos) }
                override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) { playFromMediaId(mediaId) }
                override fun onPlayFromSearch(query: String?, extras: Bundle?) {
                    val q = (query ?: "").trim()
                    val hit = if (q.isEmpty()) null else Store.list().firstOrNull {
                        it.title.contains(q, true) || q.contains(it.title, true) || it.author.contains(q, true)
                    }
                    if (hit != null) openBook(hit.id, null, null) else resumeLast()
                    if (book != null) startSpeaking()
                }
            })
            setSessionActivity(openAppIntent())
            isActive = true
        }
        sessionToken = session.sessionToken
        updateSession()

        art = try { BitmapFactory.decodeResource(resources, R.mipmap.ic_launcher) } catch (e: Exception) { null }
        ContextCompat.registerReceiver(this, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_EXPORTED)
        tts = TextToSpeech(applicationContext) { status ->
            handler.post {
                if (status != TextToSpeech.SUCCESS) { emitToast("לא נמצא מנוע הקראה במכשיר."); return@post }
                ttsReady = true
                tts?.setAudioAttributes(
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
                )
                tts?.setOnUtteranceProgressListener(progress)
                refreshVoices()
                if (wantPlay) { wantPlay = false; startSpeaking() }
            }
        }
        val todo: List<(ReaderService) -> Unit>
        synchronized(pending) { todo = ArrayList(pending); pending.clear() }
        todo.forEach { f -> handler.post { f(this) } }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        MediaButtonReceiver.handleIntent(session, intent)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        instance = null
        handler.removeCallbacksAndMessages(null)
        try { unregisterReceiver(noisy) } catch (e: Exception) {}
        tts?.stop(); tts?.shutdown()
        releaseWake()
        session.isActive = false
        session.release()
        super.onDestroy()
    }

    // ---------- Android Auto browsing ----------

    override fun onGetRoot(clientPackageName: String, clientUid: Int, rootHints: Bundle?): BrowserRoot =
        BrowserRoot("root", null)

    override fun onLoadChildren(parentId: String, result: Result<MutableList<MediaBrowserCompat.MediaItem>>) {
        val out = ArrayList<MediaBrowserCompat.MediaItem>()
        if (parentId == "root") {
            Store.list().forEach { m ->
                out.add(item("b:" + m.id, m.title, m.author, MediaBrowserCompat.MediaItem.FLAG_BROWSABLE))
            }
        } else if (parentId.startsWith("b:")) {
            val id = parentId.substring(2)
            val m = Store.list().firstOrNull { it.id == id }
            if (m != null) {
                out.add(item("r:$id", "המשך מהמקום האחרון", m.title, MediaBrowserCompat.MediaItem.FLAG_PLAYABLE))
                m.titles.forEachIndexed { i, t ->
                    out.add(item("c:$id:$i", t.ifBlank { "פרק ${i + 1}" }, m.title, MediaBrowserCompat.MediaItem.FLAG_PLAYABLE))
                }
            }
        }
        result.sendResult(out)
    }

    private fun item(id: String, title: String, sub: String, flag: Int) = MediaBrowserCompat.MediaItem(
        MediaDescriptionCompat.Builder().setMediaId(id).setTitle(title).setSubtitle(sub).build(), flag
    )

    private fun playFromMediaId(mediaId: String?) {
        val id = mediaId ?: return
        when {
            id.startsWith("r:") -> openBook(id.substring(2), null, null)
            id.startsWith("c:") -> {
                val rest = id.substring(2)
                val cut = rest.lastIndexOf(':')
                if (cut < 0) return
                val bid = rest.substring(0, cut)
                val c = rest.substring(cut + 1).toIntOrNull() ?: 0
                // Picking the chapter you are already in continues it rather than starting it over.
                if (Store.getPos(bid).substringBefore(',') == c.toString()) openBook(bid, null, null)
                else openBook(bid, c, 0)
            }
            else -> return
        }
        if (book != null) startSpeaking()
    }

    // ---------- commands (main thread) ----------

    /** Loads a book; with chap == null continues from the saved position. */
    private fun openBook(id: String, c: Int?, i: Int?) {
        val b = if (book?.id == id) book else Store.load(id)
        if (b == null || b.chapters.isEmpty()) { emitToast("הספר לא נמצא."); return }
        if (playing && book?.id != id) pausePlayback()
        book = b
        if (c != null) { chap = c; idx = i ?: 0 }
        else {
            val p = Store.getPos(id).split(",").mapNotNull { it.toIntOrNull() }
            chap = p.getOrElse(0) { 0 }; idx = p.getOrElse(1) { 0 }
        }
        clamp()
        off = Store.getOff(b.id, chap, idx)
        save()
    }

    private fun save() { book?.let { Store.savePos(it.id, chap, idx, off) } }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun resumeLast() { Store.last()?.let { openBook(it, null, null) } }

    private fun clamp() {
        val b = book ?: return
        chap = chap.coerceIn(0, b.chapters.size - 1)
        idx = idx.coerceIn(0, maxOf(0, b.chapters[chap].chunks.size - 1))
    }

    fun playAt(id: String, c: Int, i: Int, r: Float, voice: String) {
        rate = r; voiceName = voice
        Store.rate = r; Store.voice = voice
        openBook(id, c, i)
        if (book != null) startSpeaking()
    }

    /** The UI saved a new position while we are idle: keep our copy in step. */
    fun externalPos(id: String, c: Int, i: Int) {
        if (!playing && book?.id == id) { chap = c; idx = i; off = 0; clamp(); updateSession() }
    }

    fun setSleep(mode: String, minutes: Int) {
        handler.removeCallbacks(sleepRun)
        sleepMode = mode
        if (mode == "time" && minutes > 0) handler.postDelayed(sleepRun, minutes * 60_000L)
    }

    fun testVoice(voice: String, r: Float) {
        if (playing) pausePlayback()
        val t = tts ?: return
        if (!ttsReady) return
        voiceName = voice; rate = r
        applyVoice(); t.setSpeechRate(rate)
        t.speak("שלום, כך נשמע הקול הזה כשהוא מקריא את הספר שלך.", TextToSpeech.QUEUE_FLUSH, null, "test")
    }

    private fun skipChapter(d: Int) {
        val b = book ?: return
        val n = chap + d
        if (d < 0 && idx > 8) { idx = 0 } else if (n in b.chapters.indices) { chap = n; idx = 0 } else return
        off = 0
        afterJump()
    }

    private fun skipSeconds(sec: Int) {
        val b = book ?: return
        val chunks = b.chapters[chap].chunks
        val target = Math.abs(sec) * CPS * rate
        var i = idx; var acc = 0
        if (sec > 0) { while (i < chunks.size - 1 && acc < target) { acc += chunks[i].length; i++ } }
        else { while (i > 0 && acc < target) { i--; acc += chunks[i].length } }
        idx = i; off = 0
        afterJump()
    }

    /** Length of a chunk as shown on the car's progress bar, which counts in estimated speech time. */
    private fun msOf(chars: Int): Long = (chars * 1000L / (CPS * rate)).toLong()

    private fun seekToMs(ms: Long) {
        val chunks = book?.chapters?.getOrNull(chap)?.chunks ?: return
        var i = 0; var acc = 0
        while (i < chunks.size - 1 && msOf(acc + chunks[i].length) <= ms) { acc += chunks[i].length; i++ }
        idx = i; off = 0
        afterJump()
    }

    private fun afterJump() {
        save()
        if (playing) startSpeaking() else publish(true)
    }

    // ---------- speech ----------

    private fun startSpeaking() {
        val b = book ?: return
        val t = tts
        if (!ttsReady || t == null) { wantPlay = true; publish(true); return }
        val chunks = b.chapters[chap].chunks
        if (chunks.isEmpty()) { idx = 0; chapterEnded(); return }
        clamp()
        requestFocus()
        acquireWake()
        playing = true
        ContextCompat.startForegroundService(this, Intent(this, ReaderService::class.java))
        gen++
        t.stop()
        applyVoice()
        t.setSpeechRate(rate)
        queued = idx - 1
        fill()
        publish(true)
    }

    private fun fill() {
        val b = book ?: return
        val t = tts ?: return
        val chunks = b.chapters[chap].chunks
        val target = minOf(idx + 2, chunks.size - 1)
        while (queued < target) {
            queued++
            val base = if (queued == idx) resumeAt(chunks[queued], off) else 0
            t.speak(chunks[queued].substring(base), TextToSpeech.QUEUE_ADD, null, "$gen:$queued:$chap:$base")
        }
    }

    fun pausePlayback(keepFocus: Boolean = false) {
        wantPlay = false
        val was = playing
        playing = false
        gen++
        tts?.stop()
        if (!keepFocus) abandonFocus()
        releaseWake()
        save()
        if (was || book != null) publish(true)
    }

    private fun chapterEnded() {
        val b = book ?: return
        if (sleepMode == "chapter") {
            sleepMode = ""
            emit(JSONObject().put("t", "sleepEnd"))
            if (chap + 1 < b.chapters.size) { chap++ }
            idx = 0; off = 0
            pausePlayback()
            return
        }
        off = 0
        if (chap + 1 < b.chapters.size) { chap++; idx = 0; startSpeaking() }
        else {
            idx = maxOf(0, b.chapters[chap].chunks.size - 1)
            pausePlayback()
            emitToast("הספר הסתיים.")
        }
    }

    private val progress = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {
            val p = (utteranceId ?: return).split(":")
            if (p.size != 4) return
            val g = p[0].toIntOrNull() ?: return
            val i = p[1].toIntOrNull() ?: return
            handler.post {
                if (g != gen || !playing) return@post
                if (i != idx) { idx = i; off = 0 }
                save()
                fill()
                publish(false)
            }
        }
        /** The engine reports the word it is about to say (not every engine does). */
        override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) {
            val p = (utteranceId ?: return).split(":")
            if (p.size != 4) return
            val g = p[0].toIntOrNull() ?: return
            val i = p[1].toIntOrNull() ?: return
            val base = p[3].toIntOrNull() ?: return
            handler.post {
                if (g != gen || !playing || i != idx) return@post
                off = base + start
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - offSaved >= 1000) { offSaved = now; save() }
            }
        }
        override fun onDone(utteranceId: String?) {
            val p = (utteranceId ?: return).split(":")
            if (p.size != 4) return
            val g = p[0].toIntOrNull() ?: return
            val i = p[1].toIntOrNull() ?: return
            handler.post {
                val last = (book?.chapters?.getOrNull(chap)?.chunks?.size ?: 0) - 1
                if (g == gen && playing && i >= last) chapterEnded()
            }
        }
        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) { onError(utteranceId, -1) }
        override fun onError(utteranceId: String?, errorCode: Int) {
            val g = (utteranceId ?: return).split(":").firstOrNull()?.toIntOrNull() ?: return
            handler.post {
                if (g == gen && playing) { pausePlayback(); emitToast("ההקראה נכשלה. נסה קול אחר.") }
            }
        }
    }

    private fun refreshVoices() {
        val t = tts ?: return
        val names = try {
            t.voices.filter { it.locale.language == "he" || it.locale.language == "iw" }
                .sortedWith(compareBy({ if (it.isNetworkConnectionRequired) 1 else 0 }, { it.name }))
                .map { it.name }
        } catch (e: Exception) { emptyList() }
        voicesJson = JSONArray(names).toString()
        emit(JSONObject().put("t", "voices").put("list", JSONArray(names)))
        if (names.isEmpty()) emitToast("לא נמצא קול עברי. התקן עברית בהגדרות המרת טקסט לדיבור.")
    }

    private fun applyVoice() {
        val t = tts ?: return
        try {
            val v = if (voiceName.isNotEmpty()) t.voices.firstOrNull { it.name == voiceName } else null
            if (v != null) t.voice = v else t.language = Locale("he", "IL")
        } catch (e: Exception) {}
    }

    // ---------- audio focus / wake lock ----------

    private fun requestFocus() {
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            val r = focusReq ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
                )
                .setOnAudioFocusChangeListener(focusListener, handler).build().also { focusReq = it }
            am.requestAudioFocus(r)
        } else {
            @Suppress("DEPRECATION")
            am.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        }
    }

    private fun abandonFocus() {
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        if (android.os.Build.VERSION.SDK_INT >= 26) focusReq?.let { am.abandonAudioFocusRequest(it) }
        else @Suppress("DEPRECATION") am.abandonAudioFocus(focusListener)
    }

    private fun acquireWake() {
        if (wakeLock == null) {
            wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BooksToVoice:speech")
        }
        if (wakeLock?.isHeld == false) wakeLock?.acquire(8 * 60 * 60 * 1000L)
    }

    private fun releaseWake() { try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (e: Exception) {} }

    // ---------- publishing state ----------

    fun emitState() = publish(false)

    private fun updateSession() {
        val b = book
        val chunks = b?.chapters?.getOrNull(chap)?.chunks ?: emptyList()
        val before = chunks.take(idx).sumOf { it.length }
        val total = chunks.sumOf { it.length }
        val actions = PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or
            PlaybackStateCompat.ACTION_PLAY_PAUSE or PlaybackStateCompat.ACTION_STOP or
            PlaybackStateCompat.ACTION_SKIP_TO_NEXT or PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
            PlaybackStateCompat.ACTION_FAST_FORWARD or PlaybackStateCompat.ACTION_REWIND or
            PlaybackStateCompat.ACTION_SEEK_TO or
            PlaybackStateCompat.ACTION_PLAY_FROM_MEDIA_ID or PlaybackStateCompat.ACTION_PLAY_FROM_SEARCH
        val st = if (playing) PlaybackStateCompat.STATE_PLAYING
        else if (b != null) PlaybackStateCompat.STATE_PAUSED else PlaybackStateCompat.STATE_NONE
        session.setPlaybackState(
            PlaybackStateCompat.Builder().setActions(actions)
                .setState(st, msOf(before + off), if (playing) 1f else 0f).build()
        )
        if (b != null) {
            session.setMetadata(
                MediaMetadataCompat.Builder()
                    .putString(MediaMetadataCompat.METADATA_KEY_TITLE, b.chapters[chap].title.ifBlank { "פרק ${chap + 1}" })
                    .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, b.author)
                    .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, b.title)
                    .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, msOf(total))
                    .putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, art)
                    .build()
            )
        }
    }

    private fun buildNotification(): Notification {
        val b = book
        fun act(icon: Int, label: String, a: Long) =
            NotificationCompat.Action(icon, label, MediaButtonReceiver.buildMediaButtonPendingIntent(this, a))
        val n = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(b?.chapters?.getOrNull(chap)?.title?.ifBlank { null } ?: b?.title ?: "מקריא ספרים")
            .setContentText(b?.title ?: "")
            .setContentIntent(openAppIntent())
            .setLargeIcon(art)
            .setOnlyAlertOnce(true)
            .setOngoing(playing)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(act(android.R.drawable.ic_media_previous, "הקודם", PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS))
            .addAction(
                if (playing) act(android.R.drawable.ic_media_pause, "השהיה", PlaybackStateCompat.ACTION_PAUSE)
                else act(android.R.drawable.ic_media_play, "הפעלה", PlaybackStateCompat.ACTION_PLAY)
            )
            .addAction(act(android.R.drawable.ic_media_next, "הבא", PlaybackStateCompat.ACTION_SKIP_TO_NEXT))
            .setStyle(MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0, 1, 2))
        return n.build()
    }

    /** Pushes state to the session, notification and web UI. full = also refresh the notification. */
    private fun publish(full: Boolean) {
        updateSession()
        if (full && book != null) {
            val n = buildNotification()
            if (playing) {
                try {
                    ServiceCompat.startForeground(this, NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
                } catch (e: Exception) {}
            } else {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
                (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIF_ID, n)
            }
        }
        val b = book ?: return
        emit(JSONObject().put("t", "pos").put("book", b.id).put("chap", chap).put("idx", idx).put("playing", playing))
    }

    private fun emit(o: JSONObject) { sink?.invoke(o.toString()) }
    private fun emitToast(m: String) = emit(JSONObject().put("t", "toast").put("m", m))
}

/** Where to restart inside a chunk: a few words before the last one heard, on a word boundary. */
fun resumeAt(text: String, off: Int): Int {
    if (off <= 0 || off >= text.length) return 0
    val space = text.lastIndexOf(' ', (off - 20).coerceAtLeast(0))
    return if (space < 0) 0 else space + 1
}
