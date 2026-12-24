package il.booksvoice.reader

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewAssetLoader

class MainActivity : Activity() {
    private lateinit var web: WebView
    private var chooser: ValueCallback<Array<Uri>>? = null

    /** What the web UI calls (window.NativeBridge). Runs on a WebView thread. */
    inner class Bridge {
        @JavascriptInterface fun hasBook(id: String): Boolean = Store.has(id)
        @JavascriptInterface fun saveBook(id: String, json: String) { try { Store.save(id, json) } catch (e: Exception) {} }
        @JavascriptInterface fun deleteBook(id: String) { Store.delete(id) }
        @JavascriptInterface fun getPos(id: String): String = Store.getPos(id)
        @JavascriptInterface fun info(id: String): String = Store.info(id)
        @JavascriptInterface fun savePos(id: String, chap: Int, idx: Int) {
            Store.savePos(id, chap, idx)
            ReaderService.run(this@MainActivity) { it.externalPos(id, chap, idx) }
        }
        @JavascriptInterface fun keepScreen(on: Boolean) = runOnUiThread {
            if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        @JavascriptInterface fun voices(): String = ReaderService.voicesJson
        @JavascriptInterface fun play(id: String, chap: Int, idx: Int, rate: Double, voice: String) =
            ReaderService.run(this@MainActivity) { it.playAt(id, chap, idx, rate.toFloat(), voice) }
        @JavascriptInterface fun pause() = ReaderService.run(this@MainActivity) { it.pausePlayback() }
        @JavascriptInterface fun setSleep(mode: String, minutes: Int) =
            ReaderService.run(this@MainActivity) { it.setSleep(mode, minutes) }
        @JavascriptInterface fun test(voice: String, rate: Double) =
            ReaderService.run(this@MainActivity) { it.testVoice(voice, rate.toFloat()) }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.init(this)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)

        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this)).build()
        web = WebView(this)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            cacheMode = WebSettings.LOAD_DEFAULT
            mediaPlaybackRequiresUserGesture = false
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)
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
    }

    override fun onStart() {
        super.onStart()
        ReaderService.sink = { json ->
            runOnUiThread { web.evaluateJavascript("window.__nat&&window.__nat($json)", null) }
        }
        // The car may have moved on while we were away: re-read the saved position, then follow playback.
        web.evaluateJavascript("window.__resume&&window.__resume()", null)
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
