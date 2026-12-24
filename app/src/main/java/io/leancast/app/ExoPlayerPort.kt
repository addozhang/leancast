package io.leancast.app

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import io.leancast.domain.cast.CastSession
import io.leancast.domain.cast.LoopbackUriRewriter
import io.leancast.domain.cast.MediaHttpHeaders
import io.leancast.domain.cast.PlaybackErrorClassifier
import io.leancast.domain.cast.PlayerPort
import io.leancast.domain.cast.TransportState
import io.leancast.domain.upnp.MimeInference

/**
 * [PlayerPort] backed by ExoPlayer. All player access is marshalled to the main
 * thread; position/duration are cached by a main-thread poller so HTTP threads
 * can read them synchronously.
 */
class ExoPlayerPort(private val context: Context) : PlayerPort {

    @Volatile var session: CastSession? = null

    @Volatile private var cachedPositionMs = 0L
    @Volatile private var cachedDurationMs = 0L
    @Volatile private var cachedBufferedPositionMs = 0L
    @Volatile private var cachedIsLive = false
    @Volatile private var lastUri: String? = null
    /** Latest generation requested from any thread; skips superseded queued prepares. */
    @Volatile private var latestRequestedGeneration: Long = -1L
    /** Generation actually bound to ExoPlayer on the main thread; stamped onto Player.Listener callbacks. */
    private var boundPlayerGeneration: Long = -1L
    /** Number of automatic startup retries already scheduled for [boundPlayerGeneration]. */
    private var retryCountForGeneration: Int = 0
    private var pendingRetry: Runnable? = null
    @Volatile private var released = false

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var player: ExoPlayer? = null
    private val poller = object : Runnable {
        override fun run() {
            val p = player
            if (released || p == null) return
            refreshCacheFrom(p)
            main.postDelayed(this, POLL_MS)
        }
    }

    val currentPlayer: Player? get() = player

    override fun prepareAndPlay(uri: String) {
        if (released) return
        val gen = session?.mediaGeneration() ?: 0L
        latestRequestedGeneration = gen
        lastUri = uri
        // Clear previous item's cached metrics immediately so senders/OSD never
        // observe stale duration or live-stream flags while the new item prepares.
        cachedPositionMs = 0L
        cachedDurationMs = 0L
        cachedBufferedPositionMs = 0L
        cachedIsLive = false
        main.post {
            if (released || gen != latestRequestedGeneration) return@post
            cancelPendingRetry()
            retryCountForGeneration = 0
            boundPlayerGeneration = gen
            prepareSourceOnMain(uri)
        }
    }

    private fun prepareSourceOnMain(uri: String) {
        val p = obtain()
        val mime = MimeInference.guessMimeType(uri)
        Log.i(TAG, "prepare gen=$boundPlayerGeneration mime=${mime ?: "auto"} uri=$uri")
        val item = MediaItem.Builder().setUri(uri).setMimeType(mime).build()
        // Route explicitly: DefaultMediaSourceFactory's inference misses
        // CN CDNs whose manifests hide "m3u8" mid-path (youku et al.).
        val source = when (mime) {
            MimeInference.HLS ->
                androidx.media3.exoplayer.hls.HlsMediaSource
                    .Factory(dataSources()).createMediaSource(item)
            else ->
                androidx.media3.exoplayer.source.ProgressiveMediaSource
                    .Factory(FlvHeaderPatchingDataSource.Factory(dataSources()))
                    .createMediaSource(item)
        }
        p.setMediaSource(source)
        p.setPlaybackSpeed(session?.playbackSpeed ?: 1.0f)
        p.prepare()
        p.playWhenReady = true
    }

    private fun cancelPendingRetry() {
        pendingRetry?.let { main.removeCallbacks(it) }
        pendingRetry = null
    }

    override fun setPlaybackSpeed(speed: Float) {
        main.post { if (!released) player?.setPlaybackSpeed(speed) }
    }

    override fun play() {
        main.post { if (!released) player?.play() }
    }

    override fun pause() {
        main.post { if (!released) player?.pause() }
    }

    override fun seekTo(ms: Long) {
        main.post { if (!released) player?.seekTo(ms) }
    }

    override fun stop() {
        main.post {
            if (!released) {
                cancelPendingRetry()
                retryCountForGeneration = 0
                boundPlayerGeneration = -1L
                player?.stop()
            }
        }
    }

    override fun currentPositionMs(): Long = cachedPositionMs
    override fun currentDurationMs(): Long = cachedDurationMs
    override fun currentBufferedPositionMs(): Long = cachedBufferedPositionMs
    override fun isLive(): Boolean = cachedIsLive

