package com.jingjeryen.booxnoter

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.jingjeryen.booxnoter.core.StrokeBuilder
import com.jingjeryen.booxnoter.drive.DriveException
import com.jingjeryen.booxnoter.drive.DriveRemote
import com.jingjeryen.booxnoter.drive.DriveState
import com.jingjeryen.booxnoter.drive.DriveSync
import com.jingjeryen.booxnoter.storage.LibraryDb
import com.jingjeryen.booxnoter.storage.NotebookDb
import com.jingjeryen.booxnoter.storage.Storage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** The upload pass against an in-memory Drive: what goes where, and what is not sent twice. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DriveSyncTest {

    private class FakeDrive : DriveRemote {
        class Node(val id: String, val parent: String, val name: String, val folder: Boolean, var bytes: ByteArray = ByteArray(0))
        val nodes = LinkedHashMap<String, Node>()
        var uploads = 0
        val pruned = ArrayList<String>()
        private var next = 0
        override fun pruneRevisions(fileId: String) { pruned += nodes.getValue(fileId).name }
        override fun find(parentId: String, name: String, folder: Boolean) =
            nodes.values.firstOrNull { it.parent == parentId && it.name == name && it.folder == folder }?.id
        override fun createFolder(parentId: String, name: String) = "d${next++}".also { nodes[it] = Node(it, parentId, name, true) }
        override fun upload(parentId: String, name: String, file: File, mime: String, existingId: String?): String {
            uploads++
            if (existingId != null) {
                val n = nodes[existingId] ?: throw DriveException(404, "gone")
                n.bytes = file.readBytes(); return existingId
            }
            if (parentId !in nodes && parentId != "root") throw DriveException(404, "no parent")
            return "f${next++}".also { nodes[it] = Node(it, parentId, name, false, file.readBytes()) }
        }
        fun path(id: String): String { val n = nodes.getValue(id); return if (n.parent == "root") n.name else path(n.parent) + "/" + n.name }
        fun files() = nodes.values.filter { !it.folder }.map { path(it.id) }.sorted()
    }

    private val ctx get() = ApplicationProvider.getApplicationContext<Context>()

    @Before fun setUp() {
        Storage.accessOverride = true
        LibraryDb.resetForTests()
        Storage.root().deleteRecursively()
        File(ctx.filesDir, "drive-state.json").delete()
    }

    private fun addStroke(nbId: String) = NotebookDb.open(Storage.notebookFile(nbId)).use { db ->
        val b = StrokeBuilder(3.2f, 1L); for (i in 0..10) b.add(100f + i * 10, 300f, 0.6f, i * 8)
        db.insertStrokes(db.pages().first().id, listOf(b.build(System.nanoTime())))
    }

    private fun sync(drive: FakeDrive) = DriveSync(ctx, drive, DriveState.load(ctx)).run()

    @Test
    fun uploadsWhatChangedAndOnlyThat() {
        val lib = LibraryDb.get()
        val folder = lib.createFolder("物理", null)
        val nb = lib.create("Lie Group", folder.id)
        addStroke(nb.id)
        // A finished and an unfinished recording, and a crash log.
        File(Storage.recordingsDir(), "rec_done").apply { mkdirs() }.let { d ->
            File(d, "manifest.json").writeText("""{"complete":true}"""); File(d, "audio_000.ogg").writeBytes(ByteArray(1000))
        }
        File(Storage.recordingsDir(), "rec_crashed").apply { mkdirs() }.let { d -> File(d, "manifest.json").writeText("""{"complete":false}""") }
        File(Storage.logsDir(), "crash-1.txt").writeText("boom")

        val drive = FakeDrive()
        val summary = sync(drive)
        assertEquals(
            listOf(
                "BooxNoter/logs/crash-1.txt",
                "BooxNoter/recordings/rec_done/audio_000.ogg",
                "BooxNoter/recordings/rec_done/manifest.json",
                "BooxNoter/物理/Lie Group/Lie Group.bnote",
                "BooxNoter/物理/Lie Group/Lie Group.pdf",
            ),
            drive.files(),
        )
        assertTrue(summary, summary.contains("筆記本 1 本、錄影素材 1 份、日誌 1 個"))
        // The uploaded .bnote is a readable SQLite snapshot.
        val bnote = drive.nodes.values.first { it.name == "Lie Group.bnote" }
        assertTrue(String(bnote.bytes, 0, 15, Charsets.US_ASCII).startsWith("SQLite format 3"))

        assertTrue(drive.pruned.isEmpty()) // new files have no old versions
        assertTrue(DriveSync.hasWork(DriveState.load(ctx)).not())

        // Nothing changed: nothing sent.
        drive.uploads = 0
        sync(drive)
        assertEquals(0, drive.uploads)

        // The notebook changes: its two files are replaced in place, nothing else is sent.
        Thread.sleep(5)
        lib.touch(nb.id, 1)
        assertTrue(DriveSync.hasWork(DriveState.load(ctx)))
        sync(drive)
        assertEquals(2, drive.uploads)
        assertEquals(5, drive.files().size)
        // Replaced in place, and their old versions dropped.
        assertEquals(listOf("Lie Group.bnote", "Lie Group.pdf"), drive.pruned)
    }

    @Test
    fun keepsTheCurrentVersionAndOneOlder() {
        val revs = listOf(
            "r3" to "2026-12-09T10:00:00.000Z", "r1" to "2026-12-09T08:00:00.000Z",
            "head" to "2026-12-09T11:00:00.000Z", "r2" to "2026-12-09T09:00:00.000Z",
        )
        assertEquals(listOf("r2", "r1"), com.jingjeryen.booxnoter.drive.DriveApi.revisionsToDelete("head", revs))
        assertEquals(emptyList<String>(), com.jingjeryen.booxnoter.drive.DriveApi.revisionsToDelete("head", revs.filter { it.first in setOf("head", "r1") }))
        assertEquals(emptyList<String>(), com.jingjeryen.booxnoter.drive.DriveApi.revisionsToDelete("head", listOf("head" to "x")))
    }

    @Test
    fun aFolderDeletedInDriveIsMadeAgain() {
        val nb = LibraryDb.get().create("筆記")
        val drive = FakeDrive()
        sync(drive)
        assertEquals(listOf("BooxNoter/筆記/筆記.bnote", "BooxNoter/筆記/筆記.pdf"), drive.files())
        // The user deletes the BooxNoter folder in Drive; the notebook changes again.
        drive.nodes.clear()
        Thread.sleep(5)
        LibraryDb.get().touch(nb.id, 1)
        sync(drive)
        assertEquals(listOf("BooxNoter/筆記/筆記.bnote", "BooxNoter/筆記/筆記.pdf"), drive.files())
    }
}
