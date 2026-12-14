package com.vyalov.slobodnavoznja

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime

class DailyTrainFeedTest {
    private val friday = LocalDate.parse("2026-11-27")
    private val saturday = friday.plusDays(1)
    private val outbound = TravelDirection.FromBelgrade
    private val inbound = TravelDirection.ToBelgrade
    private val petrovaradin = Station.Petrovaradin
    private val tps = Station.Tps

    @Test
    fun wholeDayIncludesTrainsBeforeAndAfterTheSelectionInOrder() {
        val fridayKey = RailDay(friday, outbound, petrovaradin)
        val saturdayKey = RailDay(saturday, outbound, tps)
        val departures = listOf(18, 6, 15, 8, 12, 9, 21).map { hour ->
            TrainLeg("$hour", "Re", friday.atTransitTime(LocalTime.of(hour, 0)),
                friday.atTransitTime(LocalTime.of(hour, 40)))
        }
        val entries = mapOf(
            fridayKey to entry(departures),
            saturdayKey to entry(listOf(leg("weekend", at("13:00", saturday), at("13:45", saturday))))
        )
        val trains = SrbijaVozSchedule.trainsForFeed(entries, friday, outbound, at("14:00"))

        assertEquals(listOf("6", "8", "9", "12", "15", "18", "21"), trains.map { it.number })
        assertEquals("15", trains[trains.feedPositionAt(at("14:00"))].number)
        assertEquals("21", trains[trains.feedPositionAt(at("22:00"))].number)
        assertEquals("weekend", SrbijaVozSchedule.trainsForFeed(entries, saturday, outbound,
            at("14:00")).single().number)
    }

    @Test
    fun nightTrainsUseTheCalendarDateOfTheDepartureForEachDirection() {
        val leavingBelgrade = leg("night", at("23:24"), at("00:23", saturday))
        val afterMidnight = leg("after", at("00:04", saturday), at("00:50", saturday))
        val fromTps = leg("return", at("23:55"), at("00:45", saturday))
        val fromPetrovaradin = leg("return", at("00:03", saturday), at("00:45", saturday))

        val night = trains(outbound, friday, petrovaradin to leavingBelgrade).single()
        assertEquals("night", night.number)
        assertEquals(at("00:23", saturday), night.stationTimes.getValue(petrovaradin))
        assertEquals("after", trains(outbound, saturday, tps to afterMidnight).single().number)
        assertEquals(setOf(tps), trains(inbound, friday, tps to fromTps).single().stationTimes.keys)
        val carryOver = trains(inbound, saturday, petrovaradin to fromPetrovaradin).single()
        assertEquals(at("00:45", saturday), carryOver.belgradeTime)
        assertEquals(mapOf(petrovaradin to at("00:03", saturday)), carryOver.stationTimes)
    }

    @Test
    fun journeyDurationUsesEachStationsScheduledTimeInBothDirections() {
        val night = trains(outbound, friday,
            petrovaradin to leg("night", at("23:24"), at("00:23", saturday)),
            tps to leg("night", at("23:24"), at("00:31", saturday))).single()
        val returning = trains(inbound, friday,
            tps to leg("return", at("23:10"), at("00:10", saturday)),
            petrovaradin to leg("return", at("23:20"), at("00:10", saturday))).single()

        assertEquals(59L, night.journeyMinutesAt(petrovaradin))
        assertEquals(67L, night.journeyMinutesAt(tps))
        assertEquals(60L, returning.journeyMinutesAt(tps))
        assertEquals(50L, returning.journeyMinutesAt(petrovaradin))
    }

    @Test
    fun nowCanStartAtATrainThatHasYetToDepartFromItsLaterStation() {
        val trains = trains(inbound, friday,
            tps to leg("early", at("11:10"), at("12:00")),
            tps to leg("boardable", at("12:00"), at("13:00")),
            petrovaradin to leg("boardable", at("12:10"), at("13:00")),
            tps to leg("later", at("12:30"), at("13:20")))

        assertEquals("boardable", trains[trains.feedPositionAt(at("12:05"), includeInProgress = true)].number)
        assertEquals("later", trains[trains.feedPositionAt(at("12:05"))].number)
    }

