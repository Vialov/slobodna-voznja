package com.vyalov.slobodnavoznja

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime

class BusScheduleServiceTest {
    private val date = LocalDate.parse("2026-12-15")

    @Test
    fun weekdayTrainAt0841ShowsOnlyAlibegovacAt0735EvenWithCachedSchedules() {
        val regular = listOf("07:22", "07:35", "07:48").map { trip(BusLine.Nine, it, true) }
        val alibegovac = trip(BusLine.Alibegovac, "07:35", true)
        val trips = regular + alibegovac
        val validity = DateRange(date, date)
        val timetable = BusTimetable(listOf(BusSchedule(validity,
            mapOf("weekday" to BusService(validity, setOf(date.dayOfWeek), emptyMap())), trips)))
        val cached = cachedEntries(trips)
        val mixed = BusScheduleService(timetable, cached.filterKeys { it.line == BusLine.Alibegovac })

        for (service in listOf(BusScheduleService(timetable),
            BusScheduleService(BusTimetable(emptyList()), cached), mixed)) {
            val departures = service.departures(at("07:00"), at("08:41"), true)
            assertEquals(listOf(regular[0], alibegovac, regular[2]), departures.map { it.trip })

            val connections = ConnectionCalculator.toTrain(Station.Petrovaradin, at("08:41"), departures)
            assertEquals(listOf(regular[0], alibegovac), connections.primary.map { it.bus.trip })
            assertTrue(connections.extra.isEmpty())
        }
    }

    @Test
    fun alibegovacTakesPrecedenceAtTheNewTimeWhenTheScheduleShifts() {
        val regularAtOldTime = trip(BusLine.Nine, "07:35", true)
        val regularAtNewTime = trip(BusLine.Nine, "07:42", true)
        val alibegovacAtNewTime = trip(BusLine.Alibegovac, "07:42", true)
        val trips = listOf(regularAtOldTime, regularAtNewTime, alibegovacAtNewTime)
        val service = BusScheduleService(BusTimetable(emptyList()), cachedEntries(trips))

        assertEquals(listOf(regularAtOldTime, alibegovacAtNewTime),
            service.departures(at("07:00"), at("08:00"), true).map { it.trip })
    }

    @Test
    fun departuresFromDifferentPetrovaradinStopsCanShareATime() {
        val trips = listOf(trip(BusLine.Nine, "07:35", false, "Petrovaradin-Okretnica"),
            trip(BusLine.Alibegovac, "07:35", false, "Petrovaradinska pijaca"))
        val service = BusScheduleService(BusTimetable(emptyList()), cachedEntries(trips))

        assertEquals(trips, service.departures(at("07:00"), at("08:00"), false).map { it.trip })
    }

    private fun cachedEntries(trips: List<BusTrip>) =
        trips.groupBy { BusDay(date, it.line, it.towardsStation) }
            .mapValues { (_, departures) -> OnlineScheduleEntry(departures, Instant.MAX, true) }

    private fun at(time: String) = date.atTransitTime(LocalTime.parse(time))

    private fun trip(line: BusLine, time: String, towardsStation: Boolean, stop: String = "Novo naselje") =
        BusTrip("${line.name}/$time", line, towardsStation, "weekday", LocalTime.parse(time).toSecondOfDay(),
            stop, if (line == BusLine.Nine) "Petrovaradin-Železnička stanica" else "Petrovaradinska pijaca")
}
