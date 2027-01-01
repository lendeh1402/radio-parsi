package ir.radioparsi.app

import android.app.Notification
import android.net.Uri
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.provider.MediaStore
import android.os.Environment
import java.net.URL
import java.net.HttpURLConnection
import java.util.concurrent.atomic.AtomicBoolean
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import androidx.core.app.NotificationCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultLoadControl
import org.json.JSONArray
import kotlin.math.exp

class RadioPlaybackService : Service() {
    interface PlaybackListener {
        fun onStateChanged(title: String, state: String, playing: Boolean, error: Boolean, serverIndex: Int, serverCount: Int, serverHost: String, stableSeconds: Long, switchCount: Int, networkAvailable: Boolean)
        fun onRecordingState(state: String, message: String)
        fun onSleepTimerState(active: Boolean, remainingSeconds: Int, message: String)
    }

    inner class LocalBinder : Binder() {
        fun getService(): RadioPlaybackService = this@RadioPlaybackService
    }

    private val binder = LocalBinder()
    private var player: ExoPlayer? = null
    private lateinit var sharedHttpFactory: DefaultHttpDataSource.Factory
    private var listener: PlaybackListener? = null
    private var candidates: List<String> = emptyList()
    private var currentIndex = 0
    private var stationTitle = ""
    private var lastError = false
    private var lastFailureDetail = ""
    private val failureReports = mutableListOf<String>()
    private val timeoutHandler = Handler(Looper.getMainLooper())
    private var sleepTimerRunnable: Runnable? = null
    private var sleepTimerEndAt = 0L
    private var candidateTimeout: Runnable? = null
    private var stallRecovery: Runnable? = null
    private var audioUnderrunRecovery: Runnable? = null
    private var lastAudioPositionAdvancingAt = 0L
    private var candidateHasPlayed = false
    private var candidateFailureRecorded = false
    private var candidateStartedAt = 0L
    private var candidatePlayingSince = 0L
    private var candidateLatencyRecorded = false
    private var serverSwitchCount = 0

    private fun candidateMetricKey(url: String): String {
        val host = try { Uri.parse(url).host?.lowercase().orEmpty() } catch (_: Exception) { "" }
        val station = stationTitle.trim().lowercase().replace(Regex("\\s+"), "_")
        return "metric_${station}_${host}".take(180)
    }

    private fun metricPrefs() = getSharedPreferences("radio_server_metrics", MODE_PRIVATE)

    private fun serverScore(url: String): Double {
        val p = metricPrefs()
        val key = candidateMetricKey(url)
        val successes = p.getInt("${key}_ok", 0)
        val failures = p.getInt("${key}_fail", 0)
        val latency = p.getLong("${key}_latency", 0L)
        val samples = p.getInt("${key}_samples", 0)
        val stableSeconds = p.getLong("${key}_stable", 0L)
        val lastActivity = p.getLong("${key}_last_activity_at", 0L)
        val lastSuccess = p.getLong("${key}_last_success_at", 0L)
        val lastFailure = p.getLong("${key}_last_failure_at", 0L)
        if (successes == 0 && failures == 0) return 0.0

        val now = System.currentTimeMillis()
        val historyAge = if (lastActivity > 0L) (now - lastActivity).coerceAtLeast(0L) else 0L
        // Old history gradually loses influence so a server can earn its way back.
        val historyWeight = if (lastActivity > 0L) exp(-historyAge.toDouble() / HISTORY_DECAY_MS) else 1.0
        val averageLatency = if (samples > 0) latency.toDouble() / samples else 15000.0
        val historicalScore = successes * 3.0 - failures * 4.0 +
            (stableSeconds.coerceAtMost(1800L) / 60.0) -
            (averageLatency / 10000.0)

        val recentSuccessBoost = if (lastSuccess > 0L) {
            4.0 * exp(-((now - lastSuccess).coerceAtLeast(0L).toDouble() / RECENT_SUCCESS_DECAY_MS))
        } else 0.0
        val recentFailurePenalty = if (lastFailure > 0L) {
            8.0 * exp(-((now - lastFailure).coerceAtLeast(0L).toDouble() / RECENT_FAILURE_DECAY_MS))
        } else 0.0
        return historicalScore * historyWeight + recentSuccessBoost - recentFailurePenalty
    }

    private fun isServerInCooldown(url: String): Boolean {
        val until = metricPrefs().getLong("${candidateMetricKey(url)}_cooldown_until", 0L)
        return until > System.currentTimeMillis()
    }

    private fun rankCandidates(urls: List<String>): List<String> {
        // Rank by the station-specific history first, then try each host only once.
        // Several stream paths on the same host usually fail together; retrying
        // each path wastes time without reaching a genuinely different server.
        val ranked = urls.withIndex().sortedWith(
            compareBy<IndexedValue<String>> { isServerInCooldown(it.value) }
                .thenByDescending { serverScore(it.value) }
                .thenBy { it.index }
        )
        val seenHosts = mutableSetOf<String>()
        return ranked.filter { candidate ->
            val host = try { Uri.parse(candidate.value).host?.lowercase().orEmpty() } catch (_: Exception) { "" }
            val key = host.ifBlank { candidate.value.trim().lowercase() }
            key.isNotBlank() && seenHosts.add(key)
        }.map { it.value }
    }

