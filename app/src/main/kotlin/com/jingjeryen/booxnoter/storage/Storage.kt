package com.jingjeryen.booxnoter.storage

import android.os.Environment
import java.io.File

/**
 * On-disk layout (SPEC §5):
 * ```
 * Documents/BooxNoter/
 *   library.sqlite
 *   notebooks/<uuid>.bnote
 *   recordings/  exports/  logs/
 * ```
 */
object Storage {
    fun hasAccess(): Boolean = Environment.isExternalStorageManager()

    fun root(): File = File(
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "BooxNoter",
    ).apply { mkdirs() }

    fun notebooksDir() = File(root(), "notebooks").apply { mkdirs() }
    fun logsDir() = File(root(), "logs").apply { mkdirs() }
    fun libraryFile() = File(root(), "library.sqlite")
    fun notebookFile(id: String) = File(notebooksDir(), "$id.bnote")
}