    fun release() {
        released = true
        main.removeCallbacks(poller)
        main.post {
            main.removeCallbacks(poller)
            cancelPendingRetry()
            boundPlayerGeneration = -1L
            player?.release()
            player = null
        }
    }

    private fun refreshCacheFrom(p: ExoPlayer) {
        cachedPositionMs = p.currentPosition.coerceAtLeast(0)
        cachedDurationMs = if (p.duration > 0) p.duration else 0L
        cachedBufferedPositionMs = p.bufferedPosition.coerceAtLeast(0)
        // Live items report a sliding-window duration; the session turns
        // that into "unknown" instead of passing the window size on.
        cachedIsLive = p.isCurrentMediaItemLive
    }

    private fun obtain(): ExoPlayer =
        player ?: buildPlayer().also { created ->
            player = created
            cachedPositionMs = 0L
            cachedDurationMs = 0L
            cachedBufferedPositionMs = 0L
            cachedIsLive = false
            main.removeCallbacks(poller)
            main.post(poller)
        }

    /**
     * CN video CDNs frequently filter non-browser user agents and redirect
     * across protocols; wire both into the HTTP stack (see MediaHttpHeaders),
     * and rewrite any loopback sub-request URLs (e.g. HLS segments/keys inside
     * a phone-proxied m3u8) to the active cast sender's LAN IP.
     */
    private fun dataSources(): DataSource.Factory {
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(MediaHttpHeaders.USER_AGENT)
            .setDefaultRequestProperties(mapOf("Accept" to "*/*"))
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(CONNECT_TIMEOUT_MS)
            .setReadTimeoutMs(READ_TIMEOUT_MS)
        val base = DefaultDataSource.Factory(context, http)
        return ResolvingDataSource.Factory(base) { dataSpec ->
            val raw = dataSpec.uri.toString()
            val rewritten = LoopbackUriRewriter.rewrite(raw, session?.currentSenderHost)
            if (rewritten != null && rewritten != raw) {
                dataSpec.withUri(Uri.parse(rewritten))
            } else {
                dataSpec
            }
        }
    }

