package com.vyalov.slobodnavoznja

import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.time.Instant

internal const val BUS_URL =
    "https://gitlab.com/api/v4/projects/vekejsn%2Fgtfs-generators/packages/generic/" +
        "novi_sad-gtfs/latest/novi_sad_gtfs.zip"

internal data class HttpValidators(val etag: String? = null, val lastModified: String? = null)

internal data class BusScheduleSnapshot(
    val schedule: BusTimetable,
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

internal class GtfsRefresh(private val downloader: ScheduleDownloader) {
    fun fetch(existing: BusScheduleSnapshot?, now: Instant): BusScheduleSnapshot =
        when (val response = downloader.get(BUS_URL, existing?.validators ?: HttpValidators())) {
            SourceResponse.Unchanged -> existing ?: error("Izvor nije poslao red vožnje")
            is SourceResponse.Download -> try {
                if (existing != null && existing.sha256 == response.sha256) {
                    existing.copy(validators = response.validators)
                } else {
                    val today = now.transitDate()
                    val parsed = GtfsImporter.read(response.path)
                    require(parsed.validity.end >= today) { "GTFS red vožnje je istekao" }
                    val timetable = (existing?.schedule ?: BusTimetable(emptyList())).accepting(parsed)
                        .retainingFrom(today.minusDays(5))
                    BusScheduleSnapshot(timetable, response.sha256, response.validators, now)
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
