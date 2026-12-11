package x.vladgba.files

import android.app.Activity
import android.os.Bundle
import android.text.format.Formatter
import android.view.Gravity
import android.view.MenuItem
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.FrameLayout
import android.os.Handler
import android.os.Looper
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import java.io.File

/** Audio and video player module on the platform's VideoView and MediaController: no codecs of its own. */
object MediaModule : FileOpener {
    private val VIDEO = setOf("mp4", "m4v", "mkv", "webm", "3gp", "mov")
    private val AUDIO = setOf("mp3", "m4a", "aac", "ogg", "oga", "opus", "flac", "wav", "mid", "midi", "amr")
    override val id = "media"
    override val title = R.string.media_player
    override fun canOpen(f: File) = !f.isDirectory && isMedia(f)
    override fun open(a: Activity, f: File) = Openers.launch(a, MediaActivity::class.java, f)

    fun isVideo(f: File) = f.extension.lowercase() in VIDEO
    fun isAudio(f: File) = f.extension.lowercase() in AUDIO
    fun isMedia(f: File) = isVideo(f) || isAudio(f)
}

class MediaActivity : Activity() {
    private lateinit var video: VideoView
    private lateinit var label: TextView
    private lateinit var bar: LinearLayout
    private lateinit var seek: SeekBar
    private lateinit var elapsed: TextView
    private lateinit var total: TextView
    private lateinit var playPause: ImageButton
    private val ticker = Handler(Looper.getMainLooper())
    private var dragging = false
    private val tick = object : Runnable {
        override fun run() {
            if (!dragging) {
                val d = video.duration.coerceAtLeast(0)
                seek.max = d
                seek.progress = video.currentPosition.coerceIn(0, d)
                elapsed.text = clock(video.currentPosition)
                total.text = clock(d)
            }
            playPause.setImageResource(if (video.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
            ticker.postDelayed(this, 500)
        }
    }

    private fun clock(ms: Int): String {
        val s = ms / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }
    private var files: List<File> = emptyList()
    private var index = 0
    private var resumeAt = 0
    private var wasPlaying = true

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val first = File(intent.getStringExtra(Openers.EXTRA_PATH) ?: run { finish(); return })
        actionBar?.setDisplayHomeAsUpEnabled(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Same kind only: a video does not continue into the folder's music.
        val video0 = MediaModule.isVideo(first)
        files = first.parentFile?.listFiles { f -> f.isFile && (if (video0) MediaModule.isVideo(f) else MediaModule.isAudio(f)) }
            ?.sortedWith(compareBy({ it.name.lowercase() }, { it.name })).orEmpty().ifEmpty { listOf(first) }
        val wanted = state?.getString("path") ?: first.absolutePath
        index = files.indexOfFirst { it.absolutePath == wanted }.coerceAtLeast(0)
        if (files[index].absolutePath != wanted) files = listOf(first)
        resumeAt = state?.getInt("pos") ?: 0
        wasPlaying = state?.getBoolean("playing") ?: true

        video = VideoView(this)
        label = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 18f
            gravity = Gravity.CENTER
            setPadding(Ui.dp(context, 24), 0, Ui.dp(context, 24), 0)
        }
        elapsed = TextView(this).apply { setTextColor(0xFFFFFFFF.toInt()); text = "0:00" }
        total = TextView(this).apply { setTextColor(0xFFFFFFFF.toInt()); text = "0:00" }
        seek = SeekBar(this).apply {
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) { if (fromUser) elapsed.text = clock(p) }
                override fun onStartTrackingTouch(s: SeekBar) { dragging = true }
                override fun onStopTrackingTouch(s: SeekBar) { video.seekTo(s.progress); dragging = false }
            })
        }
        fun button(icon: Int, onClick: () -> Unit) = ImageButton(this).apply {
            setImageResource(icon)
            setBackgroundResource(android.R.color.transparent)
            val pad = Ui.dp(context, 14)
            setPadding(pad, pad, pad, pad)
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(Ui.dp(context, 64), Ui.dp(context, 64))
            setOnClickListener { onClick() }
        }
        playPause = button(R.drawable.ic_pause) { if (video.isPlaying) video.pause() else video.start() }
        val buttons = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            if (files.size > 1) addView(button(R.drawable.ic_prev) { play(index - 1) })
            addView(playPause)
            if (files.size > 1) addView(button(R.drawable.ic_next) { play(index + 1) })
        }
        val times = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(elapsed)
            addView(seek, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { setMargins(Ui.dp(context, 8), 0, Ui.dp(context, 8), 0) })
            addView(total)
        }
        bar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0x99000000.toInt())
            setPadding(Ui.dp(context, 12), Ui.dp(context, 4), Ui.dp(context, 12), Ui.dp(context, 4))
            addView(times)
            addView(buttons)
        }
        val root = FrameLayout(this).apply {
            setBackgroundColor(0xFF000000.toInt())
            addView(video, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER))
            addView(label, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER))
            addView(bar, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
            Ui.applyInsets(this, underActionBar = true)
            // Video: tap hides or shows the controls. Audio keeps them up.
            setOnClickListener { if (MediaModule.isVideo(files[index])) bar.visibility = if (bar.visibility == android.view.View.VISIBLE) android.view.View.GONE else android.view.View.VISIBLE }
        }
        setContentView(root)

        video.setOnPreparedListener {
            if (resumeAt > 0) video.seekTo(resumeAt)
            resumeAt = 0
            if (wasPlaying) video.start()
            bar.visibility = android.view.View.VISIBLE
        }
        video.setOnCompletionListener {
            // Music plays through the folder; a video stops at its end.
            if (MediaModule.isAudio(files[index]) && index + 1 < files.size) play(index + 1)
        }
        video.setOnErrorListener { _, _, _ ->
            Toast.makeText(this, R.string.cannot_open, Toast.LENGTH_SHORT).show()
            if (files.size < 2) finish()
            true
        }
        play(index)
    }

    private fun play(i: Int) {
        if (files.isEmpty()) return
        index = (i + files.size) % files.size
        val f = files[index]
        actionBar?.title = f.name
        actionBar?.subtitle = listOfNotNull(
            if (files.size > 1) "${index + 1}/${files.size}" else null,
            Formatter.formatShortFileSize(this, f.length()),
        ).joinToString(" · ")
        label.text = if (MediaModule.isAudio(f)) f.name else ""
        wasPlaying = true
        video.setVideoPath(f.absolutePath)
        seek.progress = 0
    }

    override fun onResume() {
        super.onResume()
        if (MediaPlaybackService.isActive()) {
            val activePath = MediaPlaybackService.activePath
            val idx = if (activePath != null) files.indexOfFirst { it.absolutePath == activePath } else -1
            if (idx >= 0) index = idx
            resumeAt = MediaPlaybackService.currentPosition()
            wasPlaying = MediaPlaybackService.isPlaying()
            MediaPlaybackService.stop(this)
            play(index)
        }
    }

    override fun onStart() { super.onStart(); ticker.post(tick) }
    override fun onStop() { ticker.removeCallbacks(tick); super.onStop() }

    override fun onPause() {
        resumeAt = video.currentPosition
        wasPlaying = video.isPlaying
        video.pause()
        val f = files.getOrNull(index)
        if (!isFinishing && !isChangingConfigurations && f != null && MediaModule.isAudio(f) && wasPlaying) {
            MediaPlaybackService.start(this, files, index, resumeAt)
        }
        android.util.Log.i("pFiles-Media", "onPause finishing=$isFinishing playing=$wasPlaying audio=${f?.let(MediaModule::isAudio)}")
        super.onPause()
    }

    override fun onSaveInstanceState(out: Bundle) {
        files.getOrNull(index)?.let { out.putString("path", it.absolutePath) }
        out.putInt("pos", resumeAt)
        out.putBoolean("playing", wasPlaying)
        super.onSaveInstanceState(out)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) { finish(); return true }
        return super.onOptionsItemSelected(item)
    }

    override fun onDestroy() {
        if (::video.isInitialized) video.stopPlayback()
        super.onDestroy()
    }
}
