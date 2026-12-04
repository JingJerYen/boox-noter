package com.jingjeryen.booxnoter.record

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import com.jingjeryen.booxnoter.App
import com.jingjeryen.booxnoter.core.PageLayout
import com.jingjeryen.booxnoter.core.Stroke
import com.jingjeryen.booxnoter.core.rec.RecCodec
import com.jingjeryen.booxnoter.core.rec.RecEvent
import com.jingjeryen.booxnoter.core.rec.Replay
import com.jingjeryen.booxnoter.editor.Background
import com.jingjeryen.booxnoter.editor.InkRenderer
import com.jingjeryen.booxnoter.storage.NotebookDb
import org.json.JSONObject
import java.io.File

/**
 * Plays a recording on the device (M4b): the handwriting replayed with [Replay] (the same rules as
 * the cloud renderer, tools/booxnoter_rec.py) in a 16:9 frame, with the audio in sync. Recording
 * pages show their video frame; other pages are letterboxed whole, as in the cloud video.
 *
 * The clock is the audio while a segment plays (it is what the ear checks), the uptime clock in
 * between. The picture redraws a few times a second: e-ink shows no more.
 */
class ReplayActivity : Activity() {

    private class AudioSeg(val file: File, val startUs: Long, val endUs: Long)

    private class Loaded(
        val replay: Replay,
        val sizes: Map<Long, Pair<Float, Float>>,
        val audio: List<AudioSeg>,
        val title: String,
    )

    private lateinit var view: ReplayView
    private lateinit var playButton: TextView
    private lateinit var timeLabel: TextView
    private lateinit var seek: SeekBar
    private val main = Handler(Looper.getMainLooper())

    private var data: Loaded? = null
    private var playing = false
    /** Air time (µs) at [baseAt]; while playing it advances with the uptime clock. */
    private var baseAir = 0L
    private var baseAt = 0L
    private var player: MediaPlayer? = null
    private var playerSeg = -1

