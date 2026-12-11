package com.vyalov.slobodnavoznja

import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

internal data class HttpValidators(val etag: String? = null, val lastModified: String? = null) {
    val modifiedAt: Instant?
        get() = lastModified?.let {
            runCatching { ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant() }.getOrNull()
        }
}

internal data class ScheduleSnapshot<T>(
    val schedule: T,
    val sha256: String,
    val validators: HttpValidators,
    val updatedAt: Instant
)

internal sealed interface SourceResponse {
    data object Unchanged : SourceResponse

    data class Download(
        val path: File,
        val sha256: String,
        val validators: HttpValidators
    ) : SourceResponse
}

internal fun interface ScheduleDownloader {
    fun get(url: String, validators: HttpValidators): SourceResponse
}

internal class ScheduleRefresh<T>(
    private val url: String,
    private val downloader: ScheduleDownloader,
    private val importDownload: (SourceResponse.Download, T?, Instant) -> T,
    private val supportsCacheBust: Boolean = false
) {
    fun fetch(
        existing: ScheduleSnapshot<T>?,
        now: Instant,
        retryWithoutCache: Boolean
    ): ScheduleSnapshot<T> {
        val headers = existing?.validators ?: HttpValidators()
        val primary = runCatching { read(url, headers, existing, now) }
        val primarySha = primary.getOrNull()?.sha256
        if (!supportsCacheBust || !retryWithoutCache || (primarySha != null && primarySha != existing?.sha256)) {
            return primary.getOrThrow()
        }

        val retry = runCatching { read("$url?time=${now.epochSecond}", HttpValidators(), existing, now) }
        val candidate = retry.getOrElse { return primary.getOrThrow() }
        return if (candidate.sha256 == existing?.sha256) primary.getOrDefault(candidate) else candidate
    }

    private fun read(
        request: String,
        validators: HttpValidators,
        existing: ScheduleSnapshot<T>?,
        now: Instant
    ): ScheduleSnapshot<T> = when (val response = downloader.get(request, validators)) {
        SourceResponse.Unchanged -> existing ?: error("Izvor nije poslao red vožnje")
        is SourceResponse.Download -> try {
            if (existing != null && existing.sha256 == response.sha256) {
                existing.copy(validators = response.validators)
            } else {
                val schedule = importDownload(response, existing?.schedule, now)
                ScheduleSnapshot(schedule, response.sha256, response.validators, now)
            }
        } finally {
            response.path.delete()
        }
    }
}

internal class HttpScheduleDownloader(
    private val cacheDir: File,
    private val sizeLimit: Long
) : ScheduleDownloader {
    override fun get(url: String, validators: HttpValidators): SourceResponse {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 12_000
            connection.readTimeout = 18_000
            connection.useCaches = false
            connection.setRequestProperty("Cache-Control", "no-cache")
            connection.setRequestProperty("User-Agent", "Slobodna voznja (Android)")
            validators.etag?.let { connection.setRequestProperty("If-None-Match", it) }
            validators.lastModified?.let { connection.setRequestProperty("If-Modified-Since", it) }
            when (val status = connection.responseCode) {
                HttpURLConnection.HTTP_NOT_MODIFIED -> return SourceResponse.Unchanged
                HttpURLConnection.HTTP_OK -> Unit
                else -> error("HTTP $status")
            }
            require(connection.contentLengthLong <= sizeLimit) { "Datoteka reda vožnje je prevelika" }
            val digest = MessageDigest.getInstance("SHA-256")
            val file = File.createTempFile("schedule-", ".download", cacheDir)
            try {
                connection.inputStream.buffered().use { input ->
                    file.outputStream().buffered().use { output ->
                        val buffer = ByteArray(32 * 1024)
                        var total = 0L
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            require(total <= sizeLimit) { "Datoteka reda vožnje je prevelika" }
                            digest.update(buffer, 0, count)
                            output.write(buffer, 0, count)
                        }
                        require(total != 0L) { "Datoteka reda vožnje je prazna" }
                    }
                }
                return SourceResponse.Download(file, digest.digest().hex(),
                    HttpValidators(connection.getHeaderField("ETag"), connection.getHeaderField("Last-Modified")))
            } catch (error: Exception) {
                file.delete()
                throw error
            }
        } finally {
            connection.disconnect()
        }
    }
}

internal fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
