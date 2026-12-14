package com.vyalov.slobodnavoznja

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.time.Instant
import java.util.zip.ZipException

class GtfsRefreshTest {
    private val checkedAt = Instant.parse("2026-11-27T13:46:34Z")
    private val date = checkedAt.transitDate()
    private val accepted = BusSchedule(DateRange(date, date.plusDays(2)), emptyMap(), emptyList())
    private val validators = HttpValidators("\"current\"", "Thu, 26 Nov 2026 23:20:50 GMT")
    private val stored = BusScheduleSnapshot(BusTimetable(listOf(accepted)), "current", validators, checkedAt)

    @Test
    fun notModifiedKeepsExistingSnapshot() {
        val refresh = GtfsRefresh { address, headers ->
            assertEquals(BUS_URL, address)
            assertEquals(validators, headers)
            SourceResponse.Unchanged
        }

        assertSame(stored, refresh.fetch(stored, checkedAt.plusSeconds(60)))
    }

    @Test
    fun notModifiedWithoutSnapshotFails() {
        val refresh = GtfsRefresh { _, headers ->
            assertEquals(HttpValidators(), headers)
            SourceResponse.Unchanged
        }

        assertThrows(IllegalStateException::class.java) { refresh.fetch(null, checkedAt) }
    }

    @Test
    fun identicalBytesUpdateOnlyValidatorsWithoutImporting() {
        val newValidators = HttpValidators("\"new\"")
        val download = download("current", newValidators)
        val refresh = GtfsRefresh { _, _ -> download }

        val result = refresh.fetch(stored, checkedAt.plusSeconds(60))

        assertSame(stored.schedule, result.schedule)
        assertEquals(stored.sha256, result.sha256)
        assertEquals(checkedAt, result.updatedAt)
        assertEquals(newValidators, result.validators)
        assertFalse(download.path.exists())
    }

    @Test
    fun invalidZipFailsAndCleansTheTemporaryFile() {
        val corrupt = download("corrupt")
        val refresh = GtfsRefresh { _, _ -> corrupt }

        assertThrows(ZipException::class.java) { refresh.fetch(stored, checkedAt) }
        assertSame(accepted, stored.schedule.activeOn(date))
        assertFalse(corrupt.path.exists())
    }

    @Test
    fun anOlderEditionCannotReplaceTheCurrentTimetable() {
        val older = accepted.copy(validity = DateRange(date.minusDays(1), date.plusDays(3)))

        assertThrows(IllegalArgumentException::class.java) { stored.schedule.accepting(older) }
    }

    @Test
    fun aNewEditionWithShorterCoverageDoesNotFallBackToAnEarlierOverlappingEdition() {
        val overlapping = BusSchedule(DateRange(date.plusDays(1), date.plusDays(1)), emptyMap(), emptyList())
        val timetable = stored.schedule.accepting(overlapping)

        assertSame(accepted, timetable.activeOn(date))
        assertSame(overlapping, timetable.activeOn(date.plusDays(1)))
        assertNull(timetable.activeOn(date.plusDays(2)))
    }

    private fun download(hash: String, headers: HttpValidators = validators) =
        SourceResponse.Download(File.createTempFile("test-gtfs", ".zip"), hash, headers)
}
