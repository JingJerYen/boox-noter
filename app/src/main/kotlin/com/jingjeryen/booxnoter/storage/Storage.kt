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
    /** Tests set this: Robolectric cannot grant all-files access. */
    @Volatile var accessOverride: Boolean? = null

    fun hasAccess(): Boolean = accessOverride ?: Environment.isExternalStorageManager()

    fun root(): File = File(
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "BooxNoter",
    ).apply { mkdirs() }

    fun notebooksDir() = File(root(), "notebooks").apply { mkdirs() }
    fun logsDir() = File(root(), "logs").apply { mkdirs() }
    fun recordingsDir() = File(root(), "recordings").apply { mkdirs() }
    fun exportsDir() = File(root(), "exports").apply { mkdirs() }

    /** A notebook title as a file name: characters Windows, Android or Drive reject become "_". */
    fun safeFileName(title: String): String =
        title.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().trimEnd('.').ifEmpty { "notebook" }.take(80)
    fun libraryFile() = File(root(), "library.sqlite")
    fun notebookFile(id: String) = File(notebooksDir(), "$id.bnote")
}
