package ir.radioparsi.app

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray

class MainActivity : Activity(), RadioPlaybackService.PlaybackListener {
    private lateinit var webView: WebView
    private var radioService: RadioPlaybackService? = null
    private var bound = false
    private var pendingPlay: (() -> Unit)? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val local = binder as RadioPlaybackService.LocalBinder
            radioService = local.getService()
            radioService?.setListener(this@MainActivity)
            bound = true
            pendingPlay?.invoke()
            pendingPlay = null
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            radioService?.setListener(null)
            radioService = null
            bound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2401)
        }
        webView = WebView(this)
        setContentView(webView)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            cacheMode = WebSettings.LOAD_NO_CACHE
        }
        webView.webViewClient = WebViewClient()
        webView.webChromeClient = WebChromeClient()
        webView.addJavascriptInterface(ExoBridge(), "AndroidExo")
        bindService(Intent(this, RadioPlaybackService::class.java), connection, Context.BIND_AUTO_CREATE)
        webView.clearCache(true)
        webView.loadUrl("file:///android_asset/radio_parsi.html?v=1.3.3")
    }

    override fun onStateChanged(title: String, state: String, playing: Boolean, error: Boolean) {
        runOnUiThread {
            if (!::webView.isInitialized || isFinishing) return@runOnUiThread
            val safeTitle = JSONObjectQuote.quote(title)
            val safeState = JSONObjectQuote.quote(state)
            webView.evaluateJavascript(
                "window.onNativeExoState && window.onNativeExoState($safeTitle,$safeState,$playing,$error);",
                null
            )
        }
    }

    inner class ExoBridge {
        @JavascriptInterface
        fun playUrls(title: String, urlsJson: String, startIndex: Int) {
            val urls = ArrayList<String>()
            try {
                val arr = JSONArray(urlsJson)
                for (i in 0 until arr.length()) {
                    val url = arr.optString(i, "")
                    if (url.startsWith("http://") || url.startsWith("https://")) urls.add(url)
                }
            } catch (_: Exception) { }
            runOnUiThread {
                val intent = Intent(this@MainActivity, RadioPlaybackService::class.java)
                startService(intent)
                val play: () -> Unit = {
                    radioService?.playCandidates(title, urls, startIndex)
                    Unit
                }
                if (radioService != null) play() else pendingPlay = play
            }
        }
        @JavascriptInterface
        fun switchServer() { runOnUiThread { radioService?.switchServer() } }
        @JavascriptInterface
        fun stop() { runOnUiThread { radioService?.stopRadio() } }
        @JavascriptInterface
        fun onWebStateChanged(title: String, playing: Boolean) { /* Web fallback only */ }
    }

    override fun onDestroy() {
        if (bound) {
            radioService?.setListener(null)
            unbindService(connection)
            bound = false
        }
        webView.destroy()
        super.onDestroy()
    }
}

private object JSONObjectQuote {
    fun quote(value: String): String = org.json.JSONObject.quote(value)
}
