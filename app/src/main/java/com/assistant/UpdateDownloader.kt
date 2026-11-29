package com.assistant

import android.os.Handler
import android.os.Looper
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL

/**
 * Ranged APK downloader (Phase 2 update fix).
 *
 * WHY NOT DownloadManager: its public API has no pause and no resume
 * (control is enqueue / remove / query only). A failed DownloadManager
 * download restarts from byte 0 — that is the redownload-twice pain
 * Ed reported: every failure discarded the bytes already fetched.
 * This downloader keeps the partial file and resumes with
 * `Range: bytes=<done>-`, so a failure or a pause never loses progress.
 *
 * Behaviour:
 * - start(): one worker thread; appends to [destFile] from its current
 *   length. Redirects are followed manually (max 5 hops) so the Range
 *   header is re-applied on every hop — the GitHub asset URL redirects
 *   to a CDN, and an auto-followed redirect does not guarantee the
 *   header survives.
 * - A 206 response appends; a 200 response to a Range request means
 *   the server ignored Range, so the partial file is deleted and the
 *   download restarts from 0 (that is the only restart-from-0 path).
 * - pause(): stops the read loop; the partial file stays. resume()
 *   (same as start()) re-opens with Range from the file's length.
 * - A failure (network error, timeout, unexpected status) keeps the
 *   partial file and reports it as paused-at-N% — the next resume
 *   continues from there, never from 0.
 * - cancel(): stops the loop and deletes the partial file (used by
 *   SKIP — a skipped update leaves no 25 MB partial behind).
 *
 * All callbacks run on the main thread. Timeouts are 15 s — Ed's data
 * is slow, but a stall must not hang the thread forever. The download
 * runs on its own thread, never the main thread.
 */
class UpdateDownloader(
    private val url: String,
    private val destFile: File,
    private val listener: Listener
) {

    interface Listener {
        fun onProgress(downloadedBytes: Long, totalBytes: Long)
        fun onPaused(downloadedBytes: Long, totalBytes: Long)
        fun onComplete()
        fun onError(message: String)
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var paused = false

    @Volatile
    private var cancelled = false

    @Volatile
    private var workerRunning = false

    private var downloadedBytes: Long = 0L
    private var totalBytes: Long = -1L

    /** Starts (or resumes) the download. No-op when already running. */
    @Synchronized
    fun start() {
        if (workerRunning) return
        paused = false
        cancelled = false
        workerRunning = true
        Thread(::runDownload, "UpdateDownloader").start()
    }

    /** Pauses the download. The partial file is kept for resume. */
    fun pause() {
        paused = true
    }

    /** Resumes a paused download from the partial file's length. */
    fun resume() {
        start()
    }

    /** Stops the download and deletes the partial file. */
    fun cancel() {
        cancelled = true
        paused = true
        runCatching { destFile.delete() }
    }

    fun isRunning(): Boolean = workerRunning

    private fun runDownload() {
        try {
            download()
        } finally {
            workerRunning = false
        }
    }

    private fun download() {
        downloadedBytes = if (destFile.exists()) destFile.length() else 0L
        totalBytes = -1L
        var conn: HttpURLConnection? = null
        try {
            conn = openConnectionWithRedirects(url, downloadedBytes)
            val code = conn.responseCode
            when (code) {
                HttpURLConnection.HTTP_PARTIAL -> {
                    // 206: server honoured Range — append from done.
                    totalBytes = parseTotalFromContentRange(
                        conn.getHeaderField("Content-Range")
                    )
                    writeBody(conn, append = true)
                }
                HttpURLConnection.HTTP_OK -> {
                    // 200: server ignored Range (or a fresh download).
                    // A partial file cannot be trusted against a
                    // full-body response — delete it, restart from 0.
                    if (downloadedBytes > 0) {
                        destFile.delete()
                        downloadedBytes = 0L
                    }
                    totalBytes = conn.getHeaderFieldLong("Content-Length", -1L)
                    writeBody(conn, append = false)
                }
                else -> {
                    postError("Download failed (HTTP $code).")
                    return
                }
            }
            if (cancelled) return
            if (paused) {
                postPaused()
                return
            }
            if (totalBytes > 0 && downloadedBytes < totalBytes) {
                // Stream ended short of the advertised total — keep the
                // partial; the next resume continues from here.
                postPaused()
                return
            }
            mainHandler.post { listener.onComplete() }
        } catch (e: Exception) {
            if (cancelled) return
            // Any failure keeps the partial file — reported as paused,
            // so the next resume continues from the bytes already here.
            postPaused()
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /**
     * Opens the URL with manual redirect following (max 5 hops) so the
     * Range header is re-applied on every hop. Returns the connection
     * for the final URL, already connected.
     */
    private fun openConnectionWithRedirects(
        startUrl: String,
        fromByte: Long
    ): HttpURLConnection {
        var current = startUrl
        var hops = 0
        while (true) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("User-Agent", "Splendor-Assist-Updater")
                if (fromByte > 0) {
                    setRequestProperty("Range", "bytes=$fromByte-")
                }
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank() || ++hops > MAX_REDIRECTS) {
                    throw java.io.IOException("Too many redirects")
                }
                current = URL(URL(current), location).toString()
                continue
            }
            return conn
        }
    }

    /** Reads the body into the file; checks the pause flag each chunk. */
    private fun writeBody(conn: HttpURLConnection, append: Boolean) {
        RandomAccessFile(destFile, "rw").use { out ->
            if (append) out.seek(downloadedBytes) else out.setLength(0)
            conn.inputStream.use { input ->
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    if (paused || cancelled) return
                    val read = input.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    downloadedBytes += read
                    val done = downloadedBytes
                    val total = totalBytes
                    mainHandler.post { listener.onProgress(done, total) }
                }
            }
        }
    }

    /** Parses "bytes a-b/total" — the total, or -1 when unparsable. */
    private fun parseTotalFromContentRange(header: String?): Long {
        if (header.isNullOrBlank()) return -1L
        val slash = header.lastIndexOf('/')
        if (slash < 0) return -1L
        return header.substring(slash + 1).toLongOrNull() ?: -1L
    }

    private fun postPaused() {
        val done = downloadedBytes
        val total = totalBytes
        mainHandler.post { listener.onPaused(done, total) }
    }

    private fun postError(message: String) {
        mainHandler.post { listener.onError(message) }
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 15000
        private const val READ_TIMEOUT_MS = 15000
        private const val MAX_REDIRECTS = 5
        private const val BUFFER_SIZE = 8192
    }
}