    private fun buildPlayer(): ExoPlayer {
        val renderersFactory = DefaultRenderersFactory(context)
            .setEnableDecoderFallback(true)
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        return ExoPlayer.Builder(context, renderersFactory)
            .setAudioAttributes(audioAttributes, /* handleAudioFocus= */ false)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSources()))
            .build()
            .also { p ->
                p.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        val gen = boundPlayerGeneration
                        if (gen < 0L) return
                        if (playbackState == Player.STATE_READY) {
                            cancelPendingRetry()
                            retryCountForGeneration = 0
                            refreshCacheFrom(p)
                            session?.onPlayerPrepared(gen)
                        }
                        if (playbackState == Player.STATE_ENDED) {
                            session?.onPlayerEnded(gen)
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        val gen = boundPlayerGeneration
                        val uri = lastUri
                        val classification = classifyError(error, uri)
                        val delayMs = PlaybackErrorClassifier.retryDelayMs(
                            classification = classification,
                            attempt = retryCountForGeneration,
                        )
                        val canRetryStartup = session?.state == TransportState.TRANSITIONING &&
                            gen >= 0L &&
                            gen == latestRequestedGeneration &&
                            delayMs != null &&
                            uri != null
                        if (canRetryStartup) {
                            retryCountForGeneration++
                            val attempt = retryCountForGeneration
                            Log.w(
                                TAG,
                                "transient ${classification.code}; retry #$attempt in ${delayMs}ms uri=$uri",
                            )
                            cancelPendingRetry()
                            val task = Runnable {
                                pendingRetry = null
                                if (released || gen != latestRequestedGeneration || gen != boundPlayerGeneration) {
                                    return@Runnable
                                }
                                prepareSourceOnMain(uri!!)
                            }
                            pendingRetry = task
                            main.postDelayed(task, delayMs!!)
                            return
                        }
                        Log.e(
                            TAG,
                            "playback error ${error.errorCodeName} (${classification.code}) uri=$uri",
                            error,
                        )
                        if (gen >= 0L) session?.onPlayerError(gen, classification.code)
                    }

                    // Field diagnostics for "audio but no video" / "video but no audio" reports:
                    // tells apart codec-unsupported (no selected track) from surface/audio-sink issues.
                    override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                        val videoGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
                        val audioGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                        videoGroups.forEach { group ->
                            val detail = (0 until group.length).joinToString { i ->
                                val f = group.getTrackFormat(i)
                                "${f.sampleMimeType ?: "?"}(${f.codecs ?: "-"}) ${f.width}x${f.height}" +
                                    " sel=${group.isTrackSelected(i)} sup=${group.isTrackSupported(i)}"
                            }
                            Log.i(TAG, "video tracks=[$detail] groupSupported=${group.isSupported}")
                        }
                        if (audioGroups.isEmpty() && videoGroups.isNotEmpty()) {
                            Log.w(TAG, "audio tracks=[] (none discovered) uri=$lastUri")
                        } else {
                            audioGroups.forEach { group ->
                                val detail = (0 until group.length).joinToString { i ->
                                    val f = group.getTrackFormat(i)
                                    "${f.sampleMimeType ?: "?"}(${f.codecs ?: "-"}) ${f.sampleRate}Hz ${f.channelCount}ch" +
                                        " sel=${group.isTrackSelected(i)} sup=${group.isTrackSupported(i)}"
                                }
                                Log.i(TAG, "audio tracks=[$detail] groupSupported=${group.isSupported}")
                            }
                        }
                    }
                })
                p.addAnalyticsListener(object : AnalyticsListener {
                    override fun onVideoDecoderInitialized(
                        eventTime: AnalyticsListener.EventTime,
                        decoderName: String,
                        initializedTimestampMs: Long,
                        initializationDurationMs: Long,
                    ) {
                        Log.i(TAG, "video decoder init name=$decoderName (${initializationDurationMs}ms)")
                    }

                    override fun onVideoSizeChanged(
                        eventTime: AnalyticsListener.EventTime,
                        videoSize: androidx.media3.common.VideoSize,
                    ) {
                        Log.i(
                            TAG,
                            "video size=${videoSize.width}x${videoSize.height} " +
                                "par=${videoSize.pixelWidthHeightRatio} rot=${videoSize.unappliedRotationDegrees}",
                        )
                    }

                    override fun onAudioDecoderInitialized(
                        eventTime: AnalyticsListener.EventTime,
                        decoderName: String,
                        initializedTimestampMs: Long,
                        initializationDurationMs: Long,
                    ) {
                        Log.i(TAG, "audio decoder init name=$decoderName (${initializationDurationMs}ms)")
                    }

                    override fun onAudioInputFormatChanged(
                        eventTime: AnalyticsListener.EventTime,
                        format: Format,
                        decoderReuseEvaluation: DecoderReuseEvaluation?,
                    ) {
                        Log.i(
                            TAG,
                            "audio input format=${format.sampleMimeType}(${format.codecs}) " +
                                "${format.sampleRate}Hz ${format.channelCount}ch reuse=${decoderReuseEvaluation?.result}",
                        )
                    }

                    override fun onAudioTrackInitialized(
                        eventTime: AnalyticsListener.EventTime,
                        audioTrackConfig: AudioSink.AudioTrackConfig,
                    ) {
                        Log.i(
                            TAG,
                            "audioTrack init enc=${audioTrackConfig.encoding} " +
                                "rate=${audioTrackConfig.sampleRate} chCfg=${audioTrackConfig.channelConfig} " +
                                "buf=${audioTrackConfig.bufferSize}",
                        )
                    }

                    override fun onAudioTrackReleased(
                        eventTime: AnalyticsListener.EventTime,
                        audioTrackConfig: AudioSink.AudioTrackConfig,
                    ) {
                        Log.i(TAG, "audioTrack released rate=${audioTrackConfig.sampleRate}")
                    }

                    override fun onAudioCodecError(
                        eventTime: AnalyticsListener.EventTime,
                        audioCodecError: Exception,
                    ) {
                        Log.e(TAG, "audio codec error", audioCodecError)
                    }

                    override fun onAudioSinkError(
                        eventTime: AnalyticsListener.EventTime,
                        audioSinkError: Exception,
                    ) {
                        Log.e(TAG, "audio sink error", audioSinkError)
                    }

                    override fun onAudioUnderrun(
                        eventTime: AnalyticsListener.EventTime,
                        bufferSize: Int,
                        bufferSizeMs: Long,
                        elapsedSinceLastFeedMs: Long,
                    ) {
                        Log.w(TAG, "audio underrun buf=$bufferSize (${bufferSizeMs}ms) elapsed=${elapsedSinceLastFeedMs}ms")
                    }
                })
            }
    }

    private fun classifyError(
        error: PlaybackException,
        uri: String?,
    ): PlaybackErrorClassifier.Classification {
        val httpCause = generateSequence(error.cause) { it.cause }
            .take(16)
            .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
            .firstOrNull()
        return PlaybackErrorClassifier.classify(
            httpStatusCode = httpCause?.responseCode,
            errorCodeName = error.errorCodeName,
            cause = error.cause,
            uri = uri,
        )
    }

    companion object {
        private const val TAG = "LeanCastPlayer"
        private const val POLL_MS = 500L
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val READ_TIMEOUT_MS = 8_000
    }
}
