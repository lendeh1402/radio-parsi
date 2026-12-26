package ir.radioparsi.app

import android.app.Notification
import android.net.Uri
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import okhttp3.OkHttpClient
import androidx.core.app.NotificationCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer

class RadioPlaybackService : Service() {
    interface PlaybackListener {
        fun onStateChanged(title: String, state: String, playing: Boolean, error: Boolean)
    }

    inner class LocalBinder : Binder() {
        fun getService(): RadioPlaybackService = this@RadioPlaybackService
    }

    private val binder = LocalBinder()
    private var player: ExoPlayer? = null
    private var listener: PlaybackListener? = null
    private var candidates: List<String> = emptyList()
    private var currentIndex = 0
    private var stationTitle = ""
    private var lastError = false
    private var lastFailureDetail = ""
    private val failureReports = mutableListOf<String>()
    private val timeoutHandler = Handler(Looper.getMainLooper())
    private var candidateTimeout: Runnable? = null

    private fun cancelCandidateTimeout() {
        candidateTimeout?.let { timeoutHandler.removeCallbacks(it) }
        candidateTimeout = null
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val streamClient = OkHttpClient.Builder()
            .dns(RadioDns.resolver)
            .connectTimeout(12, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
        val mediaSourceFactory = DefaultMediaSourceFactory(OkHttpDataSource.Factory(streamClient))
        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(mediaSourceFactory)
            .build().also { exo ->
            exo.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (isPlaying) {
                        cancelCandidateTimeout()
                        lastError = false
                        publish("در حال پخش", true, false)
                        updateNotification()
                    } else if (exo.playbackState == Player.STATE_ENDED) {
                        publish("پخش به پایان رسید", false, false)
                    }
                }
                override fun onPlayerError(error: PlaybackException) {
                    cancelCandidateTimeout()
                    val failedHost = Uri.parse(candidates.getOrNull(currentIndex).orEmpty()).host ?: "نامشخص"
                    lastFailureDetail = describePlaybackError(error)
                    failureReports.add("${currentIndex + 1}) $failedHost: $lastFailureDetail")
                    publish("خطای سرور ${currentIndex + 1} از ${candidates.size}: $failedHost • $lastFailureDetail", false, false)
                    playNextCandidate()
                }
            })
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    fun setListener(value: PlaybackListener?) {
        listener = value
        if (value != null && stationTitle.isNotBlank()) {
            val playing = player?.isPlaying == true
            value.onStateChanged(stationTitle, if (playing) "در حال پخش" else "در حال اتصال", playing, lastError)
        }
    }

    fun playCandidates(title: String, urls: List<String>, startIndex: Int) {
        stationTitle = title
        candidates = urls
        currentIndex = startIndex.coerceAtLeast(0)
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
        cancelCandidateTimeout()
        publish("در حال اتصال • سرور ${currentIndex + 1} از ${candidates.size}", false, false)
        val timedIndex = currentIndex
        candidateTimeout = Runnable {
            if (player?.isPlaying != true && currentIndex == timedIndex) {
                lastFailureDetail = "مهلت ۱۲ ثانیه‌ای اتصال تمام شد"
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
        currentIndex++
        if (currentIndex < candidates.size) {
            playCurrent()
        } else {
            lastError = true
            val report = failureReports.joinToString(" | ").take(420)
            publish(if (report.isBlank()) "اتصال ناموفق بود؛ سرور را تغییر دهید" else "گزارش سرورها: " + report, false, true)
            stopForeground(true)
        }
    }

    fun switchServer() {
        if (candidates.isEmpty()) return
        currentIndex = (currentIndex + 1) % candidates.size
        lastError = false
        lastFailureDetail = ""
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForeground(NOTIFICATION_ID, buildNotification())
        }
        playCurrent()
    }

    fun stopRadio() {
        cancelCandidateTimeout()
        player?.stop()
        player?.clearMediaItems()
        lastError = false
        publish("پخش متوقف شد", false, false)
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
    private fun publish(state: String, playing: Boolean, error: Boolean) {
        listener?.onStateChanged(stationTitle, state, playing, error)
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
        player?.release()
        player = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "radio_parsi_playback"
        private const val NOTIFICATION_ID = 2401
        private const val CANDIDATE_TIMEOUT_MS = 12000L
    }
}
