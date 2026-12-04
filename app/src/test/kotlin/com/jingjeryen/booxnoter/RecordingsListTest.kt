package com.jingjeryen.booxnoter

import com.jingjeryen.booxnoter.record.RecordingsList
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RecordingsListTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun rec(name: String, notebook: String, air: Long = 4_000_000, recovered: Boolean = false): File =
        File(tmp.root, name).apply {
            mkdirs()
            File(this, "manifest.json").writeText(
                """{"notebookId":"$notebook","notebookTitle":"t","startedAtWallMs":0,"airDurationUs":$air,"markers":2,
                   "audio":{"segments":[{"index":0}]},"complete":true,"recovered":$recovered}""")
            File(this, "audio_000.ogg").writeBytes(ByteArray(2000))
        }

    @Test fun loadsNewestFirst_filteredByNotebook() {
        rec("rec_20261204-100000_a", "nb1"); rec("rec_20261204-120000_b", "nb2"); rec("rec_20261204-110000_c", "nb1")
        File(tmp.root, "not-a-recording").mkdirs()
        assertEquals(listOf("rec_20261204-120000_b", "rec_20261204-110000_c", "rec_20261204-100000_a"),
            RecordingsList.load(null, tmp.root).map { it.dir.name })
        assertEquals(listOf("rec_20261204-110000_c", "rec_20261204-100000_a"),
            RecordingsList.load("nb1", tmp.root).map { it.dir.name })
    }

    @Test fun label_showsLengthAndState_andNotebookInTheFullList() {
        rec("rec_20261204-100000_a", "nb1", air = 65_000_000, recovered = true)
        val item = RecordingsList.load(null, tmp.root).single()
        val l = RecordingsList.label(item)
        assertTrue(l, l.contains("1:05 · 1 段 · 2 標記 · 2 KB（中斷後救回）"))
        assertTrue(RecordingsList.label(item, "物理").startsWith("物理 · "))
    }

    @Test fun deleteSeveral() {
        rec("rec_1", "nb"); rec("rec_2", "nb"); rec("rec_3", "nb")
        val items = RecordingsList.load(null, tmp.root)
        assertEquals(2, RecordingsList.delete(items.take(2)))
        assertEquals(listOf("rec_1"), RecordingsList.load(null, tmp.root).map { it.dir.name })
        assertFalse(File(tmp.root, "rec_3").exists())
    }
}