    private val tick = object : Runnable {
        override fun run() {
            update()
            if (playing) main.postDelayed(this, TICK_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        val dir = File(intent.getStringExtra(EXTRA_DIR) ?: run { finish(); return })

        view = ReplayView(this)
        playButton = button("▶ 播放") { if (playing) pause() else play() }
        timeLabel = TextView(this).apply { textSize = 22f; setTextColor(Color.BLACK); gravity = Gravity.CENTER; setPadding(24, 0, 24, 0) }
        seek = SeekBar(this).apply {
            max = 1000
            // The default accent colour is invisible on monochrome e-ink.
            val black = android.content.res.ColorStateList.valueOf(Color.BLACK)
            progressTintList = black; thumbTintList = black
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0xFFB0B0B0.toInt())
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                    if (fromUser) data?.let { seekTo(it.replay.airDurationUs * p / 1000) }
                }
                override fun onStartTrackingTouch(s: SeekBar) = Unit
                override fun onStopTrackingTouch(s: SeekBar) = Unit
            })
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.WHITE)
            addView(playButton)
            addView(button("−10 秒") { seekTo(currentAir() - 10_000_000) })
            addView(button("+10 秒") { seekTo(currentAir() + 10_000_000) })
            addView(timeLabel)
            addView(seek, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(button("關閉") { finish() })
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, BAR_H))
        })
        timeLabel.text = "載入中…"

        App.io.execute {
            val loaded = runCatching { load(dir) }.onFailure { Log.e(TAG, "load", it) }.getOrNull()
            main.post {
                if (isFinishing) return@post
                if (loaded == null) { timeLabel.text = "無法讀取這份錄影素材"; return@post }
                data = loaded
                view.replay = loaded.replay; view.sizes = loaded.sizes
                update()
            }
        }
    }

    private fun button(label: String, onClick: () -> Unit) = TextView(this).apply {
        text = label; textSize = 22f; setTextColor(Color.BLACK); gravity = Gravity.CENTER
        setPadding(28, 0, 28, 0)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT)
        setOnClickListener { onClick() }
    }

    private fun load(dir: File): Loaded {
        val manifest = JSONObject(File(dir, "manifest.json").readText())
        val events = RecCodec.read(File(dir, "events.bin").readBytes()).events
        val initial = HashMap<Long, List<Stroke>>()
        val bgs = HashMap<Long, String>()
        val sizes = HashMap<Long, Pair<Float, Float>>()
        NotebookDb.openReadOnly(File(dir, "snapshot.sqlite")).use { db ->
            for (p in db.pages()) {
                initial[p.id] = db.strokes(p.id); bgs[p.id] = p.background; sizes[p.id] = p.width to p.height
            }
        }
        for (e in events) if (e is RecEvent.PageAdded) sizes[e.pageId] = e.width to e.height
        val segs = manifest.optJSONObject("audio")?.optJSONArray("segments")
        val audio = ArrayList<AudioSeg>()
        if (segs != null) for (i in 0 until segs.length()) {
            val s = segs.getJSONObject(i)
            val name = s.optString("file", "")
            if (name.isEmpty() || name == "null") continue
            val f = File(dir, name)
            if (f.exists()) audio += AudioSeg(f, s.optLong("startUs"), s.optLong("endUs", Long.MAX_VALUE))
        }
        return Loaded(Replay(events, initial, bgs), sizes, audio, manifest.optString("notebookTitle"))
    }

    // ---- the clock ----

    private fun currentAir(): Long {
        val d = data ?: return 0L
        val t = if (playing) baseAir + (SystemClock.uptimeMillis() - baseAt) * 1000 else baseAir
        return t.coerceIn(0L, d.replay.airDurationUs)
    }

    private fun play() {
        val d = data ?: return
        if (currentAir() >= d.replay.airDurationUs) baseAir = 0L
        baseAt = SystemClock.uptimeMillis()
        playing = true
        playButton.text = "❚❚ 暫停"
        syncAudio(force = true)
        main.removeCallbacks(tick); main.post(tick)
    }

    private fun pause() {
        baseAir = currentAir()
        playing = false
        playButton.text = "▶ 播放"
        stopAudio()
        main.removeCallbacks(tick)
        update()
    }

    private fun seekTo(air: Long) {
        val d = data ?: return
        baseAir = air.coerceIn(0L, d.replay.airDurationUs)
        baseAt = SystemClock.uptimeMillis()
        if (playing) syncAudio(force = true)
        update()
    }

    // ---- audio ----

    /** Plays the audio segment that covers the current moment, from the right offset. */
    private fun syncAudio(force: Boolean) {
        val d = data ?: return
        val t = d.replay.sessionTimeAt(currentAir())
        val i = d.audio.indexOfFirst { t >= it.startUs && t < it.endUs }
        if (i < 0) { stopAudio(); return }
        val seg = d.audio[i]
        val p = player
        if (p != null && playerSeg == i && !force) {
            // The audio is the clock: follow it if the picture drifted.
            val audioAir = d.replay.airTimeAt(seg.startUs + p.currentPosition * 1000L)
            if (kotlin.math.abs(audioAir - currentAir()) > RESYNC_US) { baseAir = audioAir; baseAt = SystemClock.uptimeMillis() }
            return
        }
        stopAudio()
        player = runCatching {
            MediaPlayer().apply {
                setDataSource(seg.file.path)
                prepare()
                seekTo(((t - seg.startUs) / 1000).toInt())
                start()
            }
        }.onFailure { Log.w(TAG, "audio ${seg.file.name}", it) }.getOrNull()
        playerSeg = if (player != null) i else -1
    }

    private fun stopAudio() {
        player?.let { runCatching { it.stop() }; it.release() }
        player = null; playerSeg = -1
    }

    // ---- the picture ----

    private fun update() {
        val d = data ?: return
        if (playing) syncAudio(force = false)
        val air = currentAir()
        if (playing && air >= d.replay.airDurationUs) { baseAir = d.replay.airDurationUs; pause(); return }
        view.show(d.replay.sessionTimeAt(air))
        timeLabel.text = "${fmt(air)} / ${fmt(d.replay.airDurationUs)}"
        if (d.replay.airDurationUs > 0) seek.progress = (air * 1000 / d.replay.airDurationUs).toInt()
    }

    private fun fmt(us: Long): String { val s = us / 1_000_000; return "%d:%02d".format(s / 60, s % 60) }

    override fun onPause() {
        super.onPause()
        if (playing) pause()
    }

    override fun onDestroy() {
        super.onDestroy()
        main.removeCallbacksAndMessages(null)
        stopAudio()
    }

    companion object {
        const val EXTRA_DIR = "recording_dir"
        private const val TAG = "Replay"
        private const val TICK_MS = 150L
        private const val RESYNC_US = 150_000L
        private const val BAR_H = 110
    }
}

