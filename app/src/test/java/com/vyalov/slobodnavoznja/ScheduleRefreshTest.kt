package com.vyalov.slobodnavoznja

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.LocalDate

class ScheduleRefreshTest {
    private val url = "https://example.invalid/rail.pdf"
    private val checkedAt = Instant.parse("2026-11-27T13:46:34Z")
    private val accepted = edition("2026-10-19", "2026-12-12", "2026-10-22T08:13:14Z", "current")
    private val validators = HttpValidators("\"current\"", "Thu, 22 Oct 2026 08:13:14 GMT")
    private val stored = ScheduleSnapshot(RailSchedule(listOf(accepted)), accepted.sha256, validators, checkedAt)

    @Test
    fun notModifiedKeepsExistingSnapshotAndDoesNotReparse() {
        val refresh = ScheduleRefresh<RailSchedule>(url, { address, headers ->
            assertEquals(url, address)
            assertEquals(validators, headers)
            SourceResponse.Unchanged
        }, importDownload = { _, _, _ -> error("304 must not trigger an import") })

        assertSame(stored, refresh.fetch(stored, checkedAt, false))
    }

    @Test
    fun identicalBytesDoNotTriggerAnImport() {
        val download = download("current")
        val refresh = ScheduleRefresh<RailSchedule>(url, { _, _ -> download },
            importDownload = { _, _, _ -> error("Identical SHA must not trigger an import") })
        val result = refresh.fetch(stored, checkedAt.plusSeconds(60), false)

        assertSame(stored.schedule, result.schedule)
        assertEquals(checkedAt, result.updatedAt)
        assertFalse(download.path.exists())
    }

    @Test
    fun failedImportKeepsWorkingSnapshotAndCleansTemporaryFile() {
        val corrupt = download("corrupt")
        val refresh = ScheduleRefresh<RailSchedule>(url, { _, _ -> corrupt },
            importDownload = { _, _, _ -> throw IllegalArgumentException("Damaged PDF") })

        assertThrows(IllegalArgumentException::class.java) { refresh.fetch(stored, checkedAt, false) }
        assertEquals(accepted, stored.schedule.activeOn(LocalDate.parse("2026-11-27")))
        assertFalse(corrupt.path.exists())
    }

    @Test
    fun forcedCheckRetriesUnconditionallyAfter304AndStagesNextEdition() {
        val staged = edition("2026-12-13", "2027-12-11", "2026-11-28T10:00:00Z", "next")
        val addresses = mutableListOf<String>()
        val next = download("next")
        val refresh = ScheduleRefresh<RailSchedule>(url, { address, headers ->
            addresses += address
            if (address == url) {
                assertEquals(validators, headers)
                SourceResponse.Unchanged
            } else {
                assertEquals(HttpValidators(), headers)
                next
            }
        }, importDownload = { _, previous, _ -> previous!!.accepting(staged) }, supportsCacheBust = true)
        val result = refresh.fetch(stored, checkedAt, true)

        assertEquals(listOf(url, "$url?time=${checkedAt.epochSecond}"), addresses)
        assertEquals(accepted, result.schedule.activeOn(LocalDate.parse("2026-12-12")))
        assertEquals(staged, result.schedule.activeOn(LocalDate.parse("2026-12-13")))
        assertNull(result.schedule.activeOn(LocalDate.parse("2027-12-12")))
        assertFalse(next.path.exists())
    }

    @Test
    fun outdatedPdfCannotReplaceEvenIfPreviouslyFetched() {
        val older = edition("2026-10-12", "2026-12-12", "2026-11-23T13:00:00Z", "old")
        val earlierCorrection = accepted.copy(revisionAt = Instant.parse("2026-10-21T10:00:00Z"), sha256 = "old2")
        val unprovenCorrection = accepted.copy(revisionAt = null, sha256 = "unknown")
        for (candidate in listOf(older, earlierCorrection, unprovenCorrection)) {
            assertThrows(IllegalArgumentException::class.java) { stored.schedule.accepting(candidate) }
        }
        val correction = accepted.copy(revisionAt = Instant.parse("2026-10-27T10:00:00Z"), sha256 = "corrected")
        assertEquals(correction, stored.schedule.accepting(correction).newest)
    }

    @Test
    fun releaseWithShorterCoverageDoesNotFallBackToEarlierOverlappingEdition() {
        val correction = edition("2026-11-20", "2026-12-01", "2026-11-19T13:00:00Z", "next")
        val next = stored.schedule.accepting(correction)
        assertEquals(accepted, next.activeOn(LocalDate.parse("2026-11-19")))
        assertEquals(correction, next.activeOn(LocalDate.parse("2026-11-20")))
        assertNull(next.activeOn(LocalDate.parse("2026-12-02")))
        assertTrue(validators.modifiedAt == accepted.revisionAt)
    }

    private fun edition(start: String, end: String, revision: String, hash: String) = RailEdition(
        DateRange(LocalDate.parse(start), LocalDate.parse(end)), Instant.parse(revision), hash, emptyList()
    )

    private fun download(hash: String) = SourceResponse.Download(File.createTempFile("test-schedule", ".pdf"),
        hash, validators)
}
