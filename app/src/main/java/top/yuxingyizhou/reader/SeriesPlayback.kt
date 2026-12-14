@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package top.yuxingyizhou.reader

import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ExtractorsFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.Response
import java.io.EOFException
import java.io.InputStream
import kotlin.math.abs

internal class SeriesPlayback(private val player: ExoPlayer, private val scope: CoroutineScope,
                              private val startSession: () -> Unit, private val stopSession: () -> Unit) {
    private val mutable = MutableStateFlow(SeriesAudioState())
    val state = mutable.asStateFlow()
    private var controller: SeriesController? = null
    private var directory: SeriesDetail? = null
    private var lastSaved = 0L
    private var ready = false
    private var ended = false
    private var resumeAt = 0L
    private var bufferingSince: Long? = null

    val owner get() = controller?.owner

    init {
        player.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                if (player.playbackState == Player.STATE_READY && !ready) {
                    ready = true
                    if (resumeAt > 0 && !player.isCurrentMediaItemSeekable) {
                        fail("此音频无法定位到上次的位置")
                        return
                    }
                }
                val current = mutable.value
                if (player.playbackState == Player.STATE_ENDED && !ended && current.error == null &&
                    current.chapter != null && current.chapter.id == player.currentMediaItem?.mediaId) {
                    if (!ready && player.duration <= 0) {
                        fail("音频没有可播放的内容")
                        return
                    }
                    ready = true
                    ended = true
                    checkpoint(completed = true)
                    val next = nextChapter()
                    if (next != null && player.playWhenReady) {
                        load(next, restart = false)
                        return
                    }
                    ready = false
                    clear()
                    return
                }
                refresh()
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady) checkpoint()
            }

            override fun onPlayerError(error: PlaybackException) {
                val cause = generateSequence<Throwable>(error) { it.cause }.filterIsInstance<ApiFailure>().firstOrNull()
                val message = if (cause != null) controller?.mediaError(cause, "音频加载失败，请重试") else null
                fail(message ?: "音频加载失败，请重试")
            }
        })
        scope.launch {
            while (true) {
                delay(350)
                if (mutable.value.chapter == null) continue
                refresh()
                if (player.isPlaying && abs(player.currentPosition - lastSaved) >= 6000) checkpoint()
            }
        }
    }

    fun play(source: SeriesController, chapter: SeriesChapter, toggle: Boolean) {
        if (chapter.audio?.available != true) return
        if (owner != null && owner != source.owner) clear()
        val old = state.value
        if (old.chapter?.id == chapter.id && old.error == null && !ended) {
            if (toggle && player.playWhenReady) player.pause() else player.play()
            return
        }
        val restart = old.chapter?.id == chapter.id && old.error == "此音频无法定位到上次的位置"
        checkpoint()
        if (source.state.value.detail?.chapters?.any { it.id == chapter.id } == true) {
            directory = source.state.value.detail
            controller = source
        } else if (controller == null) {
            controller = source
        }
        load(chapter, restart)
    }

    fun seek(position: Long) {
        if (!state.value.seekable) return
        val next = position.coerceIn(0, player.duration)
        player.seekTo(next)
        checkpoint()
        refresh()
    }

    fun speed(value: Float) {
        controller?.api?.preferences?.edit()?.putFloat("speed", value)?.apply()
        player.setPlaybackSpeed(value)
        refresh()
    }
    fun pause() { player.pause(); checkpoint(); refresh() }

    fun adoptCloud(asset: SeriesAsset) {
        if (state.value.chapter?.audio?.key == asset.key) {
            ready = false
            clear()
        }
    }

    fun checkpoint(completed: Boolean = false) {
        if (!ready || resumeAt > 0 && !player.isCurrentMediaItemSeekable || mutable.value.error != null) return
        val source = controller ?: return
        val asset = state.value.chapter?.audio ?: return
        lastSaved = (if (completed && player.duration > 0) player.duration else player.currentPosition).coerceAtLeast(0)
        source.save(asset, lastSaved / 1000.0, completed || source.value(asset).complete, syncScope = scope)
    }

    fun clear() {
        checkpoint()
        controller = null
        directory = null
        mutable.value = SeriesAudioState()
        releaseMedia()
    }

    private fun fail(message: String) {
        checkpoint()
        mutable.value = mutable.value.copy(playing = false, loading = false, seekable = false, error = message)
        releaseMedia()
    }

    private fun releaseMedia() {
        ready = false
        ended = false
        bufferingSince = null
        player.pause()
        player.stop()
        player.clearMediaItems()
        stopSession()
    }

    private fun nextChapter(): SeriesChapter? {
        val chapters = directory?.chapters ?: return null
        val index = chapters.indexOfFirst { it.id == state.value.chapter?.id }
        if (index < 0) return null
        return chapters.drop(index + 1).firstOrNull { it.audio?.available == true }
    }

    private fun load(chapter: SeriesChapter, restart: Boolean) {
        val source = checkNotNull(controller)
        val asset = checkNotNull(chapter.audio)
        player.setPlaybackSpeed(source.api.preferences.getFloat("speed", 1f).coerceIn(0.5f, 3f))
        source.remember(chapter, SeriesKind.AUDIO, directory)
        val progress = source.value(asset)
        resumeAt = if (progress.complete || restart) 0L else (progress.position * 1000).toLong()
        ready = false
        ended = false
        bufferingSince = null
        lastSaved = resumeAt
        mutable.value = SeriesAudioState(chapter = chapter, position = resumeAt, loading = true, speed = player.playbackParameters.speed)
        val file = source.api.direct.file(asset)
        val uri = if (file == null) Uri.parse(source.api.origin + asset.path) else Uri.fromFile(file)
        val item = MediaItem.Builder().setMediaId(chapter.id).setUri(uri)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(chapter.title)
                .setArtist(directory?.title).build()).build()
        val extractors = ExtractorsFactory {
            DefaultExtractorsFactory().setMp3ExtractorFlags(seriesMp3Flags(source.api, asset, file)).createExtractors()
        }
        val media = ProgressiveMediaSource.Factory({
            if (file == null) SeriesAudioSource(source.api, asset, uri) else FileDataSource()
        }, extractors)
            .createMediaSource(item)
        startSession()
        player.setMediaSource(media, resumeAt)
        player.prepare()
        player.play()
    }

    private fun refresh() {
        val old = mutable.value
        if (old.chapter == null) return
        val loading = player.playbackState == Player.STATE_BUFFERING && old.error == null
        if (loading && player.playWhenReady) {
            val now = SystemClock.elapsedRealtime()
            val started = bufferingSince ?: now.also { bufferingSince = it }
            if (now - started >= BUFFER_TIMEOUT_MS) {
                fail("音频缓冲超时，请重试")
                return
            }
        } else bufferingSince = null
        val duration = player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: old.duration
        mutable.value = old.copy(position = if (ready) player.currentPosition.coerceAtLeast(0) else old.position,
            duration = duration, playing = player.playWhenReady && player.playbackState != Player.STATE_ENDED && old.error == null,
            loading = loading,
            seekable = ready && player.isCurrentMediaItemSeekable && duration > 0 && old.error == null,
            speed = player.playbackParameters.speed)
    }

    private companion object { const val BUFFER_TIMEOUT_MS = 25_000L }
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
