package com.jingjeryen.booxnoter.record

import android.util.Log
import com.jingjeryen.booxnoter.core.rec.RecCodec
import com.jingjeryen.booxnoter.core.rec.RecSalvage
import com.jingjeryen.booxnoter.storage.Storage
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Tidies recordings that never reached Stop (the app crashed or was killed while recording). Run
 * once at process start, when no recording can be in progress.
 *
 * Their manifest was written only at the start, so they list no audio and no duration. One that
 * holds something ([RecSalvage.worthKeeping]) gets its manifest rebuilt from the event log and is
 * marked complete + recovered, so it can be played and uploaded like any other. The rest are
 * deleted: a recording that died as it started has nothing in it.
 */
object RecordingRecovery {
    private const val TAG = "RecordingRecovery"

    enum class Outcome { RECOVERED, DELETED, UNTOUCHED }

    fun run(root: File = Storage.recordingsDir()) {
        val dirs = root.listFiles { f -> f.isDirectory && f.name.startsWith("rec_") }.orEmpty()
        for (dir in dirs) {
            val outcome = runCatching { recover(dir) }.getOrElse { Log.e(TAG, dir.name, it); Outcome.UNTOUCHED }
            if (outcome != Outcome.UNTOUCHED) Log.i(TAG, "${dir.name}: $outcome")
        }
    }

    fun recover(dir: File): Outcome {
        val manifestFile = File(dir, "manifest.json")
        val manifest = runCatching { JSONObject(manifestFile.readText()) }.getOrNull()
        if (manifest != null && manifest.optBoolean("complete")) return Outcome.UNTOUCHED
        val eventsFile = File(dir, "events.bin")
        val events = runCatching { RecCodec.read(eventsFile.readBytes()).events }.getOrDefault(emptyList())
        val sum = RecSalvage.summarize(events)
        if (!RecSalvage.worthKeeping(sum)) {
            dir.deleteRecursively()
            return Outcome.DELETED
        }
        if (manifest == null) return Outcome.UNTOUCHED // has content but nothing to say whose: leave it
        val segments = JSONArray()
        var codec = "none"
        for (s in sum.segments) {
            val audio = listOf("ogg" to "opus", "m4a" to "aac")
                .map { (ext, c) -> File(dir, "audio_%03d.%s".format(s.index, ext)) to c }
                .firstOrNull { it.first.length() > 0 }
            audio?.let { codec = it.second }
            segments.put(JSONObject().put("index", s.index).put("file", audio?.first?.name ?: JSONObject.NULL)
                .put("startUs", s.startUs).put("endUs", s.endUs))
        }
        (manifest.optJSONObject("audio") ?: JSONObject().also { manifest.put("audio", it) }).put("codec", codec).put("segments", segments)
        manifest.put("markers", sum.markers)
            .put("airDurationUs", sum.airUs)
            .put("durationUs", sum.durationUs)
            .put("complete", true)
            .put("recovered", true)
        val tmp = File(dir, "manifest.json.tmp")
        tmp.writeText(manifest.toString(2))
        if (!tmp.renameTo(manifestFile)) { manifestFile.delete(); tmp.renameTo(manifestFile) }
        return Outcome.RECOVERED
    }
}
