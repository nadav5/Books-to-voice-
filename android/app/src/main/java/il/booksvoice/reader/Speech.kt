package il.booksvoice.reader

import android.content.Context
import android.media.AudioAttributes
import android.os.Bundle
import android.os.Handler
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** Something that can read passages aloud, one after the other. Every callback arrives on the main thread. */
interface Speech {
    interface Listener {
        fun onStart(id: String)
        /** Characters [start] of the passage are about to be heard. */
        fun onRange(id: String, start: Int, end: Int)
        fun onDone(id: String)
        /** [network] = the voice needs a connection that is not there. */
        fun onError(id: String, network: Boolean)
    }
    val ready: Boolean
    fun enqueue(text: String, id: String)
    fun stop()
    fun setRate(rate: Float)
    fun shutdown()
}

/** A voice the user can pick. id = "engine/voice"; ids without an engine come from older versions. */
class VoiceInfo(
    val id: String, val engine: String, val engineLabel: String, val name: String,
    val network: Boolean, val quality: Int, val installed: Boolean
) {
    fun json(): JSONObject = JSONObject().put("id", id).put("engine", engine).put("engineLabel", engineLabel)
        .put("name", name).put("network", network).put("quality", quality).put("installed", installed)
}

fun isHebrew(l: Locale?) = l != null && (l.language == "he" || l.language == "iw")

/** The speech engine installed on the phone (Google, Samsung...). */
class SystemSpeech(
    ctx: Context, val engine: String?, private val main: Handler, private val listener: Speech.Listener,
    private val onReady: (Boolean) -> Unit
) : Speech {
    override var ready = false; private set
    private var closed = false
    private val tts: TextToSpeech

    init {
        val cb = TextToSpeech.OnInitListener { status ->
            main.post {
                if (closed) return@post
                ready = status == TextToSpeech.SUCCESS && !refuse()
                if (ready) setUp()
                onReady(ready)
            }
        }
        tts = if (engine == null) TextToSpeech(ctx, cb) else TextToSpeech(ctx, cb, engine)
    }

    val engineName: String get() = engine ?: (try { tts.defaultEngine } catch (e: Exception) { null }) ?: ""

    private fun setUp() {
        tts.setAudioAttributes(speechAttributes())
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) { id ?: return; main.post { listener.onStart(id) } }
            override fun onRangeStart(id: String?, start: Int, end: Int, frame: Int) {
                id ?: return; main.post { listener.onRange(id, start, end) }
            }
            override fun onDone(id: String?) { id ?: return; main.post { listener.onDone(id) } }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) { onError(id, TextToSpeech.ERROR) }
            override fun onError(id: String?, code: Int) {
                id ?: return
                val net = code == TextToSpeech.ERROR_NETWORK || code == TextToSpeech.ERROR_NETWORK_TIMEOUT
                main.post { listener.onError(id, net) }
            }
        })
    }

    fun hebrewVoices(): List<Voice> =
        try { (tts.voices ?: emptySet()).filter { isHebrew(it.locale) }.sortedBy { it.name } } catch (e: Exception) { emptyList() }

    /** Picks the named voice; [offline] replaces a voice that needs the internet with one that does not. */
    fun applyVoice(name: String, offline: Boolean): Boolean {
        try {
            val all = hebrewVoices().filter { installed(it) }
            var v = all.firstOrNull { it.name == name }
            if (offline && (v == null || v.isNetworkConnectionRequired))
                v = all.filter { !it.isNetworkConnectionRequired }.maxByOrNull { closeness(it.name, name) * 1000 + it.quality }
            if (v != null) { tts.voice = v; return true }
            return tts.setLanguage(Locale("he", "IL")) >= TextToSpeech.LANG_AVAILABLE
        } catch (e: Exception) { return false }
    }

    /** "he-il-x-hed-network" and "he-il-x-hed-local" are the same speaker. */
    private fun closeness(a: String, b: String) = a.commonPrefixWith(b).length

    override fun setRate(rate: Float) { tts.setSpeechRate(rate) }
    override fun enqueue(text: String, id: String) {
        if (tts.speak(text, TextToSpeech.QUEUE_ADD, null as Bundle?, id) != TextToSpeech.SUCCESS)
            main.post { listener.onError(id, false) }
    }
    override fun stop() { try { tts.stop() } catch (e: Exception) {} }
    override fun shutdown() { closed = true; try { tts.stop(); tts.shutdown() } catch (e: Exception) {} }

    companion object {
        /** For the tests: how many more times an engine pretends that it cannot start. */
        @Volatile var refusals = 0
        private fun refuse() = refusals > 0 && refusals-- > 0

        fun speechAttributes(): AudioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()

        fun installed(v: Voice) = v.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) != true

        /** Asks every speech engine on the phone, one after the other, for its Hebrew voices. */
        fun scan(ctx: Context, main: Handler, done: (List<VoiceInfo>) -> Unit) {
            val out = ArrayList<VoiceInfo>()
            val quiet = object : Speech.Listener {
                override fun onStart(id: String) {}
                override fun onRange(id: String, start: Int, end: Int) {}
                override fun onDone(id: String) {}
                override fun onError(id: String, network: Boolean) {}
            }
            fun next(list: List<TextToSpeech.EngineInfo>, i: Int) {
                if (i >= list.size) { done(out); return }
                val e = list[i]
                var s: SystemSpeech? = null
                var finished = false
                fun finish() {
                    if (finished) return
                    finished = true
                    s?.let { sp ->
                        if (sp.ready) sp.hebrewVoices().forEach { v ->
                            out.add(VoiceInfo("${e.name}/${v.name}", e.name, e.label ?: e.name, v.name,
                                v.isNetworkConnectionRequired, v.quality, installed(v)))
                        }
                        sp.shutdown()
                    }
                    next(list, i + 1)
                }
                s = SystemSpeech(ctx, e.name, main, quiet) { finish() }
                main.postDelayed({ finish() }, 8000) // an engine that never answers must not hide the others
            }
            var first: SystemSpeech? = null
            first = SystemSpeech(ctx, null, main, quiet) {
                val list = try { first?.tts?.engines ?: emptyList() } catch (e: Exception) { emptyList() }
                first?.shutdown()
                next(list, 0)
            }
        }

        fun toJson(list: List<VoiceInfo>): String = JSONArray().also { a -> list.forEach { a.put(it.json()) } }.toString()
    }
}

