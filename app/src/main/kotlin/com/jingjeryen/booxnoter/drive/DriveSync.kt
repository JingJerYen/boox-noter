package com.jingjeryen.booxnoter.drive

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.jingjeryen.booxnoter.storage.LibraryDb
import com.jingjeryen.booxnoter.storage.NotebookDb
import com.jingjeryen.booxnoter.storage.NotebookExport
import com.jingjeryen.booxnoter.storage.Storage
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * What has reached Drive, so each run uploads only what changed: Drive ids of the folders and
 * files this app made (by path), each notebook's updated_at at its last upload, the recordings
 * and logs sent. Kept in the app's private files (not in Documents: it describes this device).
 */
class DriveState private constructor(private val file: File, private val json: JSONObject) {
    var connected: Boolean
        get() = json.optBoolean("connected")
        set(v) { json.put("connected", v) }

    val lastRunAt get() = json.optLong("lastRunAt")
    val lastResult: String get() = json.optString("lastResult")
    val lastError: String get() = json.optString("lastError")

    private fun map(name: String) = json.optJSONObject(name) ?: JSONObject().also { json.put(name, it) }

    fun folder(path: String): String? = map("folders").optString(path).ifEmpty { null }
    fun setFolder(path: String, id: String) { map("folders").put(path, id) }
    fun file(path: String): String? = map("files").optString(path).ifEmpty { null }
    fun setFile(path: String, id: String) { map("files").put(path, id) }

    /** Drops cached ids under [prefix] (a folder deleted in Drive): they are looked up again. */
    fun forgetUnder(prefix: String) {
        for (m in listOf(map("folders"), map("files"))) {
            val gone = m.keys().asSequence().filter { it == prefix || it.startsWith("$prefix/") }.toList()
            gone.forEach { m.remove(it) }
        }
    }

    fun notebookUploadedAt(id: String) = map("notebooks").optLong(id, -1L)
    fun setNotebookUploaded(id: String, updatedAt: Long) { map("notebooks").put(id, updatedAt) }
    fun recordingSent(name: String) = map("recordings").has(name)
    fun setRecordingSent(name: String) { map("recordings").put(name, true) }
    fun logSize(name: String) = map("logs").optLong(name, -1L)
    fun setLogSize(name: String, size: Long) { map("logs").put(name, size) }

    fun finished(result: String?, error: String?) {
        json.put("lastRunAt", System.currentTimeMillis())
        if (result != null) json.put("lastResult", result)
        json.put("lastError", error ?: "")
    }

    @Synchronized fun save() {
        val tmp = File(file.path + ".tmp")
        tmp.writeText(json.toString())
        if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
    }

    companion object {
        private val lock = Any()
        fun load(context: Context): DriveState = synchronized(lock) {
            val f = File(context.filesDir, "drive-state.json")
            val j = runCatching { JSONObject(f.readText()) }.getOrNull() ?: JSONObject()
            DriveState(f, j)
        }
    }
}

/**
 * One upload pass (SPEC §7). Drive layout:
 * ```
 * BooxNoter/<folder path>/<notebook>/<notebook>.bnote + <notebook>.pdf
 * BooxNoter/recordings/<rec_id>/...      finished recordings
 * BooxNoter/logs/...                     crash logs
 * ```
 * The .bnote is a VACUUM INTO snapshot (consistent even while the editor writes); the PDF is
 * exported fresh, also into Documents/BooxNoter/exports.
 */
class DriveSync(private val context: Context, private val api: DriveRemote, private val state: DriveState) {
    private var uploaded = 0

    /** Returns a one-line summary for the status dialog. */
    fun run(): String {
        val lib = LibraryDb.get()
        val tmp = File(context.cacheDir, "drive").apply { mkdirs() }
        var notebooks = 0
        for (nb in lib.list()) {
            if (!notebookChanged(state, nb.id, nb.updatedAt)) continue
            val src = Storage.notebookFile(nb.id)
            if (!src.exists()) continue
            val name = Storage.safeFileName(nb.title)
            val path = listOf(ROOT) + lib.path(nb.folderId).map { Storage.safeFileName(it.name) } + name
            val snap = File(tmp, "$name.bnote")
            val pdf = NotebookDb.open(src).use { db -> db.snapshotTo(snap); NotebookExport.pdf(db, nb.title) }
            put(path, snap.name, snap)
            put(path, pdf.file.name, pdf.file)
            snap.delete()
            state.setNotebookUploaded(nb.id, nb.updatedAt); state.save()
            notebooks++
        }
        var recordings = 0
        for (dir in Storage.recordingsDir().listFiles { f -> f.isDirectory }.orEmpty().sortedBy { it.name }) {
            if (!recordingDue(state, dir)) continue
            for (f in dir.listFiles { f -> f.isFile }.orEmpty().sortedBy { it.name }) put(listOf(ROOT, "recordings", dir.name), f.name, f)
            state.setRecordingSent(dir.name); state.save()
            recordings++
        }
        var logs = 0
        for (f in Storage.logsDir().listFiles { f -> f.isFile }.orEmpty()) {
            if (!logChanged(state, f)) continue
            put(listOf(ROOT, "logs"), f.name, f)
            state.setLogSize(f.name, f.length()); state.save()
            logs++
        }
        return "筆記本 $notebooks 本、錄影素材 $recordings 份、日誌 $logs 個（共 $uploaded 個檔案）"
    }

