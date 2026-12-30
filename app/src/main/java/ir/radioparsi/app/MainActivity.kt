package ir.radioparsi.app

import android.app.Activity
import android.app.DownloadManager
import android.net.Uri
import android.os.Environment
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
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.PlaybackException
import androidx.media3.exoplayer.ExoPlayer

class MainActivity : Activity(), RadioPlaybackService.PlaybackListener {
    private lateinit var webView: WebView
    private var radioService: RadioPlaybackService? = null
    private var bound = false
    private var pendingPlay: (() -> Unit)? = null
    private var pendingBackupJson: String? = null

    companion object {
        private const val REQUEST_CREATE_BACKUP = 8101
        private const val REQUEST_OPEN_BACKUP = 8102
        private const val MAX_BACKUP_BYTES = 100_000
    }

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
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        webView.webViewClient = WebViewClient()
        webView.webChromeClient = WebChromeClient()
        webView.addJavascriptInterface(ExoBridge(), "AndroidExo")
        bindService(Intent(this, RadioPlaybackService::class.java), connection, Context.BIND_AUTO_CREATE)
        
        webView.loadUrl("file:///android_asset/radio_parsi.html?v=1.10.5")
    }

    override fun onRecordingState(state: String, message: String) {
        runOnUiThread {
            if (!::webView.isInitialized || isFinishing) return@runOnUiThread
            webView.evaluateJavascript("window.onNativeRecordingState && window.onNativeRecordingState(" + JSONObjectQuote.quote(state) + "," + JSONObjectQuote.quote(message) + ");", null)
        }
    }

    override fun onSleepTimerState(active: Boolean, remainingSeconds: Int, message: String) {
        runOnUiThread {
            if (!::webView.isInitialized || isFinishing) return@runOnUiThread
            webView.evaluateJavascript(
                "window.onNativeSleepTimerState && window.onNativeSleepTimerState($active,$remainingSeconds," + JSONObjectQuote.quote(message) + ");",
                null
            )
        }
    }

    override fun onStateChanged(title: String, state: String, playing: Boolean, error: Boolean, serverIndex: Int, serverCount: Int, serverHost: String, stableSeconds: Long, switchCount: Int, networkAvailable: Boolean) {
        runOnUiThread {
            if (!::webView.isInitialized || isFinishing) return@runOnUiThread
            val safeTitle = JSONObjectQuote.quote(title)
            val safeState = JSONObjectQuote.quote(state)
            webView.evaluateJavascript(
                "window.onNativeExoState && window.onNativeExoState($safeTitle,$safeState,$playing,$error,$serverIndex,$serverCount," +
                    JSONObjectQuote.quote(serverHost) + ",$stableSeconds,$switchCount,$networkAvailable);",
                null
            )
        }
    }

    inner class ExoBridge {
        @JavascriptInterface
        fun shareStation(stationName: String, streamUrl: String) {
            val safeName = stationName.take(120).ifBlank { "رادیو پارسی" }
            val safeUrl = streamUrl.trim().take(2048)
            runOnUiThread {
                val shareText = buildString {
                    append("شنیدن ")
                    append(safeName)
                    append(" در رادیو پارسی")
                    if (safeUrl.startsWith("http://") || safeUrl.startsWith("https://")) {
                        append("\n")
                        append(safeUrl)
                    }
                }
                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, safeName)
                    putExtra(Intent.EXTRA_TEXT, shareText)
                }
                startActivity(Intent.createChooser(sendIntent, "اشتراک‌گذاری رادیو"))
            }
        }

        @JavascriptInterface
        fun saveBackup(backupJson: String) {
            val safeBackup = backupJson.take(MAX_BACKUP_BYTES)
            runOnUiThread {
                pendingBackupJson = safeBackup
                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/json"
                    putExtra(Intent.EXTRA_TITLE, "RadioParsi-Backup.json")
                }
                startActivityForResult(intent, REQUEST_CREATE_BACKUP)
            }
        }

        @JavascriptInterface
        fun restoreBackup() {
            runOnUiThread {
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/json"
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivityForResult(intent, REQUEST_OPEN_BACKUP)
            }
        }

        @JavascriptInterface
        fun setSleepTimer(minutes: Int) {
            runOnUiThread {
                val service = radioService
                if (service != null) service.setSleepTimer(minutes)
                else webView.evaluateJavascript("window.onNativeSleepTimerState && window.onNativeSleepTimerState(false,0,'سرویس پخش آماده نیست')", null)
            }
        }

        @JavascriptInterface
        fun cancelSleepTimer() {
            runOnUiThread {
                val service = radioService
                if (service != null) service.cancelSleepTimer()
                else webView.evaluateJavascript("window.onNativeSleepTimerState && window.onNativeSleepTimerState(false,0,'تایمر فعالی وجود ندارد')", null)
            }
        }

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
        fun downloadFile(url: String, stationName: String) {
            Thread {
                var success = false
                var message = "دانلود این نشانی ممکن نیست"
                var connection: java.net.HttpURLConnection? = null
                try {
                    val uri = Uri.parse(url)
                    if (uri.scheme != "http" && uri.scheme != "https") {
                        throw IllegalArgumentException("نشانی نامعتبر")
                    }
                    if (url.contains(".m3u8", ignoreCase = true)) {
                        throw IllegalArgumentException("فهرست HLS فایل صوتی مستقل نیست")
                    }
                    connection = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                        requestMethod = "HEAD"
                        connectTimeout = 6000
                        readTimeout = 6000
                        instanceFollowRedirects = true
                        setRequestProperty("User-Agent", "RadioParsi/1.4.4")
                    }
                    val code = connection.responseCode
                    val length = connection.contentLength.toLong()
                    val type = connection.contentType.orEmpty().lowercase()
                    if (code !in 200..299 || length <= 0L || length > 200L * 1024L * 1024L) {
                        throw IllegalStateException("این نشانی پخش زنده یا فایل قابل دانلودِ محدود نیست")
                    }
                    if (!(type.startsWith("audio/") || type.contains("octet-stream"))) {
                        throw IllegalStateException("سرور فایل صوتی قابل دانلود ارائه نمی‌کند")
                    }
                    val safeBase = stationName.replace(Regex("[^A-Za-z0-9\\u0600-\\u06FF _-]"), "")
                        .trim().take(55).ifBlank { "radio_parsi_audio" }
                    val path = uri.lastPathSegment.orEmpty()
                    val ext = Regex("\\.(mp3|m4a|aac|ogg|wav|flac)$", RegexOption.IGNORE_CASE)
                        .find(path)?.value?.lowercase() ?: ".mp3"
                    val request = DownloadManager.Request(uri)
                        .setTitle(safeBase + ext)
                        .setDescription("دانلود فایل صوتی از رادیو پارسی")
                        .setMimeType(type)
                        .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                        .setAllowedOverMetered(true)
                        .setAllowedOverRoaming(false)
                        .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, safeBase + ext)
                    val manager = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
                    manager.enqueue(request)
                    success = true
                    message = "دانلود فایل به پوشهٔ Downloads اضافه شد"
                } catch (e: Exception) {
                    message = e.message?.take(140) ?: "دانلود انجام نشد"
                } finally {
                    connection?.disconnect()
                }
                val result = success
                val resultMessage = message
                runOnUiThread {
                    if (::webView.isInitialized && !isFinishing) {
                        webView.evaluateJavascript(
                            "window.onNativeDownloadResult && window.onNativeDownloadResult(" + result + "," + JSONObjectQuote.quote(resultMessage) + ");",
                            null
                        )
                    }
                }
            }.start()
        }

        @JavascriptInterface
        fun startRecording(url: String, stationName: String, durationMinutes: Int) {
            runOnUiThread {
                val service = radioService
                if (service != null) service.startRecording(stationName, url, durationMinutes)
                else webView.evaluateJavascript("window.onNativeRecordingState && window.onNativeRecordingState('error','سرویس ضبط آماده نیست')", null)
            }
        }
        @JavascriptInterface
        fun startRecordingCandidates(urlsJson: String, stationName: String, durationMinutes: Int) {
            val urls = ArrayList<String>()
            try {
                val arr = JSONArray(urlsJson)
                for (i in 0 until arr.length()) {
                    val url = arr.optString(i, "")
                    if (url.startsWith("http://") || url.startsWith("https://")) urls.add(url)
                }
            } catch (_: Exception) { }
            runOnUiThread {
                val service = radioService
                if (service != null) service.startRecording(stationName, urls, durationMinutes)
                else webView.evaluateJavascript("window.onNativeRecordingState && window.onNativeRecordingState('error','سرویس ضبط آماده نیست')", null)
            }
        }
        @JavascriptInterface
        fun checkStation(stationId: String, urlsJson: String) {
            val urls = ArrayList<String>()
            try {
                val arr = JSONArray(urlsJson)
                for (i in 0 until arr.length()) {
                    val url = arr.optString(i, "")
                    if ((url.startsWith("http://") || url.startsWith("https://")) && urls.size < 2) urls.add(url)
                }
            } catch (_: Exception) { }
            Thread {
                var ok = false
                var message = "پاسخی از سرور دریافت نشد"
                for (url in urls) {
                    var connection: java.net.HttpURLConnection? = null
                    try {
                        connection = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                            requestMethod = "GET"
                            connectTimeout = 4500
                            readTimeout = 4500
                            instanceFollowRedirects = true
                            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) RadioParsi/1.5.6")
                            setRequestProperty("Range", "bytes=0-0")
                        }
                        val code = connection.responseCode
                        if (code in 200..299) {
                            ok = true
                            message = "سرور پاسخ‌گو است • HTTP $code"
                            break
                        } else message = "پاسخ سرور: HTTP $code"
                    } catch (_: Exception) {
                        message = "اتصال برقرار نشد"
                    } finally {
                        try { connection?.inputStream?.close() } catch (_: Exception) {}
                        connection?.disconnect()
                    }
                }
                val result = ok
                val resultMessage = message
                runOnUiThread {
                    if (::webView.isInitialized && !isFinishing) {
                        webView.evaluateJavascript(
                            "window.onNativeStationHealth && window.onNativeStationHealth(" +
                                JSONObjectQuote.quote(stationId) + "," + result + "," +
                                JSONObjectQuote.quote(resultMessage) + ");",
                            null
                        )
                    }
                }
            }.start()
        }

        @JavascriptInterface
        fun checkStationAudio(stationId: String, urlsJson: String) {
            val urls = ArrayList<String>()
            try {
                val arr = JSONArray(urlsJson)
                for (i in 0 until arr.length()) {
                    val url = arr.optString(i, "")
                    if ((url.startsWith("http://") || url.startsWith("https://")) && urls.size < 2) urls.add(url)
                }
            } catch (_: Exception) { }
            runOnUiThread {
                val handler = Handler(Looper.getMainLooper())
                var index = 0
                var activePlayer: ExoPlayer? = null
                var candidateTimeout: Runnable? = null
                var stableCheck: Runnable? = null
                var completed = false

                fun finish(ok: Boolean, message: String) {
                    if (completed) return
                    completed = true
                    candidateTimeout?.let { handler.removeCallbacks(it) }
                    stableCheck?.let { handler.removeCallbacks(it) }
                    activePlayer?.release()
                    activePlayer = null
                    if (::webView.isInitialized && !isFinishing) {
                        webView.evaluateJavascript(
                            "window.onNativeStationHealth && window.onNativeStationHealth(" +
                                JSONObjectQuote.quote(stationId) + "," + ok + "," +
                                JSONObjectQuote.quote(message) + ");",
                            null
                        )
                    }
                }

                lateinit var tryNext: () -> Unit
                tryNext = {
                    candidateTimeout?.let { handler.removeCallbacks(it) }
                    stableCheck?.let { handler.removeCallbacks(it) }
                    activePlayer?.release()
                    activePlayer = null
                    if (index >= urls.size) {
                        finish(false, if (urls.isEmpty()) "نشانی صوت معتبر پیدا نشد" else "دریافت یا رمزگشایی صدای رادیو ناموفق بود")
                    } else {
                        val candidateNumber = index + 1
                        val player = try {
                            ExoPlayer.Builder(this@MainActivity).build()
                        } catch (_: Exception) {
                            finish(false, "ساخت پخش‌کننده آزمایشی ناموفق بود")
                            null
                        }
                        if (player != null) {
                            index++
                            activePlayer = player
                            player.volume = 0f
                            player.setAudioAttributes(
                                AudioAttributes.Builder()
                                    .setUsage(C.USAGE_MEDIA)
                                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                                    .build(),
                                false
                            )
                            player.addListener(object : Player.Listener {
                                override fun onIsPlayingChanged(isPlaying: Boolean) {
                                    if (activePlayer !== player || completed) return
                                    if (isPlaying) {
                                        stableCheck?.let { handler.removeCallbacks(it) }
                                        stableCheck = Runnable {
                                            if (activePlayer === player && player.isPlaying) {
                                                finish(true, "دریافت و رمزگشایی صوت تأیید شد • منبع $candidateNumber")
                                            }
                                        }.also { handler.postDelayed(it, 1600) }
                                    } else {
                                        stableCheck?.let { handler.removeCallbacks(it) }
                                        stableCheck = null
                                    }
                                }

                                override fun onPlayerError(error: PlaybackException) {
                                    if (activePlayer === player && !completed) tryNext()
                                }
                            })
                            try {
                                player.setMediaItem(MediaItem.fromUri(urls[candidateNumber - 1]))
                                player.prepare()
                                player.playWhenReady = true
                                candidateTimeout = Runnable {
                                    if (activePlayer === player && !completed) tryNext()
                                }.also { handler.postDelayed(it, 6500) }
                            } catch (_: Exception) {
                                tryNext()
                            }
                        }
                    }
                }
                tryNext()
            }
        }

        @JavascriptInterface
        fun stopRecording() { runOnUiThread { radioService?.stopRecording() } }
        @JavascriptInterface
        fun switchServer() { runOnUiThread { radioService?.switchServer() } }
        @JavascriptInterface
        fun stop() { runOnUiThread { radioService?.stopRadio() } }
        @JavascriptInterface
        fun onWebStateChanged(title: String, playing: Boolean) { /* Web fallback only */ }
    }

    @Deprecated("Deprecated in Android API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data?.data == null) {
            if (requestCode == REQUEST_CREATE_BACKUP) pendingBackupJson = null
            return
        }
        val uri = data.data!!
        when (requestCode) {
            REQUEST_CREATE_BACKUP -> {
                val payload = pendingBackupJson ?: return
                pendingBackupJson = null
                Thread {
                    val message = try {
                        contentResolver.openOutputStream(uri)?.use { output ->
                            output.write(payload.toByteArray(Charsets.UTF_8))
                            output.flush()
                        } ?: throw IllegalStateException("امکان نوشتن فایل وجود ندارد")
                        "نسخهٔ پشتیبان با موفقیت ذخیره شد"
                    } catch (_: Exception) {
                        "ذخیرهٔ فایل پشتیبان انجام نشد"
                    }
                    runOnUiThread {
                        if (::webView.isInitialized && !isFinishing) {
                            webView.evaluateJavascript("window.onNativeBackupResult && window.onNativeBackupResult(" + JSONObjectQuote.quote(message) + ");", null)
                        }
                    }
                }.start()
            }
            REQUEST_OPEN_BACKUP -> {
                Thread {
                    var payload: String? = null
                    val message = try {
                        val bytes = contentResolver.openInputStream(uri)?.use { input ->
                            val output = java.io.ByteArrayOutputStream()
                            val buffer = ByteArray(4096)
                            var total = 0
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                total += count
                                if (total > MAX_BACKUP_BYTES) throw IllegalArgumentException("حجم فایل پشتیبان بیش از حد مجاز است")
                                output.write(buffer, 0, count)
                            }
                            output.toByteArray()
                        } ?: throw IllegalStateException("خواندن فایل ممکن نیست")
                        payload = String(bytes, Charsets.UTF_8)
                        "فایل خوانده شد"
                    } catch (e: Exception) {
                        e.message ?: "خواندن فایل پشتیبان ناموفق بود"
                    }
                    val json = payload
                    runOnUiThread {
                        if (::webView.isInitialized && !isFinishing) {
                            if (json != null) {
                                webView.evaluateJavascript("window.applyUserBackup && window.applyUserBackup(" + JSONObjectQuote.quote(json) + ");", null)
                            } else {
                                webView.evaluateJavascript("window.onNativeBackupResult && window.onNativeBackupResult(" + JSONObjectQuote.quote(message) + ");", null)
                            }
                        }
                    }
                }.start()
            }
        }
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
