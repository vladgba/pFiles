package x.vladgba.files

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import android.util.Log
import java.io.File

/** Plays audio in the background when MediaActivity is left, with media notification controls. */
class MediaPlaybackService : Service() {
    private var player: MediaPlayer? = null
    private var files: List<String> = emptyList()
    private var index = 0
    private var session: MediaSession? = null
    private var prepared = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
        session = MediaSession(this, "pFiles").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() { if (prepared) player?.start(); refresh() }
                override fun onPause() { if (prepared) player?.pause(); refresh() }
                override fun onSkipToNext() { if (files.size > 1) playAt((index + 1) % files.size, 0) }
                override fun onSkipToPrevious() { if (files.size > 1) playAt((index - 1 + files.size) % files.size, 0) }
                override fun onSeekTo(pos: Long) { if (prepared) player?.seekTo(pos.toInt()); refresh() }
                override fun onStop() { stopPlayback() }
            })
            isActive = true
        }
    }

    /** Publishes position, duration and state; the system draws the draggable seek bar from them. */
    private fun publish() {
        val s = session ?: return
        val p = player
        val ready = prepared && p != null
        val dur = if (ready) p!!.duration.toLong() else 0L
        val pos = if (ready) p!!.currentPosition.toLong() else 0L
        val playing = ready && p!!.isPlaying
        s.setMetadata(MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, files.getOrNull(index)?.let { File(it).name } ?: "")
            .putLong(MediaMetadata.METADATA_KEY_DURATION, dur).build())
        s.setPlaybackState(PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                PlaybackState.ACTION_STOP)
            .setState(if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED, pos, if (playing) 1f else 0f)
            .build())
    }

    private fun refresh() { updateState(); updateNotification() }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                files = intent.getStringArrayListExtra(EXTRA_PATHS) ?: emptyList()
                index = intent.getIntExtra(EXTRA_INDEX, 0).coerceIn(0, (files.size - 1).coerceAtLeast(0))
                val pos = intent.getIntExtra(EXTRA_POS, 0)
                // startForegroundService() demands startForeground() even when there is nothing to play.
                startForegroundCompat()
                if (files.isEmpty()) {
                    stopPlayback()
                    return START_NOT_STICKY
                }
                playAt(index, pos)
            }
            ACTION_PLAY_PAUSE -> {
                val p = player
                if (p != null && prepared) {
                    if (p.isPlaying) p.pause() else p.start()
                    refresh()
                }
            }
            ACTION_NEXT -> if (files.size > 1) playAt((index + 1) % files.size, 0)
            ACTION_PREV -> if (files.size > 1) playAt((index - 1 + files.size) % files.size, 0)
            ACTION_STOP -> stopPlayback()
        }
        return START_NOT_STICKY
    }

    private fun playAt(i: Int, seekToMs: Int) {
        if (files.isEmpty()) return
        index = (i + files.size) % files.size
        val path = files[index]
        player?.release()
        player = null
        prepared = false
        val mp = MediaPlayer()
        try {
            mp.setDataSource(path)
            mp.setWakeMode(this, android.os.PowerManager.PARTIAL_WAKE_LOCK) // keep playing with the screen off
            mp.setOnPreparedListener {
                prepared = true
                if (seekToMs > 0) it.seekTo(seekToMs)
                it.start()
                activePlayer = it
                updateState()
                updateNotification()
            }
            mp.setOnCompletionListener {
                if (index + 1 < files.size) playAt(index + 1, 0)
                else stopPlayback()
            }
            mp.setOnErrorListener { _, what, extra ->
                Log.e(TAG, "player error $what/$extra")
                stopPlayback()
                true
            }
            mp.prepareAsync()
            player = mp
            updateState()
            updateNotification()
        } catch (e: Exception) {
            Log.e(TAG, "playAt failed", e)
            mp.release()
            stopPlayback()
        }
    }

    private fun updateState() {
        activePath = files.getOrNull(index)
        activeIndex = index
    }

    private fun stopPlayback() {
        player?.release()
        player = null
        activePlayer = null
        activePath = null
        activeIndex = 0
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE)
        else @Suppress("DEPRECATION") stopForeground(true)
        stopSelf()
    }

    override fun onDestroy() {
        player?.release()
        player = null
        activePlayer = null
        activePath = null
        session?.release()
        session = null
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        publish()
        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateNotification() {
        publish()
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val path = files.getOrNull(index)
        val title = path?.let { File(it).name } ?: getString(R.string.media_player)
        val openIntent = Intent(this, MediaActivity::class.java).apply {
            putExtra(Openers.EXTRA_PATH, path ?: "")
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID)
        else @Suppress("DEPRECATION") Notification.Builder(this)

        b.setSmallIcon(R.drawable.ic_music)
            .setContentTitle(title)
            .setContentText(if (files.size > 1) "${index + 1}/${files.size}" else getString(R.string.media_player))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPi)
            .setVisibility(Notification.VISIBILITY_PUBLIC)

        if (files.size > 1) {
            b.addAction(action(R.drawable.ic_prev, "Prev", ACTION_PREV, 1))
        }
        val playing = prepared && player?.isPlaying == true
        b.addAction(
            action(
                if (playing) R.drawable.ic_pause else R.drawable.ic_play,
                if (playing) "Pause" else "Play",
                ACTION_PLAY_PAUSE,
                2
            )
        )
        if (files.size > 1) {
            b.addAction(action(R.drawable.ic_next, "Next", ACTION_NEXT, 3))
        }
        b.addAction(action(R.drawable.ic_stop, "Stop", ACTION_STOP, 4))
        val style = Notification.MediaStyle()
        session?.let { style.setMediaSession(it.sessionToken) }
        val playIdx = if (files.size > 1) 1 else 0
        style.setShowActionsInCompactView(*(if (files.size > 1) intArrayOf(0, 1, 2) else intArrayOf(0)))
        b.setStyle(style)
        return b.build()
    }

    @Suppress("DEPRECATION")
    private fun action(icon: Int, title: String, actionName: String, reqCode: Int): Notification.Action {
        val pi = PendingIntent.getService(
            this, reqCode,
            Intent(this, MediaPlaybackService::class.java).setAction(actionName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Action.Builder(icon, title, pi).build()
    }

    companion object {
        private const val TAG = "pFiles-Media"
        private const val CHANNEL_ID = "media_playback"
        private const val NOTIF_ID = 4002
        private const val ACTION_START = "x.vladgba.files.MEDIA_START"
        private const val ACTION_PLAY_PAUSE = "x.vladgba.files.MEDIA_PLAY_PAUSE"
        private const val ACTION_NEXT = "x.vladgba.files.MEDIA_NEXT"
        private const val ACTION_PREV = "x.vladgba.files.MEDIA_PREV"
        private const val ACTION_STOP = "x.vladgba.files.MEDIA_STOP"
        private const val EXTRA_PATHS = "paths"
        private const val EXTRA_INDEX = "index"
        private const val EXTRA_POS = "pos"

        @Volatile private var activePlayer: MediaPlayer? = null
        @Volatile var activePath: String? = null
            private set
        @Volatile var activeIndex: Int = 0
            private set

        fun isActive() = activePath != null
        fun currentPosition(): Int = try { activePlayer?.currentPosition ?: 0 } catch (_: Exception) { 0 }
        fun isPlaying(): Boolean = try { activePlayer?.isPlaying == true } catch (_: Exception) { false }

        private fun ensureChannel(ctx: Context) {
            if (Build.VERSION.SDK_INT >= 26) {
                val nm = ctx.getSystemService(NotificationManager::class.java)
                if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                    nm.createNotificationChannel(
                        NotificationChannel(CHANNEL_ID, "Media playback", NotificationManager.IMPORTANCE_LOW)
                    )
                }
            }
        }

        fun start(ctx: Context, files: List<File>, index: Int, pos: Int) {
            val i = Intent(ctx, MediaPlaybackService::class.java)
                .setAction(ACTION_START)
                .putStringArrayListExtra(EXTRA_PATHS, ArrayList(files.map { it.absolutePath }))
                .putExtra(EXTRA_INDEX, index)
                .putExtra(EXTRA_POS, pos)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            if (isActive()) {
                ctx.startService(Intent(ctx, MediaPlaybackService::class.java).setAction(ACTION_STOP))
            }
        }
    }
}
