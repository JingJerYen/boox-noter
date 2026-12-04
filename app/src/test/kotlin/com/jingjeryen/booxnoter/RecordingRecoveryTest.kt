package com.jingjeryen.booxnoter

import com.jingjeryen.booxnoter.core.Ids
import com.jingjeryen.booxnoter.core.StrokeBuilder
import com.jingjeryen.booxnoter.core.rec.RecCodec
import com.jingjeryen.booxnoter.core.rec.RecEvent
import com.jingjeryen.booxnoter.core.rec.TimedStroke
import com.jingjeryen.booxnoter.record.RecordingRecovery
import com.jingjeryen.booxnoter.record.RecordingRecovery.Outcome
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Recordings left behind by a crash: rebuilt when they hold something, deleted when not. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RecordingRecoveryTest {
    @get:Rule val tmp = TemporaryFolder()

    private val startManifest = """{"format":1,"notebookId":"nb","startedAtWallMs":1,
        "audio":{"codec":"opus","sampleRate":48000,"channels":1,"segments":[{"index":0,"file":"audio_000.ogg","startUs":0}]},
        "markers":0,"airDurationUs":0,"durationUs":0,"complete":false}"""

    private fun rec(name: String, manifest: String?, vararg events: RecEvent, audio: Int = 1000): File {
        val dir = File(tmp.root, name).apply { mkdirs() }
        manifest?.let { File(dir, "manifest.json").writeText(it) }
        File(dir, "events.bin").outputStream().use { o -> o.write(RecCodec.header()); events.forEach { o.write(RecCodec.encode(it)) } }
        File(dir, "audio_000.ogg").writeBytes(ByteArray(audio))
        return dir
    }

    private val stroke = StrokeBuilder(3f, 0L).apply { add(1f, 1f, 0.5f, 0); add(9f, 9f, 0.5f, 10) }.build(Ids.next())

    @Test fun crashAfterWriting_isRebuilt() {
        val dir = rec("rec_a", startManifest,
            RecEvent.Start(0, 1, "nb", 1), RecEvent.Resume(0, 0),
            RecEvent.StrokesAdded(1_000_000, 1, listOf(TimedStroke(900_000, stroke))),
            RecEvent.Marker(2_000_000), RecEvent.AudioSync(3_000_000, 0, 144_000, 48_000))
        assertEquals(Outcome.RECOVERED, RecordingRecovery.recover(dir))
        val m = JSONObject(File(dir, "manifest.json").readText())
        assertTrue(m.getBoolean("complete")); assertTrue(m.getBoolean("recovered"))
        assertEquals(3_000_000, m.getLong("airDurationUs"))
        assertEquals(1, m.getInt("markers"))
        val seg = m.getJSONObject("audio").getJSONArray("segments").getJSONObject(0)
        assertEquals("audio_000.ogg", seg.getString("file")); assertEquals(3_000_000, seg.getLong("endUs"))
        assertEquals(Outcome.UNTOUCHED, RecordingRecovery.recover(dir)) // now complete
    }

    @Test fun crashAtStart_isDeleted() {
        val dir = rec("rec_b", startManifest, RecEvent.Start(0, 1, "nb", 1), RecEvent.Resume(0, 0), audio = 100)
        assertEquals(Outcome.DELETED, RecordingRecovery.recover(dir))
        assertFalse(dir.exists())
    }

    @Test fun finishedRecording_isLeftAlone() {
        val done = startManifest.replace("\"complete\":false", "\"complete\":true")
        val dir = rec("rec_c", done, RecEvent.Start(0, 1, "nb", 1))
        assertEquals(Outcome.UNTOUCHED, RecordingRecovery.recover(dir))
        assertEquals(done, File(dir, "manifest.json").readText())
    }
}