    private fun recordCandidateSuccess() {
        if (candidateLatencyRecorded) return
        val url = candidates.getOrNull(currentIndex) ?: return
        val key = candidateMetricKey(url)
        val p = metricPrefs()
        val elapsed = (System.currentTimeMillis() - candidateStartedAt).coerceAtLeast(0L)
        val samples = p.getInt("${key}_samples", 0)
        p.edit()
            .putInt("${key}_ok", p.getInt("${key}_ok", 0) + 1)
            .putInt("${key}_samples", samples + 1)
            .putLong("${key}_latency", p.getLong("${key}_latency", 0L) + elapsed)
            .putLong("${key}_last_activity_at", System.currentTimeMillis())
            .putLong("${key}_last_success_at", System.currentTimeMillis())
            .remove("${key}_cooldown_until")
            .apply()
        candidateLatencyRecorded = true
    }

    private fun recordCandidateFailure(detail: String) {
        if (candidateFailureRecorded) return
        val url = candidates.getOrNull(currentIndex) ?: return
        val key = candidateMetricKey(url)
        val p = metricPrefs()
        val stable = if (candidatePlayingSince > 0L)
            ((System.currentTimeMillis() - candidatePlayingSince) / 1000L).coerceAtLeast(0L) else 0L
        val failureStreak = (p.getInt("${key}_failure_streak", 0) + 1).coerceAtMost(10)
        val cooldownMultiplier = 1L shl (failureStreak - 1).coerceAtMost(4)
        val cooldownMs = (SERVER_COOLDOWN_MS * cooldownMultiplier).coerceAtMost(MAX_SERVER_COOLDOWN_MS)
        p.edit()
            .putInt("${key}_fail", p.getInt("${key}_fail", 0) + 1)
            .putInt("${key}_failure_streak", failureStreak)
            .putLong("${key}_stable", p.getLong("${key}_stable", 0L) + stable)
            .putLong("${key}_cooldown_until", System.currentTimeMillis() + cooldownMs)
            .putLong("${key}_last_activity_at", System.currentTimeMillis())
            .putLong("${key}_last_failure_at", System.currentTimeMillis())
            .apply()
        candidateFailureRecorded = true
        candidatePlayingSince = 0L
    }

    private fun recordStableSession() {
        if (candidatePlayingSince <= 0L) return
        val url = candidates.getOrNull(currentIndex) ?: return
        val key = candidateMetricKey(url)
        val p = metricPrefs()
        val stable = ((System.currentTimeMillis() - candidatePlayingSince) / 1000L).coerceAtLeast(0L)
        val editor = p.edit().putLong("${key}_stable", p.getLong("${key}_stable", 0L) + stable)
        if (stable >= STABLE_SESSION_RESET_SECONDS) {
            editor.putInt("${key}_failure_streak", 0)
        }
        editor.apply()
        candidatePlayingSince = 0L
    }

    private var playbackRequested = false
    private var waitingForNetwork = false
    private var retryWhenNetworkReturns: Runnable? = null
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    // Persist the active station so Android can restore playback if it reclaims
    // the foreground service while the screen is off.
    private fun persistPlaybackState(active: Boolean) {
        val prefs = getSharedPreferences(PLAYBACK_STATE_PREFS, MODE_PRIVATE)
        if (!active) {
            prefs.edit().clear().apply()
            return
        }
        val urlsJson = JSONArray().apply { candidates.forEach { put(it) } }.toString()
        prefs.edit()
            .putBoolean("active", true)
            .putString("station", stationTitle)
            .putString("urls", urlsJson)
            .putInt("index", currentIndex)
            .apply()
    }

    private fun restorePlaybackState(): Boolean {
        val prefs = getSharedPreferences(PLAYBACK_STATE_PREFS, MODE_PRIVATE)
        if (!prefs.getBoolean("active", false)) return false
        val savedTitle = prefs.getString("station", "").orEmpty()
        val savedUrls = prefs.getString("urls", "").orEmpty()
        val restored = mutableListOf<String>()
        try {
            val array = JSONArray(savedUrls)
            for (i in 0 until array.length()) {
                val url = array.optString(i, "")
                if (url.startsWith("http://") || url.startsWith("https://")) restored.add(url)
            }
        } catch (_: Exception) {
            prefs.edit().clear().apply()
            return false
        }
        if (savedTitle.isBlank() || restored.isEmpty()) {
            prefs.edit().clear().apply()
            return false
        }
        stationTitle = savedTitle
        candidates = restored
        val savedIndex = prefs.getInt("index", 0)
        currentIndex = if (savedIndex in candidates.indices) savedIndex else 0
        playbackRequested = true
        waitingForNetwork = false
        lastError = false
        failureReports.clear()
        return true
    }