/**
 * One frame of a [Replay] in a 16:9 box. The page with its whole strokes is cached and redrawn
 * only when that set changes; strokes still being written are drawn on top every frame.
 */
private class ReplayView(context: Context) : View(context) {
    var replay: Replay? = null
    var sizes: Map<Long, Pair<Float, Float>> = emptyMap()

    private var frame: Replay.Frame? = null
    private var cache: Bitmap? = null
    private var cacheKey: Any? = null
    private val video = RectF()
    private val outside = Paint().apply { color = 0xFFE6E6E6.toInt() }

    fun show(sessionUs: Long) {
        frame = replay?.frameAt(sessionUs)
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        c.drawColor(Color.WHITE)
        val f = frame ?: return
        // 16:9 box, centred.
        val w = width.toFloat(); val h = height.toFloat()
        val vw = minOf(w, h * 16f / 9f); val vh = vw * 9f / 16f
        video.set((w - vw) / 2f, (h - vh) / 2f, (w + vw) / 2f, (h + vh) / 2f)

        val (pw, ph) = sizes[f.pageId] ?: (PageLayout.PORTRAIT_W to PageLayout.PORTRAIT_H)
        val record = f.background == PageLayout.RECORD_BACKGROUND
        val s: Float; val ox: Float; val oy: Float
        if (record) { s = vw / pw; ox = video.left; oy = video.top }
        else { s = minOf(vw / pw, vh / ph); ox = video.left + (vw - pw * s) / 2f; oy = video.top + (vh - ph * s) / 2f }

        // Moved strokes keep their ids but are new objects: key on the objects themselves.
        val key = listOf(f.pageId, f.background, f.strokes.size, f.strokes.sumOf { System.identityHashCode(it).toLong() }, width, height)
        if (key != cacheKey || cache == null) {
            val bmp = cache?.takeIf { it.width == width && it.height == height }
                ?: Bitmap.createBitmap(width.coerceAtLeast(1), height.coerceAtLeast(1), Bitmap.Config.ARGB_8888).also { cache?.recycle(); cache = it }
            val bc = Canvas(bmp)
            bc.drawColor(Color.WHITE)
            bc.drawRect(video, outside)
            bc.save()
            bc.clipRect(video)
            bc.translate(ox, oy); bc.scale(s, s)
            bc.clipRect(0f, 0f, pw, if (record) PageLayout.FRAME_H else ph)
            InkRenderer.drawBackground(bc, Background.of(f.background ?: "blank"), pw, ph)
            f.strokes.forEach { InkRenderer.drawStroke(bc, it) }
            bc.restore()
            cacheKey = key
        }
        c.drawBitmap(cache!!, 0f, 0f, null)
        if (f.partial.isNotEmpty()) {
            c.save()
            c.clipRect(video)
            c.translate(ox, oy); c.scale(s, s)
            f.partial.forEach { InkRenderer.drawStroke(c, it) }
            c.restore()
        }
    }
}
