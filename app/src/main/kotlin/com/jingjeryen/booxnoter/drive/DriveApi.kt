package com.jingjeryen.booxnoter.drive

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** A Drive REST error: [code] is the HTTP status (401: token expired, 404: the file or folder is gone). */
class DriveException(val code: Int, message: String) : IOException("Drive $code: $message")

/** The Drive operations the upload uses (a fake one in tests). */
interface DriveRemote {
    /** Id of the child folder (or file) [name] of [parentId] ("root": My Drive), or null. */
    fun find(parentId: String, name: String, folder: Boolean): String?
    fun createFolder(parentId: String, name: String): String
    /** Uploads [file] as [name] in [parentId], replacing [existingId]'s content when given; returns the id. */
    fun upload(parentId: String, name: String, file: File, mime: String, existingId: String?): String
    /** Deletes the old revisions of [fileId] but the newest [DriveApi.KEEP_OLD_VERSIONS], so replacing a file doesn't pile them up. */
    fun pruneRevisions(fileId: String) {}
}

/**
 * The few Drive v3 calls the upload needs, over plain HTTPS (no Google client library: a few
 * hundred KB less APK). Blocking; call from a worker thread. With the `drive.file` scope it sees
 * only files this app created.
 */
class DriveApi(private val token: String) : DriveRemote {

    override fun find(parentId: String, name: String, folder: Boolean): String? {
        val q = buildString {
            append("'").append(parentId).append("' in parents and name = '").append(escape(name)).append("' and trashed = false")
            append(if (folder) " and mimeType = '$FOLDER'" else " and mimeType != '$FOLDER'")
        }
        val url = "$API/files?q=${enc(q)}&fields=${enc("files(id)")}&pageSize=10&spaces=drive"
        val files = JSONObject(request("GET", url)).optJSONArray("files") ?: return null
        return if (files.length() > 0) files.getJSONObject(0).getString("id") else null
    }

    override fun createFolder(parentId: String, name: String): String {
        val meta = JSONObject().put("name", name).put("mimeType", FOLDER).put("parents", JSONArray().put(parentId))
        return JSONObject(request("POST", "$API/files?fields=id", meta.toString(), "application/json; charset=UTF-8")).getString("id")
    }

    /** Resumable upload in chunks, so a large audio file survives a dropped connection mid-way. */
    override fun upload(parentId: String, name: String, file: File, mime: String, existingId: String?): String {
        val meta = JSONObject().put("name", name)
        val start = if (existingId == null) {
            meta.put("parents", JSONArray().put(parentId))
            "$UPLOAD/files?uploadType=resumable&fields=id"
        } else "$UPLOAD/files/$existingId?uploadType=resumable&fields=id"
        val session = open(if (existingId == null) "POST" else "PATCH", start).run {
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            setRequestProperty("X-Upload-Content-Type", mime)
            setRequestProperty("X-Upload-Content-Length", file.length().toString())
            send(this, meta.toString().toByteArray())
            responseCode
            val location = getHeaderField("Location")
            check(this)
            location ?: throw IOException("no upload session")
        }
        val total = file.length()
        if (total == 0L) {
            val c = open("PUT", session); c.setRequestProperty("Content-Range", "bytes */0"); send(c, ByteArray(0))
            return JSONObject(check(c)).getString("id")
        }
        RandomAccessFile(file, "r").use { raf ->
            var offset = 0L
            val buf = ByteArray(CHUNK)
            while (true) {
                raf.seek(offset)
                val n = raf.read(buf, 0, minOf(CHUNK.toLong(), total - offset).toInt())
                val c = open("PUT", session)
                c.setRequestProperty("Content-Range", "bytes $offset-${offset + n - 1}/$total")
                send(c, buf, n)
                val code = c.responseCode
                if (code == 308) {
                    // Resume Incomplete: carry on after the last byte the server has.
                    val range = c.getHeaderField("Range")
                    offset = range?.substringAfter('-')?.toLongOrNull()?.plus(1) ?: 0L
                    c.disconnect()
                    continue
                }
                return JSONObject(check(c)).getString("id")
            }
        }
    }

