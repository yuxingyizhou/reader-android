@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package top.yuxingyizhou.reader

import android.app.PendingIntent
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

internal class SeriesPlaybackService : MediaSessionService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var player: ExoPlayer
    private var session: MediaSession? = null
    private lateinit var playback: SeriesPlayback

    internal inner class Commands : Binder() {
        fun forAccount(owner: String): SeriesPlayback {
            if (playback.owner != null && playback.owner != owner) playback.clear()
            return playback
        }
    }

    override fun onCreate() {
        super.onCreate()
        live = this
        player = ExoPlayer.Builder(this).build().apply {
            setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(), true)
            setHandleAudioBecomingNoisy(true)
            setWakeMode(C.WAKE_MODE_NETWORK)
        }
        playback = SeriesPlayback(player, scope, ::startSession, ::stopSession)
    }

    private fun startSession() {
        if (session != null) return
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        session = MediaSession.Builder(this, player).setSessionActivity(open).build().also(::addSession)
    }

    private fun stopSession() {
        val active = session
        session = null
        if (active != null) {
            removeSession(active)
            active.release()
        }
        stopSelf()
    }

    override fun onBind(intent: Intent?): IBinder? =
        if (intent?.action == READER_ACTION) Commands() else super.onBind(intent)

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        playback.clear()
    }

    override fun onDestroy() {
        if (live === this) live = null
        playback.clear()
        player.release()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val READER_ACTION = "top.yuxingyizhou.reader.SERIES_CONTROLS"
        private var live: SeriesPlaybackService? = null

        fun revoke(owner: String) {
            live?.takeIf { it.playback.owner == owner }?.playback?.clear()
        }
    }
}
