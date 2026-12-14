package com.vyalov.slobodnavoznja

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.temporal.ChronoUnit

class ConnectionCalculatorTest {
    private val date = LocalDate.parse("2026-11-27")
    private val arrival = at("18:20")
    private val reference = at("18:00")

    @Test
    fun threeMinutesIsTooShortAndFiveMinutesIsAvailable() {
        val first = bus("early", "18:23")
        val second = bus("on-time", "18:25")
        val result = ConnectionCalculator.fromTrain(Station.Petrovaradin, arrival, 0, reference, listOf(first, second))

        assertEquals(second, result.primary.single().bus)
        assertEquals(5L, result.primary.single().minutes)
        assertEquals(first, result.missed.single().bus)
        assertEquals(3L, result.missed.single().minutes)
        assertFalse(result.missed.single().available)
    }

    @Test
    fun outboundWaitThresholdsMakeShortConnectionsAvailableOnEachLine() {
        val limits = mapOf(BusLine.Four to (3L to 5L), BusLine.Three to (5L to 7L),
            BusLine.Nine to (5L to 7L), BusLine.Alibegovac to (5L to 7L))
        for ((line, bounds) in limits) {
            val (first, last) = bounds
            val departures = listOf(first - 1, first, last, last + 1).map { wait ->
                bus("wait-$wait", "18:20", line).copy(departure = arrival.plus(wait, ChronoUnit.MINUTES))
            }
            val result = ConnectionCalculator.fromTrain(line.station, arrival, 0, reference, departures)

            assertEquals(first - 1, result.missed.single().minutes)
            assertFalse(result.missed.single().isShortWait)
            assertEquals(first, result.primary.single().minutes)
            assertTrue(result.primary.single().isShortWait)
            assertEquals(listOf(last, last + 1), result.extra.map { it.minutes })
            assertEquals(listOf(true, false), result.extra.map { it.isShortWait })
        }
    }

    @Test
    fun tpsDelayCanTurnAGreenConnectionYellowAndThenMissed() {
        val bus = bus("four", "18:28", BusLine.Four)
        val initial = ConnectionCalculator.fromTrain(Station.Tps, arrival, 0, reference, listOf(bus))
        val remembered = setOf(bus.key)
        val shorter = ConnectionCalculator.fromTrain(Station.Tps, arrival, 5, reference, listOf(bus), remembered)
        val missed = ConnectionCalculator.fromTrain(Station.Tps, arrival, 10, reference, listOf(bus), remembered)

        assertFalse(initial.primary.single().isShortWait)
        assertEquals(3L, shorter.primary.single().minutes)
        assertTrue(shorter.primary.single().isShortWait)
        assertTrue(missed.primary.isEmpty())
        assertEquals(bus, missed.missed.single().bus)
    }

    @Test
    fun delayRecalculatesAndRetainsFormerConnection() {
        val earlier = bus("earlier", "18:25")
        val later = bus("later", "18:35")
        val buses = listOf(earlier, later)
        val initial = ConnectionCalculator.fromTrain(Station.Petrovaradin, arrival, 0, reference, buses)
        val delayed = ConnectionCalculator.fromTrain(Station.Petrovaradin, arrival, 10, reference, buses,
            setOf(initial.primary.single().bus.key))

        assertEquals(earlier, initial.primary.single().bus)
        assertEquals(later, delayed.primary.single().bus)
        assertEquals(5L, delayed.primary.single().minutes)
        assertEquals(earlier, delayed.missed.single().bus)
        assertFalse(delayed.missed.single().available)
    }

    @Test
    fun outboundKeepsEachLineAndShowsAdditionalDepartures() {
        val normal = bus("normal", "18:31", BusLine.Nine)
        val ali = bus("ali", "18:33", BusLine.Alibegovac)
        val extra = bus("extra", "18:37", BusLine.Nine)
        val wrongStation = bus("four", "18:27", BusLine.Four)
        val wrongDirection = bus("inbound", "18:26", BusLine.Nine, true)
        val result = ConnectionCalculator.fromTrain(Station.Petrovaradin, arrival, 0, reference,
            listOf(normal, ali, extra, wrongStation, wrongDirection))

        assertEquals(listOf("9", "9 · ALI"), result.primary.map { it.bus.trip.line.label })
        assertEquals(listOf(extra), result.extra.map { it.bus })
    }

