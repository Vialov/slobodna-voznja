package com.vyalov.slobodnavoznja

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime

class ScheduleRequestQueueTest {
    private val now = Instant.parse("2026-12-06T09:00:00Z")

    @Test
    fun coldStartQueuesTwelvePairsAndResumesOnlyPendingKeys() {
        val today = LocalDate.parse("2026-12-06")
        val direction = TravelDirection.ToBelgrade
        val screen = SrbijaVozSchedule.days(today, direction)
        val pending = SrbijaVozSchedule.initialDays(today).toMutableList()
        assertEquals(12, pending.size)
        assertEquals(listOf(today.plusDays(1), today.plusDays(6), today.plusDays(7)), pending.map { it.date }.distinct())

        val beforeRestart = ScheduleRequestQueue<RailDay>()
        beforeRestart.select(screen, now, immediate = true, forced = false)
        val saved = beforeRestart.start(now, now, pending) { false }
        assertEquals(screen.first(), saved)
        pending.remove(saved)

        val afterRestart = ScheduleRequestQueue<RailDay>()
        afterRestart.select(screen, now, immediate = true, forced = false)
        assertNull(afterRestart.start(now, now.plusSeconds(3), pending) { it == saved })
        assertEquals(screen.last(), afterRestart.start(now.plusSeconds(3), now.plusSeconds(3), pending) { it == saved })
        afterRestart.finish(limited = false)
        pending.remove(screen.last())
        assertEquals(pending.first(), afterRestart.start(now.plusSeconds(6), now.plusSeconds(6), pending) {
            it in screen
        })
    }

    @Test
    fun rollingPrefetchUsesTheNextMatchingDayInBothDirections() {
        val monday = LocalDate.parse("2026-12-07")
        val offsets = listOf(1L, 1L, 1L, 1L, 3L, 7L, 7L)
        val directions = TravelDirection.entries.reversed()
        offsets.forEachIndexed { day, offset ->
            val date = monday.plusDays(day.toLong())
            val comparable = date.plusDays(offset)
            assertEquals(comparable, SrbijaVozSchedule.nextComparableDate(date))
            assertEquals(directions.flatMap { SrbijaVozSchedule.days(comparable, it) },
                SrbijaVozSchedule.prefetchDays(date, directions.first()))
        }
    }

    @Test
    fun visibleScheduleComesFirstAndAnAdvanceSnapshotGetsRefreshedOnItsDay() {
        val date = now.transitDate()
        val yesterday = date.minusDays(1).atTransitTime(LocalTime.of(18, 0))
        val prior = OnlineScheduleEntry.afterAttempt(null, "full schedule", yesterday, fullDay = true)
        assertFalse(prior.isFresh(now, date))
        val current = OnlineScheduleEntry.afterAttempt(prior.value, "updated schedule", now, fullDay = true)
        val tomorrow = date.plusDays(1)
        assertTrue(current.isFresh(now, date))
        assertTrue(current.isFresh(now, tomorrow))

        val queue = ScheduleRequestQueue<String>()
        queue.select(listOf("visible"), now, immediate = false, forced = false)
        val prefetch = listOf("prefetch")
        assertNull(queue.start(now, now, prefetch) { false })
        assertEquals("visible", queue.start(now.plusSeconds(2), now, prefetch) { false })
        queue.finish(limited = false)
        assertEquals("prefetch", queue.start(now.plusSeconds(5), now, prefetch) { false })
    }

    @Test
    fun rapidlyChangingSelectionOnlyDispatchesTheFinalKeys() {
        val queue = ScheduleRequestQueue<String>()
        queue.select(listOf("current"), now, immediate = true, forced = false)
        assertEquals("current", queue.start(now, now, emptyList()) { false })
        queue.finish(limited = false)

        queue.select(listOf("direction"), now.plusSeconds(2), immediate = false, forced = false)
        queue.select(listOf("day-and-direction"), now.plusSeconds(3), immediate = false, forced = false)
        assertNull(queue.start(now.plusSeconds(29), now, emptyList()) { false })
        assertEquals("day-and-direction", queue.start(now.plusSeconds(30), now, emptyList()) { false })
        queue.finish(limited = false)
        queue.select(listOf("cached"), now.plusSeconds(31), immediate = false, forced = false)
        assertNull(queue.nextAt(now.plusSeconds(33), now, emptyList()) { true })
    }

    @Test
    fun debounceRestartsAfterEverySelectionAndTheServerPauseAppliesToAllKeys() {
        val queue = ScheduleRequestQueue<String>()
        queue.select(listOf("day"), now, immediate = false, forced = false)
        queue.select(listOf("day", "other-station"), now.plusSeconds(1), immediate = false, forced = false)
        assertNull(queue.start(now.plusSeconds(2), now, emptyList()) { false })
        assertEquals("day", queue.start(now.plusSeconds(3), now, emptyList()) { false })
        queue.finish(limited = true)
        val deadline = now.plusSeconds(3437)
        assertNull(queue.start(deadline.minusMillis(1), deadline, listOf("warmup")) { false })
        assertEquals("day", queue.start(deadline, deadline, listOf("warmup")) { false })
    }

    @Test
    fun emptyAnswerKeepsTheSavedSchedule() {
        val entry = OnlineScheduleEntry.afterAttempt(listOf("last saved train"), null, now)
        assertEquals(listOf("last saved train"), entry.value)
        assertFalse(entry.lastAttemptSucceeded)
        assertEquals(now.plusSeconds(1800), entry.refreshAfter)
    }
}