    private fun cancelNetworkRetry() {
        retryWhenNetworkReturns?.let { timeoutHandler.removeCallbacks(it) }
        retryWhenNetworkReturns = null
    }

    private fun retryPlaybackAfterNetworkReturns() {
        if (!playbackRequested || !waitingForNetwork || candidates.isEmpty()) return
        cancelNetworkRetry()
        waitingForNetwork = false
        currentIndex = 0
        persistPlaybackState(true)
        failureReports.clear()
        lastFailureDetail = ""
        lastError = false
        publish("اینترنت برگشته؛ اتصال دوباره در حال انجام است...", false, false)
        playCurrent()
    }

    private fun waitForNetworkAndRetry() {
        waitingForNetwork = true
        lastError = true
        publish("همه سرورها موقتاً در دسترس نیستند؛ منتظر بازگشت اینترنت...", false, true)
        updateNotification()
        cancelNetworkRetry()
        retryWhenNetworkReturns = Runnable {
            retryWhenNetworkReturns = null
            if (playbackRequested && waitingForNetwork) retryPlaybackAfterNetworkReturns()
        }.also { timeoutHandler.postDelayed(it, NETWORK_RETRY_INTERVAL_MS) }
    }

    private fun registerNetworkMonitor() {
        val manager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        connectivityManager = manager
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                timeoutHandler.post {
                    retryPlaybackAfterNetworkReturns()
                    publish(if (player?.isPlaying == true) "در حال پخش" else "اتصال اینترنت برقرار شد", player?.isPlaying == true, false)
                }
            }

