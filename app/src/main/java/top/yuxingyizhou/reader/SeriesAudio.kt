package top.yuxingyizhou.reader

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal data class SeriesAudioState(
    val chapter: SeriesChapter? = null, val position: Long = 0, val duration: Long = 0,
    val playing: Boolean = false, val loading: Boolean = false, val speed: Float = 1f,
    val error: String? = null, val seekable: Boolean = false
)

internal class SeriesAudio(private val context: Context, private val controller: SeriesController,
                           private val scope: CoroutineScope) {
    private val mutable = MutableStateFlow(SeriesAudioState())
    val state = mutable.asStateFlow()
    private var service: SeriesPlayback? = null
    private var observing: Job? = null
    private var pending: ((SeriesPlayback) -> Unit)? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val playback = (binder as SeriesPlaybackService.Commands).forAccount(controller.owner)
            service = playback
            observing?.cancel()
            observing = scope.launch { playback.state.collect { mutable.value = it } }
            pending?.invoke(playback)
            pending = null
        }

        override fun onServiceDisconnected(name: ComponentName) {
            observing?.cancel()
            service = null
            mutable.value = SeriesAudioState()
        }
    }
    private var bound = false

    fun connect() {
        if (bound) return
        bound = context.bindService(Intent(context, SeriesPlaybackService::class.java)
            .setAction(SeriesPlaybackService.READER_ACTION), connection, Context.BIND_AUTO_CREATE)
    }

    fun play(chapter: SeriesChapter) = command { it.play(controller, chapter, toggle = false) }
    fun toggle(chapter: SeriesChapter) = command { it.play(controller, chapter, toggle = true) }
    fun stop() {
        pending = null
        service?.clear()
    }
    fun checkpoint() { service?.checkpoint() }
    fun seek(position: Long) { service?.seek(position) }
    fun adoptCloud(asset: SeriesAsset) { service?.adoptCloud(asset) }
    fun speed(value: Float) = command { it.speed(value) }

    fun close() {
        observing?.cancel()
        pending = null
        service = null
        if (bound) context.unbindService(connection)
        bound = false
    }

    private fun command(action: (SeriesPlayback) -> Unit) {
        val playback = service
        if (playback != null) action(playback)
        else {
            pending = action
            connect()
        }
    }
}
