package com.vyalov.slobodnavoznja

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime

class DailyTrainFeedTest {
    private val friday = LocalDate.parse("2026-11-27")
    private val saturday = friday.plusDays(1)
    private val outbound = TravelDirection.FromBelgrade
    private val inbound = TravelDirection.ToBelgrade

    @Test
    fun wholeDayIncludesTrainsBeforeAndAfterTheSelectionInOrder() {
        val departures = listOf(18, 6, 15, 8, 12, 9, 21).map { hour ->
            trip(outbound, "$hour", hour * 60, Station.Petrovaradin to (hour * 60 + 40))
        }
        val saturdayOnly = trip(outbound, "weekend", 13 * 60, Station.Tps to 13 * 60 + 45)
            .copy(rule = TrainRule(onlyDays = setOf(DayOfWeek.SATURDAY)))
        val timetable = service(departures + saturdayOnly, saturday)
        val trains = timetable.trainsOnDay(outbound, friday)

        assertEquals(listOf("6", "8", "9", "12", "15", "18", "21"), trains.map { it.trip.number })
        assertEquals("15", trains[trains.feedPositionAt(at("14:00"))].trip.number)
        assertEquals("21", trains[trains.feedPositionAt(at("22:00"))].trip.number)
        assertTrue(timetable.trainsOnDay(outbound, saturday).any { it.trip.number == "weekend" })
    }

    @Test
    fun nightTrainsUseTheCalendarDateOfTheDepartureForEachDirection() {
        val leavingBelgrade = trip(outbound, "night", 23 * 60 + 24, Station.Petrovaradin to 24 * 60 + 23)
        val afterMidnight = trip(outbound, "after", 24 * 60 + 4, Station.Tps to 24 * 60 + 50)
        val leavingNoviSad = trip(inbound, "return", 24 * 60 + 45,
            Station.Tps to 23 * 60 + 55, Station.Petrovaradin to 24 * 60 + 3)
        val timetable = service(listOf(leavingBelgrade, afterMidnight, leavingNoviSad))

        val night = timetable.trainsOnDay(outbound, friday).single()
        assertEquals("night", night.trip.number)
        assertEquals(at("00:23", saturday), night.stationTimes.getValue(Station.Petrovaradin))
        assertEquals("after", timetable.trainsOnDay(outbound, saturday).single().trip.number)
        assertEquals(setOf(Station.Tps), timetable.trainsOnDay(inbound, friday).single().stationTimes.keys)
        val carryOver = timetable.trainsOnDay(inbound, saturday).single()
        assertEquals(friday, carryOver.serviceDate)
        assertEquals(mapOf(Station.Petrovaradin to at("00:03", saturday)), carryOver.stationTimes)
    }

    @Test
    fun journeyDurationUsesEachStationsScheduledTimeInBothDirections() {
        val leavingBelgrade = trip(outbound, "night", 23 * 60 + 24,
            Station.Petrovaradin to 24 * 60 + 23, Station.Tps to 24 * 60 + 31)
        val leavingNoviSad = trip(inbound, "return", 24 * 60 + 10,
            Station.Tps to 23 * 60 + 10, Station.Petrovaradin to 23 * 60 + 20)
        val timetable = service(listOf(leavingBelgrade, leavingNoviSad))

        val night = timetable.trainsOnDay(outbound, friday).single()
        assertEquals(59L, night.journeyMinutesAt(Station.Petrovaradin))
        assertEquals(67L, night.journeyMinutesAt(Station.Tps))
        val returning = timetable.trainsOnDay(inbound, friday).single()
        assertEquals(60L, returning.journeyMinutesAt(Station.Tps))
        assertEquals(50L, returning.journeyMinutesAt(Station.Petrovaradin))
    }

    @Test
    fun nowCanStartAtATrainThatHasYetToDepartFromItsLaterStation() {
        val early = trip(inbound, "early", 12 * 60, Station.Tps to 11 * 60 + 10)
        val stillBoardable = trip(inbound, "boardable", 13 * 60,
            Station.Tps to 12 * 60, Station.Petrovaradin to 12 * 60 + 10)
        val later = trip(inbound, "later", 13 * 60 + 20, Station.Tps to 12 * 60 + 30)
        val trains = service(listOf(early, stillBoardable, later)).trainsOnDay(inbound, friday)

        assertEquals("boardable", trains[trains.feedPositionAt(at("12:05"), includeInProgress = true)].trip.number)
        assertEquals("later", trains[trains.feedPositionAt(at("12:05"))].trip.number)
    }