    @Test
    fun inboundUsesTravelTimesAndFiveMinuteBuffer() {
        val train = at("18:50")
        for ((line, ride) in mapOf(BusLine.Three to 40L, BusLine.Four to 40L, BusLine.Nine to 55L,
            BusLine.Alibegovac to 55L)) {
            val latest = train.minus(ride + 5, ChronoUnit.MINUTES)
            val eligible = bus("eligible", "18:00", line, true).copy(departure = latest)
            val late = eligible.copy(trip = eligible.trip.copy(id = "late"),
                departure = latest.plus(1, ChronoUnit.MINUTES))
            val backwards = eligible.copy(trip = eligible.trip.copy(id = "outbound", towardsStation = false))
            val result = ConnectionCalculator.toTrain(line.station, train, listOf(eligible, late, backwards))
            val first = result.primary.single()

            assertEquals(eligible, first.bus)
            assertEquals(5L, first.minutes)
            assertEquals(latest.plus(ride, ChronoUnit.MINUTES), first.estimatedArrival)
            assertTrue(first.available)
            assertEquals(late, result.extra.single().bus)
            assertEquals(4L, result.extra.single().minutes)
            assertFalse(result.extra.single().available)
        }
    }

    @Test
    fun inboundShowsAllEarlierOptionsAndMarksBusesThatLeftTheOrigin() {
        val train = at("19:00")
        val fiveBusDepartures = (0..4).map { index -> bus("$index", "17:50", towards = true)
            .let { it.copy(departure = it.departure.plus(index.toLong() * 5, ChronoUnit.MINUTES)) } }
        val result = ConnectionCalculator.toTrain(Station.Petrovaradin, train, fiveBusDepartures, now = at("17:55"))
        assertEquals("4", result.primary.single().bus.trip.id)
        assertEquals(listOf("0", "1", "2", "3"), result.extra.map { it.bus.trip.id })
        assertEquals(listOf("0"), (result.primary + result.extra).filter { it.departedFromOrigin }.map { it.bus.trip.id })
    }

    @Test
    fun inboundIncludesOneToSixtyMinuteBuffersAndCanFeatureAShortTransfer() {
        val train = at("19:00")
        val sixty = bus("60", "17:20", towards = true)
        val tooEarly = sixty.copy(departure = sixty.departure.minusSeconds(1))
        val one = bus("1", "18:04", BusLine.Nine, true)
        val tooLate = one.copy(departure = one.departure.plusSeconds(1))
        val wrongStation = bus("other station", "18:20", BusLine.Four, true)
        val result = ConnectionCalculator.toTrain(Station.Petrovaradin, train,
            listOf(tooEarly, sixty, one, tooLate, wrongStation))

        assertEquals(listOf(sixty, one), result.primary.map { it.bus })
        assertEquals(listOf(60L, 1L), result.primary.map { it.minutes })
        assertEquals(listOf(true, false), result.primary.map { it.available })
        assertTrue(result.extra.isEmpty())
    }

    @Test
    fun aRailTripMayOnlyStopAtTps() {
        val leg = TrainLeg("12640", "IR", at("18:00"), at("18:50"))
        val key = RailDay(date, TravelDirection.FromBelgrade, Station.Tps)
        val train = SrbijaVozSchedule.trainsForFeed(mapOf(key to entry(listOf(leg))), date, key.direction, reference)
            .single()

        assertEquals(setOf(Station.Tps), train.stationTimes.keys)
        assertEquals("FromBelgrade/$date/12640/${at("18:00")}", train.key)
    }

    @Test
    fun findsOnlyStillInTransitTrainsInThePreviousHour() {
        fun leg(number: String, departure: String, arrival: String) =
            TrainLeg(number, "Re", at(departure), at(arrival))

        val key = RailDay(date, TravelDirection.FromBelgrade, Station.Petrovaradin)
        val old = leg("old", "16:59", "18:03")
        val finished = leg("finished", "17:15", "17:53")
        val next = leg("next", "18:10", "18:55")
        val recent = listOf(leg("third", "17:25", "18:05"), leg("second", "17:40", "18:12"),
            leg("first", "17:50", "18:20"))

        fun selected(legs: List<TrainLeg>): String {
            val trains = SrbijaVozSchedule.trainsForFeed(mapOf(key to entry(legs)), date, key.direction, reference)
            return trains[trains.feedPositionAt(reference, includeInProgress = true)].number
        }

        assertEquals("next", selected(listOf(old, finished, next)))
        assertEquals("second", selected(listOf(old, finished, next) + recent))
    }

    @Test
    fun enoughBufferAcrossMidnightUsesRealInstants() {
        val overnightTrain = at("23:55")
        val afterMidnight = bus("night", "00:00").copy(departure = at("00:00", date.plusDays(1)))
        val result = ConnectionCalculator.fromTrain(Station.Petrovaradin, overnightTrain, 0, at("23:00"),
            listOf(afterMidnight))
        assertEquals(5L, result.primary.single().minutes)
        assertTrue(result.primary.single().available)
    }

    private fun entry(legs: List<TrainLeg>) = OnlineScheduleEntry(legs, Instant.MAX, true, fullDay = true)

    private fun at(time: String, on: LocalDate = date): Instant = on.atTransitTime(LocalTime.parse(time))

    private fun bus(id: String, time: String, line: BusLine = BusLine.Three, towards: Boolean = false) =
        ScheduledBus(BusTrip(id, line, towards, "daily", 0, "Bus stop", "Station stop"), date, at(time))
}