    /**
     * Drive keeps a replaced file's old content as revisions (up to 30 days or 100 of them). The
     * notebook on the device is the source and Drive the copy, so only the current content and one
     * older version are kept. The current content is the file's headRevisionId, asked for rather
     * than assumed from the list's order, and never deleted.
     */
    override fun pruneRevisions(fileId: String) {
        val head = JSONObject(request("GET", "$API/files/$fileId?fields=headRevisionId")).optString("headRevisionId")
        if (head.isEmpty()) return
        val url = "$API/files/$fileId/revisions?fields=${enc("revisions(id,modifiedTime)")}&pageSize=200"
        val list = JSONObject(request("GET", url)).optJSONArray("revisions") ?: return
        val revisions = (0 until list.length()).map { list.getJSONObject(it).let { r -> r.getString("id") to r.optString("modifiedTime") } }
        for (id in revisionsToDelete(head, revisions)) request("DELETE", "$API/files/$fileId/revisions/$id")
    }

    // ---- HTTP ----

    private fun open(method: String, url: String): HttpURLConnection = (URL(url).openConnection() as HttpURLConnection).apply {
        if (method == "PATCH") { requestMethod = "POST"; setRequestProperty("X-HTTP-Method-Override", "PATCH") } else requestMethod = method
        setRequestProperty("Authorization", "Bearer $token")
        connectTimeout = 30_000; readTimeout = 120_000
        useCaches = false
    }

    private fun send(c: HttpURLConnection, body: ByteArray, length: Int = body.size) {
        c.doOutput = true
        c.setFixedLengthStreamingMode(length)
        c.outputStream.use { it.write(body, 0, length) }
    }

    private fun request(method: String, url: String, body: String? = null, type: String? = null): String {
        val c = open(method, url)
        if (body != null) { type?.let { c.setRequestProperty("Content-Type", it) }; send(c, body.toByteArray()) }
        return check(c)
    }

    /** The response body of a 2xx reply; otherwise a [DriveException]. */
    private fun check(c: HttpURLConnection): String {
        val code = c.responseCode
        val stream = if (code in 200..299) c.inputStream else c.errorStream
        val text = stream?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
        c.disconnect()
        if (code !in 200..299) throw DriveException(code, text.take(300))
        return text
    }

    companion object {
        const val FOLDER = "application/vnd.google-apps.folder"
        private const val API = "https://www.googleapis.com/drive/v3"
        private const val UPLOAD = "https://www.googleapis.com/upload/drive/v3"
        /** Resumable chunks must be multiples of 256 KiB. */
        private const val CHUNK = 8 * 1024 * 1024

        /** Older versions kept besides the current one: one, to undo a bad upload (cleared page, ...). */
        const val KEEP_OLD_VERSIONS = 1

        /**
         * Which of [revisions] (id to RFC 3339 modifiedTime, any order) to delete: all but [head]
         * and the [KEEP_OLD_VERSIONS] newest others.
         */
        fun revisionsToDelete(head: String, revisions: List<Pair<String, String>>): List<String> =
            revisions.filter { it.first != head }.sortedByDescending { it.second }.drop(KEEP_OLD_VERSIONS).map { it.first }

        private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
        internal fun escape(name: String) = name.replace("\\", "\\\\").replace("'", "\\'")

        fun mimeOf(name: String) = when (name.substringAfterLast('.', "").lowercase()) {
            "pdf" -> "application/pdf"
            "json" -> "application/json"
            "txt" -> "text/plain"
            "ogg" -> "audio/ogg"
            "m4a" -> "audio/mp4"
            "sqlite", "bnote" -> "application/x-sqlite3"
            else -> "application/octet-stream"
        }
    }
}
