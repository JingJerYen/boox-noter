package com.jingjeryen.booxnoter.record

import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.jingjeryen.booxnoter.App
import com.jingjeryen.booxnoter.BuildConfig
import com.jingjeryen.booxnoter.core.PageEdit
import com.jingjeryen.booxnoter.core.PageLayout
import com.jingjeryen.booxnoter.core.Stroke
import com.jingjeryen.booxnoter.core.rec.RecCodec
import com.jingjeryen.booxnoter.core.rec.RecEvent
import com.jingjeryen.booxnoter.core.rec.TimedStroke
import com.jingjeryen.booxnoter.storage.NotebookDb
import com.jingjeryen.booxnoter.storage.Storage
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors

/**
 * One recording session (SPEC §4): a folder of raw material for the cloud to turn into a video.
 *
 * ```
 * recordings/rec_<yyyyMMdd-HHmmss>_<id>/
 *   manifest.json    what this is: notebook, clocks, audio segments, page geometry
 *   snapshot.sqlite  the whole notebook as it was when recording started
 *   events.bin       every stroke, erase, page switch, pause/resume, marker (RecCodec v1)
 *   audio_000.ogg …  one audio file per on-air segment
 * ```
 * Times are µs since start on SystemClock.elapsedRealtimeNanos, which is also the clock of the
 * audio sync points. Pausing is the "cut point": edits made while paused are logged and the
 * renderer jumps to their result. Main-thread API; file work runs on its own thread.
 */
