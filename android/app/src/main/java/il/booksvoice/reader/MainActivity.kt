package il.booksvoice.reader

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.speech.tts.TextToSpeech
import android.util.Base64
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.view.WindowCompat
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject
import java.io.File

class MainActivity : Activity() {
    private lateinit var web: WebView
    private var chooser: ValueCallback<Array<Uri>>? = null
    @Volatile private var incoming = ""

    /** What the web UI calls (window.NativeBridge). Runs on a WebView thread. */
    inner class Bridge {
        private fun svc(f: (ReaderService) -> Unit) = ReaderService.run(this@MainActivity, f)

        // library
        @JavascriptInterface fun hasBook(id: String): Boolean = Store.has(id)
        @JavascriptInterface fun saveBook(id: String, json: String): Boolean =
            try { Store.save(id, json); svc { it.libraryChanged() }; true } catch (e: Exception) { false }
        @JavascriptInterface fun deleteBook(id: String) { svc { it.forget(id) }; Store.delete(id); svc { it.libraryChanged() } }
        @JavascriptInterface fun hasCover(id: String): Boolean = Store.coverFile(id).exists()
        @JavascriptInterface fun saveCover(id: String, base64: String) {
            try { Store.saveCover(id, Base64.decode(base64, Base64.DEFAULT)); svc { it.libraryChanged() } } catch (e: Exception) {}
        }
        @JavascriptInterface fun takeIncoming(): String = incoming.also { incoming = "" }

        // position
        @JavascriptInterface fun getPos(id: String): String = Store.getPos(id)
        @JavascriptInterface fun info(id: String): String = Store.info(id)
        @JavascriptInterface fun savePos(id: String, chap: Int, idx: Int) {
            Store.noteJump(id, chap, idx)
            Store.savePos(id, chap, idx)
            svc { it.externalPos(id, chap, idx) }
        }
        @JavascriptInterface fun history(id: String): String = Store.history(id)
        @JavascriptInterface fun marks(id: String): String = Store.marks(id)
        @JavascriptInterface fun addMark(id: String, chap: Int, idx: Int, text: String) { Store.addMark(id, chap, idx, text) }
        @JavascriptInterface fun delMark(id: String, chap: Int, idx: Int) { Store.delMark(id, chap, idx) }

        // playback
        @JavascriptInterface fun state(): String = ReaderService.stateJson
        /** Continues from the exact word if this is the saved passage. */
        @JavascriptInterface fun play(id: String, chap: Int, idx: Int, rate: Double, voice: String) =
            svc { it.playAt(id, chap, idx, rate.toFloat(), voice, false) }
        /** Starts at the beginning of the passage. */
        @JavascriptInterface fun playFrom(id: String, chap: Int, idx: Int, rate: Double, voice: String) =
            svc { it.playAt(id, chap, idx, rate.toFloat(), voice, true) }
        @JavascriptInterface fun pause() = svc { it.pausePlayback() }
        @JavascriptInterface fun skip(id: String, chap: Int, idx: Int, sec: Int) = svc { it.skipIn(id, chap, idx, sec) }
        @JavascriptInterface fun setRate(rate: Double) = svc { it.setSpeed(rate.toFloat()) }
        @JavascriptInterface fun setSleep(mode: String, minutes: Int) = svc { it.setSleep(mode, minutes) }

        // voices
        @JavascriptInterface fun voices(): String = Store.voices
        @JavascriptInterface fun findVoices() = svc { it.findVoices() }
        @JavascriptInterface fun setVoice(voice: String) = svc { it.changeVoice(voice) }
        @JavascriptInterface fun test(voice: String, rate: Double) = svc { it.testVoice(voice, rate.toFloat()) }
        @JavascriptInterface fun stopTest() = svc { it.stopTest() }
        @JavascriptInterface fun installVoices(engine: String) = open(Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA).apply { if (engine.isNotEmpty()) setPackage(engine) })
        @JavascriptInterface fun ttsSettings() = open(Intent("com.android.settings.TTS_SETTINGS"))

        // screen
        @JavascriptInterface fun keepScreen(on: Boolean) = runOnUiThread {
            if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        @JavascriptInterface fun isDark(): Boolean = night(resources.configuration)
        /** Paints the system bars to match the page. */
        @JavascriptInterface fun bars(top: String, bottom: String, light: Boolean) = runOnUiThread { paintBars(top, bottom, light) }
        @JavascriptInterface fun getCarBar(): String = Store.carBar
        @JavascriptInterface fun setCarBar(mode: String) { Store.carBar = mode; svc { it.emitState() } }
        @JavascriptInterface fun version(): String =
            try { packageManager.getPackageInfo(packageName, 0).versionName ?: "" } catch (e: Exception) { "" }
    }