/** Blanks out what should not be read (footnote marks, bullets) without moving any other character. */
fun speakable(s: String): String {
    var t = s
    t = Regex("""\[\d{1,3}]""").replace(t) { " ".repeat(it.value.length) }
    t = Regex("""(?<=[א-ת][.,;:!?״"”’')]{1,2})\d{1,3}(?=\s|$)""").replace(t) { " ".repeat(it.value.length) }
    t = Regex("""(?<=[א-ת]{3})\d{1,3}(?=[\s.,;:!?]|$)""").replace(t) { " ".repeat(it.value.length) }
    t = Regex("""[*•¹²³⁰-⁹†‡§_|~#]""").replace(t, " ")
    return Regex(""" [–—](?= )""").replace(t) { ", " }
}

/** Where to restart inside a passage: a few words before the last one heard, on a word boundary. */
fun resumeAt(text: String, off: Int): Int {
    if (off <= 0 || off >= text.length) return 0
    val space = text.lastIndexOf(' ', (off - 20).coerceAtLeast(0))
    return if (space < 0) 0 else space + 1
}

/** Start of the word that contains position [at]. */
fun wordStart(text: String, at: Int): Int {
    if (at <= 0) return 0
    if (at >= text.length) return wordStart(text, text.length - 1)
    if (text[at] == ' ') return (at + 1).coerceAtMost(text.length - 1)
    return text.lastIndexOf(' ', at) + 1
}