    /** The Drive id of folder [path], creating the missing parts. */
    private fun folder(path: List<String>): String {
        var parent = "root"
        for (i in path.indices) {
            val key = path.take(i + 1).joinToString("/")
            parent = state.folder(key) ?: (api.find(parent, path[i], folder = true) ?: api.createFolder(parent, path[i]))
                .also { state.setFolder(key, it) }
        }
        return parent
    }

    private fun put(path: List<String>, name: String, file: File) {
        val key = (path + name).joinToString("/")
        fun attempt(): String {
            val parent = folder(path)
            val existing = state.file(key) ?: api.find(parent, name, folder = false)
            val id = api.upload(parent, name, file, DriveApi.mimeOf(name), existing)
            // Replaced in place: drop the old versions. Not worth failing the pass over.
            if (existing != null) runCatching { api.pruneRevisions(id) }.onFailure { Log.w(TAG, "prune $name", it) }
            return id
        }
        val id = try { attempt() } catch (e: DriveException) {
            if (e.code != 404) throw e
            // Deleted in Drive since the last run: look everything up again once.
            state.forgetUnder(path.first())
            attempt()
        }
        state.setFile(key, id)
        uploaded++
    }

    companion object {
        const val ROOT = "BooxNoter"
        private const val WORK = "drive-sync"
        private const val PERIODIC = "drive-sync-periodic"
        private const val TAG = "DriveSync"

        /** One pass at a time: the one-off and the periodic worker may start together. */
        val LOCK = Any()

        private fun notebookChanged(state: DriveState, id: String, updatedAt: Long) = state.notebookUploadedAt(id) < updatedAt

        /** Finished (manifest complete: not still recording) and not yet sent. */
        private fun recordingDue(state: DriveState, dir: File): Boolean {
            if (state.recordingSent(dir.name)) return false
            return runCatching { JSONObject(File(dir, "manifest.json").readText()).optBoolean("complete") }.getOrDefault(false)
        }

        private fun logChanged(state: DriveState, f: File) = state.logSize(f.name) != f.length()

        /** Whether a pass would upload anything: checked before asking for a token, so an idle periodic run costs nothing. */
        fun hasWork(state: DriveState): Boolean {
            if (LibraryDb.get().list().any { notebookChanged(state, it.id, it.updatedAt) && Storage.notebookFile(it.id).exists() }) return true
            if (Storage.recordingsDir().listFiles { f -> f.isDirectory }.orEmpty().any { recordingDue(state, it) }) return true
            return Storage.logsDir().listFiles { f -> f.isFile }.orEmpty().any { logChanged(state, it) }
        }

        /**
         * Every 15 minutes (WorkManager's shortest period) on Wi-Fi, so a notebook left open for a
         * long time still reaches Drive. Kept if already scheduled.
         */
        fun schedulePeriodic(context: Context) {
            if (!DriveState.load(context).connected) return
            val req = androidx.work.PeriodicWorkRequest.Builder(DriveSyncWorker::class.java, 15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build())
                .build()
            runCatching {
                WorkManager.getInstance(context).enqueueUniquePeriodicWork(PERIODIC, androidx.work.ExistingPeriodicWorkPolicy.KEEP, req)
            }.onFailure { Log.w(TAG, "schedulePeriodic", it) }
        }

        /**
         * Queues an upload pass for when there is Wi-Fi (an unmetered network). Does nothing until
         * Drive is connected. A pass already queued or running is kept: what changes meanwhile goes
         * with the next one.
         */
        fun schedule(context: Context) {
            if (!DriveState.load(context).connected) return
            val req = OneTimeWorkRequest.Builder(DriveSyncWorker::class.java)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build())
                .setBackoffCriteria(androidx.work.BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .build()
            runCatching { WorkManager.getInstance(context).enqueueUniqueWork(WORK, ExistingWorkPolicy.KEEP, req) }
                .onFailure { Log.w(TAG, "schedule", it) }
            schedulePeriodic(context) // every trigger also makes sure the 15-minute one exists

        }

        fun cancel(context: Context) {
            runCatching { WorkManager.getInstance(context).cancelUniqueWork(WORK) }
            runCatching { WorkManager.getInstance(context).cancelUniqueWork(PERIODIC) }
        }
    }
}

class DriveSyncWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val ctx = applicationContext
        val state = DriveState.load(ctx)
        if (!state.connected || !Storage.hasAccess()) return Result.success()
        return synchronized(DriveSync.LOCK) { upload(ctx, DriveState.load(ctx)) }
    }

    private fun upload(ctx: Context, state: DriveState): Result {
        if (!DriveSync.hasWork(state)) return Result.success()
        val token = try {
            DriveAuth.tokenOrNull(ctx)
        } catch (t: Throwable) {
            state.finished(null, "取得授權失敗：${t.message}"); state.save()
            return if (runAttemptCount < 5) Result.retry() else Result.failure()
        }
        if (token == null) {
            state.finished(null, "需要重新連接 Google Drive（授權已失效）"); state.save()
            return Result.failure()
        }
        return try {
            val summary = DriveSync(ctx, DriveApi(token), state).run()
            state.finished("上傳完成：$summary", null); state.save()
            Log.i("DriveSync", summary)
            Result.success()
        } catch (e: IOException) {
            if (e is DriveException && e.code == 401) DriveAuth.invalidate(ctx, token)
            Log.w("DriveSync", "upload", e)
            state.finished(null, "上傳中斷：${e.message}"); state.save()
            if (runAttemptCount < 5) Result.retry() else Result.failure()
        }
    }
}