            override fun onLost(network: Network) {
                timeoutHandler.post {
                    val stillPlaying = player?.isPlaying == true
                    publish("اتصال اینترنت قطع شد", stillPlaying, true)
                }
            }
        }
        networkCallback = callback
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                manager.registerDefaultNetworkCallback(callback)
            } else {
                val request = NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build()
                manager.registerNetworkCallback(request, callback)
            }
        } catch (_: Exception) {
            networkCallback = null
        }
    }
    @Volatile private var recordingStop = AtomicBoolean(false)
    @Volatile private var recordingThread: Thread? = null

    private fun cancelCandidateTimeout() {
        candidateTimeout?.let { timeoutHandler.removeCallbacks(it) }
        candidateTimeout = null
    }

    private fun cancelStallRecovery() {
        stallRecovery?.let { timeoutHandler.removeCallbacks(it) }
        stallRecovery = null
    }

    private fun cancelAudioUnderrunRecovery() {
        audioUnderrunRecovery?.let { timeoutHandler.removeCallbacks(it) }
        audioUnderrunRecovery = null
    }

    private fun scheduleAudioUnderrunRecovery() {
        if (!candidateHasPlayed || player?.playWhenReady != true || audioUnderrunRecovery != null) return
        val stalledIndex = currentIndex
        val underrunAt = System.currentTimeMillis()
        audioUnderrunRecovery = Runnable {
            audioUnderrunRecovery = null
            val exo = player
            if (exo != null && currentIndex == stalledIndex && candidateHasPlayed && playbackRequested && exo.playWhenReady && lastAudioPositionAdvancingAt < underrunAt) {
                lastFailureDetail = "خروجی صوت پس از کمبود داده بیش از ۸ ثانیه بازیابی نشد"
                recordCandidateFailure(lastFailureDetail)
                val host = Uri.parse(candidates.getOrNull(currentIndex).orEmpty()).host ?: "نامشخص"
                failureReports.add("${currentIndex + 1}) $host: $lastFailureDetail")
                publish("صدای سرور قطع شده؛ تلاش برای سرور جایگزین...", false, false)
                playNextCandidate()
            }
        }.also { timeoutHandler.postDelayed(it, AUDIO_UNDERRUN_TIMEOUT_MS) }
    }

    private fun scheduleStallRecovery() {
        if (!candidateHasPlayed || player?.playWhenReady != true || stallRecovery != null) return
        val stalledIndex = currentIndex
        stallRecovery = Runnable {
            stallRecovery = null
            val exo = player
            if (exo != null && currentIndex == stalledIndex && candidateHasPlayed && exo.playWhenReady && !exo.isPlaying && exo.playbackState == Player.STATE_BUFFERING) {
                lastFailureDetail = "دریافت صدا پس از شروع پخش متوقف شد"
                recordCandidateFailure(lastFailureDetail)
                val host = Uri.parse(candidates.getOrNull(currentIndex).orEmpty()).host ?: "نامشخص"
                failureReports.add("${currentIndex + 1}) $host: $lastFailureDetail")
                publish("ارتباط ناپایدار است؛ تلاش برای سرور جایگزین...", false, false)
                playNextCandidate()
            }
        }.also { timeoutHandler.postDelayed(it, CANDIDATE_STALL_TIMEOUT_MS) }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        registerNetworkMonitor()
        // Use Android's configured network resolver. DoH endpoints were unreachable
        // on the tested carrier, so do not force Google/Cloudflare DNS here.
        // Playback and recording must use the exact same HTTP stack and user-agent.
        sharedHttpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(Util.getUserAgent(this, "RadioParsi"))
            .setConnectTimeoutMs(10000)
            .setReadTimeoutMs(45000)
            .setAllowCrossProtocolRedirects(true)
            .setDefaultRequestProperties(mapOf("Accept" to "*/*", "Icy-MetaData" to "0"))
        val sharedDataSourceFactory = DefaultDataSource.Factory(this, sharedHttpFactory)
        val radioLoadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(45000, 120000, 6000, 18000)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        player = ExoPlayer.Builder(this)
            .setLoadControl(radioLoadControl)
            .setMediaSourceFactory(DefaultMediaSourceFactory(sharedDataSourceFactory))
            .build().also { exo ->
            // Keep CPU and Wi-Fi active while the foreground radio service recovers
            // from weak-network interruptions with the screen off.
            exo.setWakeMode(C.WAKE_MODE_NETWORK)
            exo.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                true
            )
            exo.addAnalyticsListener(object : AnalyticsListener {
                override fun onAudioUnderrun(
                    eventTime: AnalyticsListener.EventTime,
                    bufferSize: Int,
                    bufferSizeMs: Long,
                    elapsedSinceLastFeedMs: Long
                ) {
                    scheduleAudioUnderrunRecovery()
                }

                override fun onAudioPositionAdvancing(
                    eventTime: AnalyticsListener.EventTime,
                    playoutStartSystemTimeMs: Long
                ) {
                    lastAudioPositionAdvancingAt = System.currentTimeMillis()
                    cancelAudioUnderrunRecovery()
                }
            })
            exo.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (isPlaying) {
                        if (!candidateHasPlayed) {
                            candidateHasPlayed = true
                            candidatePlayingSince = System.currentTimeMillis()
                            recordCandidateSuccess()
                        }
                        cancelCandidateTimeout()
                        cancelStallRecovery()
                        lastError = false
                        publish("در حال پخش", true, false)
                        updateNotification()
                    } else if (exo.playbackState == Player.STATE_ENDED) {
                        publish("پخش به پایان رسید", false, false)
                    }
                }
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_BUFFERING) scheduleStallRecovery()
                    else if (playbackState == Player.STATE_READY || playbackState == Player.STATE_ENDED || playbackState == Player.STATE_IDLE) cancelStallRecovery()
                }
                override fun onPlayerError(error: PlaybackException) {
                    cancelCandidateTimeout()
                    cancelStallRecovery()
                    val failedHost = Uri.parse(candidates.getOrNull(currentIndex).orEmpty()).host ?: "نامشخص"
                    lastFailureDetail = describePlaybackError(error)
                    recordCandidateFailure(lastFailureDetail)
                    failureReports.add("${currentIndex + 1}) $failedHost: $lastFailureDetail")
                    publish("خطای سرور ${currentIndex + 1} از ${candidates.size}: $failedHost • $lastFailureDetail", false, false)
                    playNextCandidate()
                }
            })
        }
        restoreSleepTimer()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // START_STICKY restarts arrive with a null intent. Restore the last station
        // and promote the service immediately before attempting network playback.
        if (intent == null && restorePlaybackState()) {
            startForeground(NOTIFICATION_ID, buildNotification())
            timeoutHandler.postDelayed({
                if (playbackRequested && candidates.isNotEmpty() && player?.isPlaying != true) {
                    publish("بازیابی خودکار پخش پس‌زمینه...", false, false)
                    playCurrent()
                }
            }, SERVICE_RESTORE_DELAY_MS)
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    fun setListener(value: PlaybackListener?) {
        listener = value
        if (value != null && stationTitle.isNotBlank()) {
            val playing = player?.isPlaying == true
            publish(if (playing) "در حال پخش" else "در حال اتصال", playing, lastError)
        }
        if (value != null) {
            val remaining = sleepTimerRemainingSeconds()
            value.onSleepTimerState(
                remaining > 0,
                remaining,
                if (remaining > 0) "تایمر خواب فعال است • حدود " + ((remaining + 59) / 60) + " دقیقه باقی مانده" else ""
            )
        }
    }

    fun playCandidates(title: String, urls: List<String>, startIndex: Int) {
        playbackRequested = true
        waitingForNetwork = false
        cancelNetworkRetry()
        stationTitle = title
        serverSwitchCount = 0
        candidates = if (startIndex <= 0) rankCandidates(urls) else urls
        currentIndex = startIndex.coerceAtLeast(0)
        persistPlaybackState(true)
        lastError = false
        lastFailureDetail = ""
        failureReports.clear()
        if (candidates.isEmpty() || currentIndex >= candidates.size) {
            lastError = true
            publish("نشانی پخش معتبر پیدا نشد", false, true)
            return
        }
        startForeground(NOTIFICATION_ID, buildNotification())
        playCurrent()
    }

    private fun playCurrent() {
        val exo = player ?: return
        if (currentIndex !in candidates.indices) {
            lastError = true
            publish("پخش این شبکه ممکن نشد؛ سرور دیگری را امتحان کنید", false, true)
            stopForeground(true)
            return
        }
        val url = candidates[currentIndex]
        persistPlaybackState(true)
        candidateHasPlayed = false
        candidateFailureRecorded = false
        candidateLatencyRecorded = false
        candidateStartedAt = System.currentTimeMillis()
        candidatePlayingSince = 0L
        cancelCandidateTimeout()
        cancelStallRecovery()
        cancelAudioUnderrunRecovery()
        lastAudioPositionAdvancingAt = 0L
        publish("در حال اتصال", false, false)
        updateNotification()
        val timedIndex = currentIndex
        candidateTimeout = Runnable {
            if (player?.isPlaying != true && currentIndex == timedIndex) {
                lastFailureDetail = "مهلت ۱۸ ثانیه‌ای اتصال تمام شد"
                recordCandidateFailure(lastFailureDetail)
                val timedHost = Uri.parse(candidates.getOrNull(currentIndex).orEmpty()).host ?: "نامشخص"
                failureReports.add("${currentIndex + 1}) $timedHost: $lastFailureDetail")
                playNextCandidate()
            }
        }.also { timeoutHandler.postDelayed(it, CANDIDATE_TIMEOUT_MS) }
        exo.stop()
        exo.clearMediaItems()
        exo.setMediaItem(MediaItem.fromUri(url))
        exo.prepare()
        exo.playWhenReady = true
    }

    private fun playNextCandidate() {
        cancelCandidateTimeout()
        if (currentIndex + 1 < candidates.size) serverSwitchCount++
        currentIndex++
        persistPlaybackState(true)
        if (currentIndex < candidates.size) {
            playCurrent()
        } else {
            lastError = true
            val report = failureReports.joinToString(" | ").take(420)
            publish(if (report.isBlank()) "اتصال ناموفق بود؛ تلاش مجدد ادامه دارد" else "گزارش سرورها: " + report + " • تلاش مجدد پس از بازگشت اینترنت", false, true)
            waitForNetworkAndRetry()
        }
    }

    fun switchServer() {
        if (candidates.isEmpty()) return
        recordStableSession()
        cancelStallRecovery()
        serverSwitchCount++
        currentIndex = (currentIndex + 1) % candidates.size
        lastError = false
        lastFailureDetail = ""
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForeground(NOTIFICATION_ID, buildNotification())
        }
        playCurrent()
    }

    fun startRecording(title: String, streamUrl: String, durationMinutes: Int) =
        startRecording(title, listOf(streamUrl), durationMinutes)

    fun startRecording(title: String, streamUrls: List<String>, durationMinutes: Int) {
        val validUrls = streamUrls.distinct().filter { it.startsWith("http://") || it.startsWith("https://") }
        if (recordingThread?.isAlive == true) { listener?.onRecordingState("error", "ضبط دیگری در حال انجام است"); return }
        if (validUrls.isEmpty()) { listener?.onRecordingState("error", "نشانی پخش معتبر نیست"); return }
        val streamUrl = validUrls.first()
        val minutes = durationMinutes.coerceIn(1, 120)
        recordingStop = AtomicBoolean(false)
        listener?.onRecordingState("recording", "ضبط " + minutes + " دقیقه‌ای آغاز شد")
        recordingThread = Thread {
            var itemUri: android.net.Uri? = null
            try {
                val safe = title.replace(Regex("[^A-Za-z0-9\\u0600-\\u06FF _-]"), "").trim().take(55).ifBlank { "RadioParsi" }
                val isHls = validUrls.any { it.contains(".m3u8", ignoreCase = true) }
                val extension = if (isHls) "ts" else guessAudioExtension(streamUrl)
                val displayName = safe + "_" + System.currentTimeMillis() + "." + extension
                val mime = when (extension) { "mp3" -> "audio/mpeg"; "aac" -> "audio/aac"; "ogg" -> "audio/ogg"; "m4a" -> "audio/mp4"; "mp4" -> "video/mp4"; else -> "video/mp2t" }
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/RadioParsi")
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                }
                itemUri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IllegalStateException("ساخت فایل در پوشه دانلودها ممکن نشد")
                contentResolver.openOutputStream(itemUri!!, "w")!!.use { output ->
                    val deadline = System.currentTimeMillis() + minutes * 60_000L
                    if (isHls) recordHlsWithFallback(validUrls, output, deadline) else recordDirect(streamUrl, output, deadline)
                    output.flush()
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                    contentResolver.update(itemUri!!, done, null, null)
                }
                listener?.onRecordingState("done", "ضبط ذخیره شد: Downloads/RadioParsi/" + displayName)
            } catch (e: Exception) {
                itemUri?.let { try { contentResolver.delete(it, null, null) } catch (_: Exception) {} }
                listener?.onRecordingState("error", e.message?.take(160) ?: "ضبط ناموفق بود")
            } finally { recordingThread = null }
        }.apply { name = "RadioParsiRecorder"; start() }
    }

    private fun recordHlsWithFallback(urls: List<String>, output: java.io.OutputStream, deadline: Long) {
        val candidates = urls.filter { it.contains(".m3u8", ignoreCase = true) }
        if (candidates.isEmpty()) throw IllegalStateException("نشانی HLS جایگزین پیدا نشد")
        val failures = mutableListOf<String>()
        for ((index, candidate) in candidates.withIndex()) {
            if (recordingStop.get() || System.currentTimeMillis() >= deadline) break
            val temp = java.io.File.createTempFile("rp_hls_", ".ts", cacheDir)
            try {
                java.io.FileOutputStream(temp).use { staged ->
                    recordHls(candidate, staged, deadline)
                    staged.flush()
                }
                temp.inputStream().use { input ->
                    val buffer = ByteArray(32768)
                    while (true) { val count = input.read(buffer); if (count < 0) break; output.write(buffer, 0, count) }
                }
                return
            } catch (e: Exception) {
                failures.add("منبع " + (index + 1) + ": " + (e.message ?: e.javaClass.simpleName).take(100))
                if (recordingStop.get()) throw e
            } finally {
                try { temp.delete() } catch (_: Exception) {}
            }
        }
        throw IllegalStateException(if (failures.isEmpty()) "هیچ منبع HLS قابل استفاده نبود" else failures.joinToString(" | ").take(150))
    }
    fun stopRecording() {
        recordingStop.set(true)
        listener?.onRecordingState("stopping", "در حال پایان دادن و ذخیره ضبط...")
    }

    private fun guessAudioExtension(url: String): String {
        val path = Uri.parse(url).lastPathSegment.orEmpty().lowercase()
        return when {
            path.endsWith(".mp3") -> "mp3"
            path.endsWith(".aac") -> "aac"
            path.endsWith(".ogg") || path.endsWith(".opus") -> "ogg"
            path.endsWith(".m4a") || path.endsWith(".mp4") -> "m4a"
            else -> "mp3"
        }
    }

    // Reuse the exact HTTP factory injected into ExoPlayer playback.
    private fun recorderDataSource(): DataSource = sharedHttpFactory.createDataSource()

    // Match ExoPlayer's own HLS requests exactly. Do not inject Referer or Origin:
    // some IRIB/CDN edge nodes reject recorder requests when these differ from
    // the headers used by the active player.
    private fun hlsRequestSpec(url: String, playlistUrl: String): DataSpec =
        DataSpec.Builder()
            .setUri(Uri.parse(url))
            .build()

    private fun readHls(url: String, sourcePlaylistUrl: String): List<String> {
        val source = recorderDataSource()
        try {
            source.open(hlsRequestSpec(url, sourcePlaylistUrl))
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(16384)
            while (true) {
                val count = source.read(buffer, 0, buffer.size)
                if (count == -1) break
                output.write(buffer, 0, count)
            }
            return output.toString(Charsets.UTF_8.name()).lineSequence().toList()
        } catch (e: Exception) {
            throw IllegalStateException("دریافت فهرست HLS ناموفق بود: " + (e.message ?: e.javaClass.simpleName).take(100), e)
        } finally {
            try { source.close() } catch (_: Exception) {}
        }
    }

    private fun writeSegment(url: String, output: java.io.OutputStream, sourcePlaylistUrl: String) {
        val source = recorderDataSource()
        try {
            source.open(hlsRequestSpec(url, sourcePlaylistUrl))
            val buffer = ByteArray(32768)
            while (true) {
                if (recordingStop.get()) break
                val count = source.read(buffer, 0, buffer.size)
                if (count == -1) break
                output.write(buffer, 0, count)
            }
        } catch (e: Exception) {
            throw IllegalStateException("دریافت قطعه HLS ناموفق بود: " + (e.message ?: e.javaClass.simpleName).take(100), e)
        } finally {
            try { source.close() } catch (_: Exception) {}
        }
    }

    private fun recordDirect(url: String, output: java.io.OutputStream, deadline: Long) {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000
            readTimeout = 25000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", Util.getUserAgent(this@RadioPlaybackService, "ExoPlayer"))
            setRequestProperty("Accept", "audio/*, application/vnd.apple.mpegurl, application/x-mpegURL, */*")
            setRequestProperty("Icy-MetaData", "0")
        }
        try {
            connection.connect()
            if (connection.responseCode !in 200..299) {
                throw IllegalStateException("پاسخ سرور برای ضبط: HTTP " + connection.responseCode)
            }
            val type = connection.contentType.orEmpty().lowercase()
            if (type.contains("mpegurl") || type.contains("vnd.apple")) {
                recordHls(url, output, deadline)
                return
            }
            connection.inputStream.use { input ->
                val buffer = ByteArray(32768)
                while (!recordingStop.get() && System.currentTimeMillis() < deadline) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun recordHls(url: String, output: java.io.OutputStream, deadline: Long) {
        // Preserve the station's original playlist as Referer/Origin for all HLS requests.
        val sourcePlaylistUrl = url
        var mediaUrl = url
        var activePlaylistUrl = url
        var lines = readHls(mediaUrl, activePlaylistUrl)
        if (lines.none { it.startsWith("#EXTINF") }) {
            val variants = lines.indices.filter { lines[it].startsWith("#EXT-X-STREAM-INF") && it + 1 < lines.size }
            if (variants.isEmpty()) throw IllegalStateException("فهرست HLS معتبر پیدا نشد")
            val best = variants.maxByOrNull { Regex("BANDWIDTH=(\\d+)").find(lines[it])?.groupValues?.get(1)?.toLongOrNull() ?: 0L }!!
            mediaUrl = URL(URL(mediaUrl), lines[best + 1].trim()).toString()
            activePlaylistUrl = mediaUrl
            lines = readHls(mediaUrl, activePlaylistUrl)
        }
        val downloaded = HashSet<String>()
        var mapWritten = false
        var anySegment = false
        while (!recordingStop.get() && System.currentTimeMillis() < deadline) {
            val base = URL(mediaUrl)
            val key = lines.firstOrNull { it.startsWith("#EXT-X-KEY") }
            if (key != null && !key.contains("METHOD=NONE")) throw IllegalStateException("این پخش HLS رمزگذاری شده است و در این نسخه قابل ضبط نیست")
            val map = lines.firstOrNull { it.startsWith("#EXT-X-MAP:") }
            if (map != null && !mapWritten) {
                val init = Regex("URI=\"([^\"]+)\"").find(map)?.groupValues?.get(1) ?: throw IllegalStateException("بخش آغازین HLS شناسایی نشد")
                writeSegment(URL(base, init).toString(), output, activePlaylistUrl)
                mapWritten = true
            }
            for (segment in lines.filter { it.isNotBlank() && !it.startsWith("#") }) {
                if (recordingStop.get() || System.currentTimeMillis() >= deadline) break
                val absolute = URL(base, segment.trim()).toString()
                if (downloaded.add(absolute)) { writeSegment(absolute, output, activePlaylistUrl); anySegment = true }
            }
            if (lines.any { it.startsWith("#EXT-X-ENDLIST") } || recordingStop.get() || System.currentTimeMillis() >= deadline) break
            Thread.sleep(1800)
            lines = readHls(mediaUrl, activePlaylistUrl)
        }
        if (!anySegment) throw IllegalStateException("در مدت ضبط هیچ قطعه صوتی دریافت نشد")
    }

    private fun sleepTimerPrefs() = getSharedPreferences(SLEEP_TIMER_PREFS, MODE_PRIVATE)

    private fun sleepTimerRemainingSeconds(): Int {
        val remainingMs = sleepTimerEndAt - System.currentTimeMillis()
        return if (remainingMs > 0L) ((remainingMs + 999L) / 1000L).toInt() else 0
    }

    private fun cancelSleepTimerInternal() {
        sleepTimerRunnable?.let { timeoutHandler.removeCallbacks(it) }
        sleepTimerRunnable = null
        sleepTimerEndAt = 0L
        sleepTimerPrefs().edit().remove(SLEEP_TIMER_END_AT_KEY).apply()
    }

    private fun scheduleSleepTimer() {
        sleepTimerRunnable?.let { timeoutHandler.removeCallbacks(it) }
        sleepTimerRunnable = null
        val expectedEndAt = sleepTimerEndAt
        if (expectedEndAt <= 0L) return
        val delay = (expectedEndAt - System.currentTimeMillis()).coerceAtLeast(0L)
        sleepTimerRunnable = Runnable {
            sleepTimerRunnable = null
            if (sleepTimerEndAt == expectedEndAt) {
                cancelSleepTimerInternal()
                if (playbackRequested) {
                    stopRadioWithReason("تایمر خواب به پایان رسید؛ پخش متوقف شد")
                } else {
                    listener?.onSleepTimerState(false, 0, "زمان تایمر به پایان رسید")
                }
            }
        }.also { timeoutHandler.postDelayed(it, delay) }
    }

    private fun restoreSleepTimer() {
        sleepTimerEndAt = sleepTimerPrefs().getLong(SLEEP_TIMER_END_AT_KEY, 0L)
        if (sleepTimerEndAt <= 0L) return
        if (sleepTimerEndAt <= System.currentTimeMillis()) {
            cancelSleepTimerInternal()
            return
        }
        scheduleSleepTimer()
    }

    fun setSleepTimer(minutes: Int) {
        if (!playbackRequested || stationTitle.isBlank()) {
            listener?.onSleepTimerState(false, 0, "ابتدا یک رادیو را پخش کنید")
            return
        }
        val safeMinutes = minutes.coerceIn(1, 120)
        sleepTimerEndAt = System.currentTimeMillis() + safeMinutes * 60_000L
        sleepTimerPrefs().edit().putLong(SLEEP_TIMER_END_AT_KEY, sleepTimerEndAt).apply()
        scheduleSleepTimer()
        listener?.onSleepTimerState(true, safeMinutes * 60, "تایمر خواب برای " + safeMinutes + " دقیقه تنظیم شد")
    }

    fun cancelSleepTimer() {
        val wasActive = sleepTimerEndAt > System.currentTimeMillis()
        cancelSleepTimerInternal()
        listener?.onSleepTimerState(false, 0, if (wasActive) "تایمر خواب لغو شد" else "تایمر فعالی وجود ندارد")
    }

    fun stopRadio() {
        stopRadioWithReason("پخش متوقف شد")
    }

    private fun stopRadioWithReason(reason: String) {
        cancelSleepTimerInternal()
        listener?.onSleepTimerState(false, 0, if (reason.contains("تایمر خواب")) reason else "")
        recordStableSession()
        playbackRequested = false
        waitingForNetwork = false
        persistPlaybackState(false)
        cancelNetworkRetry()
        cancelCandidateTimeout()
        cancelStallRecovery()
        cancelAudioUnderrunRecovery()
        player?.stop()
        player?.clearMediaItems()
        lastError = false
        publish(reason, false, false)
        stopForeground(true)
        stopSelf()
    }

    private fun describePlaybackError(error: PlaybackException): String {
        var cause: Throwable? = error
        repeat(8) {
            when (val current = cause) {
                is HttpDataSource.InvalidResponseCodeException -> return "پاسخ HTTP " + current.responseCode
                is UnknownHostException -> {
                    val ownDetail = current.message?.take(300).orEmpty()
                    val dnsCause = current.cause
                    val causeDetail = dnsCause?.javaClass?.simpleName +
                        (dnsCause?.message?.let { ": " + it.take(80) } ?: "")
                    val detail = listOf(ownDetail, causeDetail).filter { it.isNotBlank() }.joinToString(" • ")
                    return if (detail.isNotBlank()) "گزارش تشخیصی DNS • " + detail
                    else "خطای DNS؛ سرور پیدا نشد"
                }
                is SocketTimeoutException -> return "پایان مهلت پاسخ سرور"
                is SSLException -> {
                    val detail = current.javaClass.simpleName + ": " + (current.message ?: "بدون جزئیات")
                    return "SSL " + detail.take(110)
                }
            }
            cause = cause?.cause
        }
        val chain = generateSequence(error as Throwable?) { it.cause }
            .take(6)
            .map { item -> item.javaClass.simpleName + (item.message?.let { msg -> ": " + msg.take(90) } ?: "") }
            .joinToString(" ← ")
        return (error.errorCodeName + " • " + chain).take(180)
    }
    private fun isInternetAvailable(): Boolean {
        return try {
            val manager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = manager.activeNetwork ?: return false
            val capabilities = manager.getNetworkCapabilities(network) ?: return false
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (_: Exception) {
            false
        }
    }

    private fun publish(state: String, playing: Boolean, error: Boolean) {
        val host = try { Uri.parse(candidates.getOrNull(currentIndex).orEmpty()).host.orEmpty() }
            catch (_: Exception) { "" }
        val stableSeconds = if (candidatePlayingSince > 0L)
            ((System.currentTimeMillis() - candidatePlayingSince) / 1000L).coerceAtLeast(0L) else 0L
        listener?.onStateChanged(
            stationTitle, state, playing, error, currentIndex, candidates.size,
            host, stableSeconds, serverSwitchCount, isInternetAvailable()
        )
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "پخش رادیو", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("رادیو پارسی")
            .setContentText(if (stationTitle.isBlank()) "پخش رادیو" else stationTitle)
            .setContentIntent(pending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun updateNotification() {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
    }

    override fun onDestroy() {
        playbackRequested = false
        cancelNetworkRetry()
        sleepTimerRunnable?.let { timeoutHandler.removeCallbacks(it) }
        sleepTimerRunnable = null
        networkCallback?.let { callback ->
            try { connectivityManager?.unregisterNetworkCallback(callback) } catch (_: Exception) {}
        }
        networkCallback = null
        connectivityManager = null
        cancelCandidateTimeout()
        cancelStallRecovery()
        cancelAudioUnderrunRecovery()
        recordingStop.set(true)
        player?.release()
        player = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "radio_parsi_playback"
        private const val NOTIFICATION_ID = 2401
        private const val PLAYBACK_STATE_PREFS = "radio_playback_state"
        private const val SLEEP_TIMER_PREFS = "radio_sleep_timer"
        private const val SLEEP_TIMER_END_AT_KEY = "end_at"
        private const val SERVICE_RESTORE_DELAY_MS = 900L
        private const val CANDIDATE_TIMEOUT_MS = 14000L
        private const val CANDIDATE_STALL_TIMEOUT_MS = 16000L
        private const val AUDIO_UNDERRUN_TIMEOUT_MS = 12000L
        private const val SERVER_COOLDOWN_MS = 180000L
        private const val MAX_SERVER_COOLDOWN_MS = 1800000L
        private const val STABLE_SESSION_RESET_SECONDS = 120L
        private const val HISTORY_DECAY_MS = 7L * 24L * 60L * 60L * 1000L
        private const val RECENT_SUCCESS_DECAY_MS = 24L * 60L * 60L * 1000L
        private const val RECENT_FAILURE_DECAY_MS = 6L * 60L * 60L * 1000L
        private const val NETWORK_RETRY_INTERVAL_MS = 25000L
    }
}