    @Test
    fun inboundSelectionTimeDoesNotHideDepartedBuses() {
        val earlierTrain = trip(inbound, "earlier", 19 * 60, Station.Petrovaradin to 18 * 60 + 5)
        val laterTrain = trip(inbound, "later", 20 * 60, Station.Petrovaradin to 19 * 60)
        val trains = service(listOf(earlierTrain, laterTrain)).trainsOnDay(inbound, friday)
        val filterTime = at("18:30")
        val catchable = bus("catchable", "17:20", true)
        val alreadyGone = bus("already gone", "16:55", true)
        val upcoming = ConnectionCalculator.forTrain(trains.first(), listOf(alreadyGone, catchable),
            at("23:00", friday.minusDays(1)), at("17:15")).getValue(Station.Petrovaradin)

        assertEquals("later", trains[trains.feedPositionAt(filterTime)].trip.number)
        assertFalse(upcoming.scheduledOnly)
        assertEquals(catchable, upcoming.primary.single().bus)
        assertEquals(5L, upcoming.primary.single().minutes)
        assertFalse(upcoming.primary.single().departedFromOrigin)
        assertEquals(alreadyGone, upcoming.extra.single().bus)
        assertTrue(upcoming.extra.single().departedFromOrigin)
    }

    @Test
    fun pastTrainShowsBothStandardAndShortScheduledTransfersAcrossMidnight() {
        val train = service(listOf(trip(inbound, "return", 24 * 60 + 45, Station.Petrovaradin to 24 * 60 + 3)))
            .trainsOnDay(inbound, saturday).single()
        val eveningBus = bus("previous evening", "22:45", true)
        val eligible = bus("eligible", "23:18", true)
        val short = bus("short transfer", "23:19", true)
        val tooLate = bus("too late", "23:23", true)
        val history = ConnectionCalculator.forTrain(train, listOf(eveningBus, eligible, short, tooLate),
            at("00:00"), at("01:00", saturday))
            .getValue(Station.Petrovaradin)

        assertTrue(history.scheduledOnly)
        assertEquals(eligible, history.primary.single().bus)
        assertEquals(5L, history.primary.single().minutes)
        assertEquals(listOf(eveningBus, short), history.extra.map { it.bus })
        assertFalse(history.extra.last().available)
        assertTrue((history.primary + history.extra).none { it.departedFromOrigin })
    }

    @Test
    fun outboundUsesManualDelayInProgressAndThePublishedPlanAfterwards() {
        val train = service(listOf(trip(outbound, "outbound", 18 * 60, Station.Petrovaradin to 18 * 60 + 20)))
            .trainsOnDay(outbound, friday).single()
        val scheduledBus = bus("scheduled", "18:25", false)
        val laterBus = bus("later", "18:35", false)
        val departures = listOf(scheduledBus, laterBus)
        val dayStart = at("23:00", friday.minusDays(1))

        val inProgress = ConnectionCalculator.forTrain(train, departures, dayStart, at("18:23"), delay = 10)
            .getValue(Station.Petrovaradin)
        val history = ConnectionCalculator.forTrain(train, departures, dayStart, at("18:50"), delay = 10)
            .getValue(Station.Petrovaradin)

        assertFalse(inProgress.scheduledOnly)
        assertEquals(laterBus, inProgress.primary.single().bus)
        assertTrue(history.scheduledOnly)
        assertEquals(scheduledBus, history.primary.single().bus)
        assertEquals(5L, history.primary.single().minutes)
    }

    private fun service(trips: List<TrainTrip>, end: LocalDate = friday): TrainScheduleService =
        TrainScheduleService(RailSchedule(listOf(RailEdition(DateRange(friday, end), null, "rail", trips))))

    private fun trip(
        direction: TravelDirection,
        number: String,
        belgrade: Int,
        vararg stations: Pair<Station, Int>
    ): TrainTrip = TrainTrip(direction, number, "Re", clock(belgrade), stations.toMap().mapValues { clock(it.value) })

    private fun clock(minutes: Int): StopClock = StopClock(minutes * 60, minutes * 60)

    private fun at(time: String, date: LocalDate = friday) = date.atTransitTime(LocalTime.parse(time))

    private fun bus(id: String, departure: String, towardsStation: Boolean): ScheduledBus = ScheduledBus(
        BusTrip(id, BusLine.Three, towardsStation, "daily", 0, "Bus stop", "Station stop"), friday, at(departure))
}