class Recorder private constructor(
    val dir: File,
    private val notebookId: String,
    private val notebookTitle: String,
    private val onError: (String) -> Unit,
) {
    enum class State { RECORDING, PAUSED, STOPPED }

    var state = State.RECORDING; private set

    private val t0Nanos = SystemClock.elapsedRealtimeNanos()
    private val wall0 = System.currentTimeMillis()
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "rec-writer") }
    private val out = FileOutputStream(File(dir, "events.bin"))
    private var lastSyncToDisk = 0L

    private var audio: AudioSegment? = null
    private var segment = -1
    private val segments = ArrayList<JSONObject>()
    private var codec = ""
    private var markers = 0
    private var onAirUs = 0L
    private var onAirSince = 0L

    fun nowUs(): Long = (SystemClock.elapsedRealtimeNanos() - t0Nanos) / 1000

    /** Video time so far (on-air time, pauses excluded). */
    fun airUs(): Long = onAirUs + if (state == State.RECORDING) nowUs() - onAirSince else 0L

    /** Session time of a stroke's first point, from its wall-clock start. */
    private fun startUsOf(s: Stroke): Long = (s.createdAt - wall0) * 1000

    private fun log(e: RecEvent) {
        val bytes = RecCodec.encode(e)
        writer.execute {
            try {
                out.write(bytes)
                val now = SystemClock.uptimeMillis()
                if (now - lastSyncToDisk > 2000) { out.fd.sync(); lastSyncToDisk = now }
            } catch (t: Throwable) {
                Log.e(TAG, "event write", t)
            }
        }
    }

    // ---- control ----

    private fun begin(pageId: Long) {
        writer.execute { out.write(RecCodec.header()) }
        log(RecEvent.Start(0, wall0, notebookId, pageId))
        writeManifest(complete = false)
        startSegment()
    }

    private fun startSegment() {
        segment++
        val seg = segment
        val startUs = nowUs()
        onAirSince = startUs
        log(RecEvent.Resume(startUs, seg))
        val a = AudioSegment(dir, seg,
            onSync = { frames, bootNanos -> log(RecEvent.AudioSync((bootNanos - t0Nanos) / 1000, seg, frames, AudioSegment.SAMPLE_RATE)) },
            onError = onError,
        )
        a.start()
        audio = a
        segments += JSONObject().put("index", seg).put("file", a.file?.name ?: JSONObject.NULL).put("startUs", startUs)
        if (a.codecName.isNotEmpty()) codec = a.codecName
    }

    private fun endSegment() {
        val a = audio ?: return
        audio = null
        val endUs = nowUs()
        onAirUs += endUs - onAirSince
        a.stop()
        segments.lastOrNull()?.put("endUs", endUs)
    }

    /** Cut point: stop audio; what follows is off-air until [resume]. */
    fun pause() {
        if (state != State.RECORDING) return
        val t = nowUs()
        endSegment()
        log(RecEvent.Pause(t))
        state = State.PAUSED
        flush()
    }

    fun resume() {
        if (state != State.PAUSED) return
        state = State.RECORDING
        startSegment()
    }

    fun marker() {
        if (state == State.STOPPED) return
        markers++
        log(RecEvent.Marker(nowUs()))
    }

    fun stop() {
        if (state == State.STOPPED) return
        if (state == State.RECORDING) endSegment()
        state = State.STOPPED
        log(RecEvent.Stop(nowUs()))
        writeManifest(complete = true)
        if (activeDir == dir) activeDir = null
        writer.execute { runCatching { out.fd.sync(); out.close() } }
        writer.shutdown()
    }

    private fun flush() = writer.execute { runCatching { out.fd.sync() } }

    // ---- what happens on the page ----

    fun onEdit(pageId: Long, edit: PageEdit) {
        if (state == State.STOPPED) return
        val t = nowUs()
        when (edit) {
            is PageEdit.Add -> log(RecEvent.StrokesAdded(t, pageId, edit.strokes.map { TimedStroke(startUsOf(it), it) }))
            is PageEdit.Remove -> log(RecEvent.StrokesRemoved(t, pageId, edit.strokes.map { it.id }))
            is PageEdit.Replace -> log(RecEvent.StrokesReplaced(t, pageId, edit.after.map { TimedStroke(startUsOf(it), it) }))
            is PageEdit.Swap -> {
                log(RecEvent.StrokesRemoved(t, pageId, edit.removed.map { it.id }))
                if (edit.added.isNotEmpty()) log(RecEvent.StrokesAdded(t, pageId, edit.added.map { TimedStroke(startUsOf(it), it) }))
            }
        }
    }

    fun pageShown(pageId: Long) { if (state != State.STOPPED) log(RecEvent.PageShown(nowUs(), pageId)) }

    fun pageAdded(pageId: Long, width: Float, height: Float, background: String, afterPageId: Long) {
        if (state != State.STOPPED) log(RecEvent.PageAdded(nowUs(), pageId, width, height, background, afterPageId))
    }

    fun backgroundChanged(pageId: Long, background: String) {
        if (state != State.STOPPED) log(RecEvent.BackgroundChanged(nowUs(), pageId, background))
    }

    private fun writeManifest(complete: Boolean) {
        val m = JSONObject()
            .put("format", 1)
            .put("app", BuildConfig.VERSION_NAME)
            .put("device", "${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE})")
            .put("notebookId", notebookId)
            .put("notebookTitle", notebookTitle)
            .put("startedAtWallMs", wall0)
            .put("clock", "elapsedRealtime (µs since start)")
            // How stroke start times were obtained (SPEC risk 3, PenClock).
            .put("strokeTime", "pen timestamp of the first point (wall clock); estimate at pen-up minus duration if the pen uses another clock")
            .put("pageSize", JSONObject().put("portrait", JSONArray(listOf(PageLayout.PORTRAIT_W, PageLayout.PORTRAIT_H)))
                .put("landscape", JSONArray(listOf(PageLayout.PORTRAIT_H, PageLayout.PORTRAIT_W))))
            .put("videoFrame", JSONObject().put("background", PageLayout.RECORD_BACKGROUND)
                .put("rect", JSONArray(listOf(0, 0, PageLayout.RECORD_W, PageLayout.FRAME_H))))
            .put("audio", JSONObject().put("codec", codec.ifEmpty { "none" }).put("sampleRate", AudioSegment.SAMPLE_RATE)
                .put("channels", 1).put("segments", JSONArray(segments)))
            .put("markers", markers)
            .put("airDurationUs", onAirUs)
            .put("durationUs", nowUs())
            .put("complete", complete)
        val text = m.toString(2)
        writer.execute { runCatching { File(dir, "manifest.json").writeText(text) } }
    }

    companion object {
        private const val TAG = "Recorder"

        /** The folder being recorded into right now, if any: not to be played or deleted. */
        @Volatile var activeDir: File? = null; private set

        /**
         * Starts recording [notebookId] showing [pageId]: makes the folder, snapshots the notebook
         * (on the io thread, so after every write already queued), then starts audio.
         */
        fun start(db: NotebookDb, notebookId: String, notebookTitle: String, pageId: Long, onError: (String) -> Unit): Recorder {
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val dir = File(Storage.recordingsDir(), "rec_${stamp}_${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
            App.io.execute { runCatching { db.snapshotTo(File(dir, "snapshot.sqlite")) }.onFailure { Log.e(TAG, "snapshot", it) } }
            activeDir = dir
            return Recorder(dir, notebookId, notebookTitle, onError).also { it.begin(pageId) }
        }
    }
}