    @Test
    fun inboundSelectionTimeDoesNotHideDepartedBuses() {
        val trains = trains(inbound, friday,
            petrovaradin to leg("earlier", at("18:05"), at("19:00")),
            petrovaradin to leg("later", at("19:00"), at("20:00")))
        val filterTime = at("18:30")
        val catchable = bus("catchable", "17:20", true)
        val alreadyGone = bus("already gone", "16:55", true)
        val upcoming = ConnectionCalculator.forTrain(trains.first(), listOf(alreadyGone, catchable),
            at("23:00", friday.minusDays(1)), at("17:15")).getValue(petrovaradin)

        assertEquals("later", trains[trains.feedPositionAt(filterTime)].number)
        assertFalse(upcoming.scheduledOnly)
        assertEquals(catchable, upcoming.primary.single().bus)
        assertEquals(5L, upcoming.primary.single().minutes)
        assertFalse(upcoming.primary.single().departedFromOrigin)
        assertEquals(alreadyGone, upcoming.extra.single().bus)
        assertTrue(upcoming.extra.single().departedFromOrigin)
    }

    @Test
    fun pastTrainShowsBothStandardAndShortScheduledTransfersAcrossMidnight() {
        val train = trains(inbound, saturday,
            petrovaradin to leg("return", at("00:03", saturday), at("00:45", saturday))).single()
        val eveningBus = bus("previous evening", "22:45", true)
        val eligible = bus("eligible", "23:18", true)
        val short = bus("short transfer", "23:19", true)
        val tooLate = bus("too late", "23:23", true)
        val history = ConnectionCalculator.forTrain(train, listOf(eveningBus, eligible, short, tooLate),
            at("00:00"), at("01:00", saturday)).getValue(petrovaradin)

        assertTrue(history.scheduledOnly)
        assertEquals(eligible, history.primary.single().bus)
        assertEquals(5L, history.primary.single().minutes)
        assertEquals(listOf(eveningBus, short), history.extra.map { it.bus })
        assertFalse(history.extra.last().available)
        assertTrue((history.primary + history.extra).none { it.departedFromOrigin })
    }

    @Test
    fun outboundUsesManualDelayInProgressAndThePublishedPlanAfterwards() {
        val train = trains(outbound, friday, petrovaradin to leg("outbound", at("18:00"), at("18:20"))).single()
        val scheduledBus = bus("scheduled", "18:25", false)
        val laterBus = bus("later", "18:35", false)
        val departures = listOf(scheduledBus, laterBus)
        val dayStart = at("23:00", friday.minusDays(1))

        val inProgress = ConnectionCalculator.forTrain(train, departures, dayStart, at("18:23"), delay = 10)
            .getValue(petrovaradin)
        val history = ConnectionCalculator.forTrain(train, departures, dayStart, at("18:50"), delay = 10)
            .getValue(petrovaradin)

        assertFalse(inProgress.scheduledOnly)
        assertEquals(laterBus, inProgress.primary.single().bus)
        assertTrue(history.scheduledOnly)
        assertEquals(scheduledBus, history.primary.single().bus)
        assertEquals(5L, history.primary.single().minutes)
    }

    private fun trains(direction: TravelDirection, date: LocalDate, vararg legs: Pair<Station, TrainLeg>): List<ScheduledTrain> {
        val entries = legs.groupBy({ RailDay(date, direction, it.first) }, { it.second }).mapValues { entry(it.value) }
        return SrbijaVozSchedule.trainsForFeed(entries, date, direction, date.atStartOfDay(BELGRADE_ZONE).toInstant())
    }

    private fun leg(number: String, departure: Instant, arrival: Instant) = TrainLeg(number, "Re", departure, arrival)

    private fun entry(legs: List<TrainLeg>) = OnlineScheduleEntry(legs, Instant.MAX, true, fullDay = true)

    private fun at(time: String, date: LocalDate = friday) = date.atTransitTime(LocalTime.parse(time))

    private fun bus(id: String, departure: String, towardsStation: Boolean): ScheduledBus = ScheduledBus(
        BusTrip(id, BusLine.Three, towardsStation, "daily", 0, "Bus stop", "Station stop"), friday, at(departure))
}
