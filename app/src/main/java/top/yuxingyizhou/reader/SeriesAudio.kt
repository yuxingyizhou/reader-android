@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package top.yuxingyizhou.reader

import android.content.Context
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.Response
import java.io.EOFException
import java.io.InputStream

internal data class SeriesAudioState(val chapter: SeriesChapter? = null, val position: Long = 0, val duration: Long = 0,
                                     val playing: Boolean = false, val loading: Boolean = false,
                                     val speed: Float = 1f, val error: String? = null)

internal class SeriesAudio(private val context: Context, private val controller: SeriesController,
                           private val scope: CoroutineScope, private val reject: (ApiFailure) -> Unit) {
    private val mutable = MutableStateFlow(SeriesAudioState())
    val state = mutable.asStateFlow()
    private var player: ExoPlayer? = null
    private var timer: Job? = null
    private var ready = false
    private var lastSaved = 0L

    fun play(chapter: SeriesChapter) {
        val asset = chapter.audio?.takeIf { it.available } ?: return
        controller.remember(chapter, SeriesKind.AUDIO)
        val current = mutable.value
        if (current.chapter?.id == chapter.id && current.error == null && player != null) {
            val engine = checkNotNull(player)
            if (engine.playbackState == Player.STATE_ENDED) engine.seekTo(0)
            engine.play()
            return
        }
        pause()
        val engine = player ?: ExoPlayer.Builder(context).build().also {
            player = it
            it.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(), true)
            it.setHandleAudioBecomingNoisy(true)
            it.addListener(object : Player.Listener {
                override fun onEvents(player: Player, events: Player.Events) {
                    if (player.playbackState == Player.STATE_READY) ready = true
                    if (player.playbackState == Player.STATE_ENDED && ready) save(true)
                    refresh()
                }
                override fun onPlayerError(error: PlaybackException) {
                    val cause = generateSequence<Throwable>(error) { it.cause }.filterIsInstance<ApiFailure>().firstOrNull()
                    if (cause != null) reject(cause)
                    mutable.value = mutable.value.copy(playing = false, loading = false,
                        error = seriesProblem(cause ?: error, "音频暂时无法播放"))
                }
            })
        }
        val progress = controller.value(asset)
        val start = if (progress.complete) 0L else (progress.position * 1000).toLong()
        ready = false
        lastSaved = start
        mutable.value = SeriesAudioState(chapter = chapter, position = start, loading = true, speed = current.speed)
        val uri = Uri.parse(ORIGIN + asset.path)
        val media = ProgressiveMediaSource.Factory { SeriesAudioSource(controller.api, asset, uri) }
            .createMediaSource(MediaItem.fromUri(uri))
        engine.setMediaSource(media, start)
        engine.setPlaybackSpeed(current.speed)
        engine.prepare()
        engine.play()
        timer?.cancel()
        timer = scope.launch {
            while (true) {
                delay(400)
                refresh()
                if (ready && mutable.value.playing && kotlin.math.abs(mutable.value.position - lastSaved) >= 6000) save()
            }
        }
    }

    fun toggle(chapter: SeriesChapter) {
        if (mutable.value.chapter?.id == chapter.id && mutable.value.playing) pause() else play(chapter)
    }

    fun pause() {
        player?.pause()
        save()
        refresh()
    }

    fun checkpoint() { save() }

    fun seek(position: Long) {
        val audio = mutable.value
        val chapter = audio.chapter ?: return
        if (!ready || audio.duration <= 0) return
        val next = position.coerceIn(0, audio.duration)
        player?.seekTo(next)
        val asset = chapter.audio ?: return
        lastSaved = next
        controller.remember(chapter, SeriesKind.AUDIO)
        controller.save(asset, next / 1000.0, controller.value(asset).complete)
        mutable.value = audio.copy(position = next)
    }

    fun speed(value: Float) {
        player?.setPlaybackSpeed(value)
        mutable.value = mutable.value.copy(speed = value)
    }

    fun close() {
        timer?.cancel()
        player?.release()
        player = null
        ready = false
        mutable.value = SeriesAudioState()
    }

    private fun refresh() {
        val engine = player ?: return
        val old = mutable.value
        val duration = engine.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: old.duration
        val position = if (ready) engine.currentPosition.coerceAtLeast(0) else old.position
        mutable.value = old.copy(position = position, duration = duration,
            playing = engine.playWhenReady && engine.playbackState != Player.STATE_ENDED && old.error == null,
            loading = engine.playbackState == Player.STATE_BUFFERING && old.error == null)
    }

    private fun save(ended: Boolean = false) {
        val engine = player ?: return
        val asset = mutable.value.chapter?.audio ?: return
        if (!ready) return
        val position = engine.currentPosition.coerceAtLeast(0)
        lastSaved = position
        controller.save(asset, position / 1000.0, ended || controller.value(asset).complete)
    }
}

private class SeriesAudioSource(private val api: SeriesApi, private val asset: SeriesAsset,
                                private val uri: Uri) : BaseDataSource(true) {
    private var response: Response? = null
    private var stream: InputStream? = null
    private var remaining = 0L
    private var opened = false

    override fun open(spec: DataSpec): Long {
        require(spec.uri == uri)
        transferInitializing(spec)
        if (spec.position == asset.bytes) return 0
        val length = if (spec.length == C.LENGTH_UNSET.toLong()) asset.bytes - spec.position
            else minOf(spec.length, asset.bytes - spec.position)
        if (length <= 0) throw EOFException()
        response = api.rangedResponse(api.range(asset, spec.position, spec.position + length - 1), asset,
            spec.position, spec.position + length - 1)
        stream = checkNotNull(response?.body).byteStream()
        remaining = length
        opened = true
        transferStarted(spec)
        return length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val count = checkNotNull(stream).read(buffer, offset, minOf(length.toLong(), remaining).toInt())
        if (count < 0) throw EOFException("音频区间不完整")
        remaining -= count
        bytesTransferred(count)
        return count
    }

    override fun getUri(): Uri = uri

    override fun close() {
        response?.close()
        response = null
        stream = null
        remaining = 0
        if (opened) {
            opened = false
            transferEnded()
        }
    }
}
