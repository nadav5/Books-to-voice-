package il.booksvoice.reader;

import android.media.AudioFormat;
import android.speech.tts.SynthesisCallback;
import android.speech.tts.SynthesisRequest;
import android.speech.tts.TextToSpeech;
import android.speech.tts.TextToSpeechService;
import android.speech.tts.Voice;
import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * A stand-in speech engine: hums at 14 characters a second and reports every word, like a real one.
 * NETFAIL in the text fails the network voice; CRASH kills the engine, once.
 * Java, because this process has no Kotlin library.
 */
public class FakeTts extends TextToSpeechService {
    private static final int HZ = 16000;
    private volatile boolean stopped;

    private static boolean hebrew(String l) { return "heb".equals(l) || "he".equals(l) || "iw".equals(l); }
    @Override protected int onIsLanguageAvailable(String l, String c, String v) { return hebrew(l) ? TextToSpeech.LANG_COUNTRY_AVAILABLE : TextToSpeech.LANG_NOT_SUPPORTED; }
    @Override protected String[] onGetLanguage() { return new String[]{"heb", "ISR", ""}; }
    @Override protected int onLoadLanguage(String l, String c, String v) { return onIsLanguageAvailable(l, c, v); }
    @Override protected void onStop() { stopped = true; }
    @Override public List<Voice> onGetVoices() {
        Locale he = new Locale("he", "IL");
        return Arrays.asList(
            new Voice("he-fake-local", he, Voice.QUALITY_HIGH, Voice.LATENCY_NORMAL, false, Collections.<String>emptySet()),
            new Voice("he-fake-network", he, Voice.QUALITY_VERY_HIGH, Voice.LATENCY_HIGH, true, Collections.<String>emptySet()));
    }
    @Override public int onIsValidVoiceName(String n) { return n != null && n.startsWith("he-fake") ? TextToSpeech.SUCCESS : TextToSpeech.ERROR; }
    @Override public int onLoadVoice(String n) { return onIsValidVoiceName(n); }
    @Override public String onGetDefaultVoiceNameFor(String l, String c, String v) { return hebrew(l) ? "he-fake-local" : null; }

    @Override protected void onSynthesizeText(SynthesisRequest q, SynthesisCallback cb) {
        stopped = false;
        String text = q.getCharSequenceText().toString();
        if (text.contains("NETFAIL") && "he-fake-network".equals(q.getVoiceName())) { cb.error(TextToSpeech.ERROR_NETWORK); return; }
        if (text.contains("CRASH")) {
            try { if (new File(getCacheDir(), "crashed").createNewFile()) android.os.Process.killProcess(android.os.Process.myPid()); }
            catch (IOException e) { /* no crash then */ }
        }
        cb.start(HZ, AudioFormat.ENCODING_PCM_16BIT, 1);
        double perChar = HZ / (14.0 * q.getSpeechRate() / 100.0);
        int frame = 0, at = 0;
        while (at < text.length() && !stopped) {
            int end = text.indexOf(' ', at);
            end = end < 0 ? text.length() : end + 1;
            cb.rangeStart(frame, at, Math.max(at + 1, end - 1));
            int n = (int) ((end - at) * perChar);
            byte[] pcm = new byte[n * 2];
            for (int i = 0; i < n; i++) {
                short s = (short) (1500 * Math.sin((frame + i) * 2 * Math.PI * 180 / HZ));
                pcm[2 * i] = (byte) s; pcm[2 * i + 1] = (byte) (s >> 8);
            }
            for (int o = 0; o < pcm.length && !stopped; ) {
                int k = Math.min(cb.getMaxBufferSize() / 2 * 2, pcm.length - o);
                if (cb.audioAvailable(pcm, o, k) != TextToSpeech.SUCCESS) return;
                o += k;
            }
            frame += n; at = end;
        }
        cb.done();
    }
}
