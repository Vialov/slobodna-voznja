package com.vyalov.slobodnavoznja

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime

class OnlineTrainFeedTest {
    private val sunday = LocalDate.parse("2026-12-06")
    private val nextSunday = sunday.plusWeeks(1)
    private val outbound = TravelDirection.FromBelgrade

    @Test
    fun partialDayGainsMorningTrainsWithoutDuplicatesOrUnconfirmedFutureTrains() {
        val current = RailDay(sunday, outbound, Station.Petrovaradin)
        val source = current.copy(date = nextSunday)
        val exact = listOf(leg("same", sunday, "15:20", "16:10"), leg("late", sunday, "19:00", "19:50"))
        val partial = mapOf(current to entry(exact))
        val now = at(sunday, "14:00")
        assertEquals(listOf("same", "late"), numbers(SrbijaVozSchedule.trainsForFeed(partial, sunday, outbound, now)))

        val template = listOf(leg("first", nextSunday, "04:24", "05:21"),
            leg("same", nextSunday, "08:00", "08:50"), leg("still-running", nextSunday, "13:40", "14:20"),
            leg("future", nextSunday, "16:00", "16:50"))
        val withTemplate = partial + (source to entry(template, fullDay = true))
        val trains = SrbijaVozSchedule.trainsForFeed(withTemplate, sunday, outbound, now)
        assertEquals(listOf("first", "still-running", "same", "late"), numbers(trains))
        assertEquals(at(sunday, "04:24"), trains.first().feedTime)
        assertEquals(at(sunday, "15:20"), trains[trains.feedPositionAt(now)].feedTime)
        assertTrue(trains.first().hasPassed(now, 0))
        assertEquals(numbers(SrbijaVozSchedule.trains(withTemplate, nextSunday, outbound)),
            numbers(SrbijaVozSchedule.trainsForFeed(withTemplate, nextSunday, outbound, now)))
    }

    @Test
    fun departedBelgradeTrainsRemainVisibleBeforeReachingNoviSad() {
        val date = LocalDate.parse("2026-12-09")
        val tomorrow = date.plusDays(1)
        val petrovaradin = RailDay(date, outbound, Station.Petrovaradin)
        val tps = petrovaradin.copy(station = Station.Tps)
        val entries = mapOf(
            petrovaradin to entry(listOf(leg("12554", date, "19:54", "20:32"))),
            petrovaradin.copy(date = tomorrow) to entry(listOf(
                leg("12552", tomorrow, "17:54", "18:32"), leg("12756", tomorrow, "18:30", "19:20"),
                leg("32414", tomorrow, "19:24", "20:21"), leg("12554", tomorrow, "19:54", "20:32")
            ), fullDay = true),
            tps.copy(date = tomorrow) to entry(listOf(
                leg("12756", tomorrow, "18:30", "19:30"), leg("12654", tomorrow, "18:57", "19:48"),
                leg("32414", tomorrow, "19:24", "20:31")
            ), fullDay = true)
        )
        val now = at(date, "19:28")
        val trains = SrbijaVozSchedule.trainsForFeed(entries, date, outbound, now)
        assertEquals(listOf("12552", "12756", "12654", "32414", "12554"), numbers(trains))
        assertEquals(setOf(Station.Petrovaradin, Station.Tps), trains.single { it.trip.number == "32414" }.stationTimes.keys)
        assertEquals("12554", trains[trains.feedPositionAt(now, includeInProgress = true)].trip.number)

        val today = entry(listOf(leg("32414", date, "19:24", "20:21"), leg("12554", date, "19:54", "20:32")))
        val withConfirmedDeparture = SrbijaVozSchedule.trainsForFeed(entries + (petrovaradin to today), date, outbound, now)
        assertEquals(numbers(trains), numbers(withConfirmedDeparture))
        assertEquals("32414", withConfirmedDeparture[withConfirmedDeparture.feedPositionAt(now,
            includeInProgress = true)].trip.number)
    }

    @Test
    fun borrowingRespectsFullCoverageOfEachStationAndIgnoresIncompleteTemplates() {
        val petrovaradin = RailDay(sunday, outbound, Station.Petrovaradin)
        val tps = RailDay(sunday, outbound, Station.Tps)
        val sourceP = petrovaradin.copy(date = nextSunday)
        val sourceT = tps.copy(date = nextSunday)
        val entries = mapOf(petrovaradin to entry(listOf(leg("exact", sunday, "10:00", "10:50")), fullDay = true),
            sourceP to entry(listOf(leg("borrowed", nextSunday, "05:00", "05:50")), fullDay = true),
            sourceT to entry(listOf(leg("borrowed", nextSunday, "05:00", "06:00")), fullDay = true))
        val now = at(sunday, "14:00")
        val trains = SrbijaVozSchedule.trainsForFeed(entries, sunday, outbound, now)
        assertEquals(listOf("borrowed", "exact"), numbers(trains))
        assertEquals(mapOf(Station.Tps to at(sunday, "06:00")), trains.first().stationTimes)
        val incomplete = entries + (sourceT to entries.getValue(sourceT).copy(fullDay = false))
        assertEquals(listOf("exact"), numbers(SrbijaVozSchedule.trainsForFeed(incomplete, sunday, outbound, now)))
    }

    @Test
    fun anInboundLateTrainKeepsItsNextDayArrivalAfterProjection() {
        val source = RailDay(nextSunday, TravelDirection.ToBelgrade, Station.Petrovaradin)
        val night = TrainLeg("night", "Re", at(nextSunday, "23:50"), at(nextSunday.plusDays(1), "00:49"))
        val entries = mapOf(source to entry(listOf(night), fullDay = true))
        val now = at(sunday, "23:55")
        val train = SrbijaVozSchedule.trainsForFeed(entries, sunday, source.direction, now).single()
        assertEquals(at(sunday, "23:50"), train.feedTime)
        assertEquals(at(sunday.plusDays(1), "00:49"), train.belgradeTime)
        assertTrue(train.hasPassed(now, 0))
    }

    private fun entry(legs: List<TrainLeg>, fullDay: Boolean = false) =
        OnlineScheduleEntry(legs, Instant.MAX, true, fullDay)

    private fun numbers(trains: List<ScheduledTrain>) = trains.map { it.trip.number }

    private fun leg(number: String, date: LocalDate, departure: String, arrival: String) =
        TrainLeg(number, "Re", at(date, departure), at(date, arrival))

    private fun at(date: LocalDate, clock: String) = date.atTransitTime(LocalTime.parse(clock))
}