    private fun night(c: Configuration) = c.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    private fun open(i: Intent) = runOnUiThread {
        try { startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        catch (e: Exception) { js("window.__nat&&window.__nat({t:'toast',m:'לא הצלחתי לפתוח את המסך הזה בטלפון.'})") }
    }

    private fun paintBars(top: String, bottom: String, light: Boolean) {
        try {
            window.statusBarColor = Color.parseColor(top)
            window.navigationBarColor = Color.parseColor(bottom)
            WindowCompat.getInsetsController(window, web).apply {
                isAppearanceLightStatusBars = light; isAppearanceLightNavigationBars = light
            }
        } catch (e: Exception) {}
    }

    private fun js(code: String) = web.evaluateJavascript(code, null)

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.init(this)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)

        val inbox = File(filesDir, "incoming").also { it.mkdirs() }
        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/incoming/", WebViewAssetLoader.InternalStoragePathHandler(this, inbox)).build()
        web = WebView(this)
        web.setBackgroundColor(getColor(R.color.window))
        web.overScrollMode = View.OVER_SCROLL_NEVER
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            cacheMode = WebSettings.LOAD_DEFAULT
            mediaPlaybackRequiresUserGesture = false
            textZoom = 100 // the app has its own text size control
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                recreate(); return true // the page ran out of memory; reading aloud goes on in the service
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                v: WebView, cb: ValueCallback<Array<Uri>>, p: FileChooserParams
            ): Boolean {
                chooser?.onReceiveValue(null)
                chooser = cb
                val i = Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                return try { startActivityForResult(i, 7); true } catch (e: Exception) { chooser = null; false }
            }
        }
        web.addJavascriptInterface(Bridge(), "NativeBridge")
        window.decorView.layoutDirection = View.LAYOUT_DIRECTION_RTL
        setContentView(web)
        web.loadUrl("https://appassets.androidplatform.net/assets/index.html")
        try { startService(Intent(this, ReaderService::class.java)) } catch (e: Exception) {}
        if (savedInstanceState == null) receive(intent)
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); receive(intent) }

    /** A book opened or shared from another app: copy it in, then let the page add it to the library. */
    private fun receive(i: Intent?) {
        val uri: Uri = when (i?.action) {
            Intent.ACTION_VIEW -> i.data
            @Suppress("DEPRECATION") Intent.ACTION_SEND -> i.getParcelableExtra(Intent.EXTRA_STREAM)
            else -> null
        } ?: return
        if (uri.scheme != "content") return
        Thread {
            try {
                var name = "book.epub"; var size = -1L
                contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
                    if (it.moveToFirst()) { name = it.getString(0) ?: name; if (!it.isNull(1)) size = it.getLong(1) }
                }
                val f = File(File(filesDir, "incoming"), "in.epub")
                contentResolver.openInputStream(uri)!!.use { s -> f.outputStream().use { s.copyTo(it) } }
                incoming = JSONObject().put("name", name).put("size", if (size > 0) size else f.length())
                    .put("url", "/incoming/in.epub?" + System.currentTimeMillis()).toString()
                runOnUiThread { js("window.__incoming&&window.__incoming()") }
            } catch (e: Exception) {
                runOnUiThread { js("window.__nat&&window.__nat({t:'toast',m:'לא הצלחתי לפתוח את הקובץ.'})") }
            }
        }.start()
    }

    override fun onConfigurationChanged(c: Configuration) {
        super.onConfigurationChanged(c)
        js("window.__theme&&window.__theme(${night(c)})")
    }

    override fun onStart() {
        super.onStart()
        ReaderService.sink = { json -> runOnUiThread { js("window.__nat&&window.__nat($json)") } }
        // The car may have moved on while we were away: re-read the saved position, then follow playback.
        js("window.__resume&&window.__resume()")
        ReaderService.run(this) { it.emitState() }
    }

    override fun onStop() {
        ReaderService.sink = null
        super.onStop()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == 7) {
            chooser?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data))
            chooser = null
        } else super.onActivityResult(requestCode, resultCode, data)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        web.evaluateJavascript("window.__back ? window.__back() : false") { r ->
            if (r != "true") moveTaskToBack(true)
        }
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }
}
