package com.vyalov.slobodnavoznja

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class GtfsImporterTest {
    private val friday = LocalDate.parse("2026-11-27")
    private val saturday = friday.plusDays(1)
    private val sunday = friday.plusDays(2)

    @Test
    fun usesCalendarAdditionCancellationAndPriorServiceDayAcrossMidnight() {
        val schedule = importFixture()
        val service = schedule.services.getValue("weekday")
        assertTrue(service.runsOn(friday))
        assertFalse(service.runsOn(saturday))
        assertFalse(service.runsOn(sunday))
        assertFalse(service.runsOn(friday.plusDays(3)))
        val departures = BusScheduleService(BusTimetable(listOf(schedule)))
        val saturdayBuses = departures.departures(saturday.atTransitTime(LocalTime.MIDNIGHT),
            saturday.atTransitTime(LocalTime.of(23, 59)), false)
        val sundayBuses = departures.departures(sunday.atTransitTime(LocalTime.MIDNIGHT),
            sunday.atTransitTime(LocalTime.of(23, 59)), false)
        assertEquals(listOf("weekday41", "saturday"), saturdayBuses.map { it.trip.id })
        assertEquals(friday, saturdayBuses.first().serviceDate)
        assertEquals(saturday.atTransitTime(LocalTime.of(0, 5)), saturdayBuses.first().departure)
        assertEquals(listOf("sunday"), sundayBuses.map { it.trip.id })
        assertEquals(saturday, DayChoice.Saturday.dateFrom(friday))
        assertEquals(sunday, DayChoice.Sunday.dateFrom(friday))
        assertEquals(friday, DayChoice.Weekday.dateFrom(friday))
        assertEquals(friday.plusDays(3), DayChoice.Weekday.dateFrom(saturday))
    }

    @Test
    fun directionAndAlibegovacUseSequencesAndIntermediateStopTimes() {
        val schedule = importFixture()
        val threeFrom = schedule.trips.single { it.id == "weekday31" }
        val threeTo = schedule.trips.single { it.id == "weekday30" }
        val nineFrom = schedule.trips.single { it.id == "weekday91" }
        val aliTo = schedule.trips.single { it.id == "weekday9a0" }
        val aliFrom = schedule.trips.single { it.id == "weekday9a1" }
        assertFalse(threeFrom.towardsStation)
        assertTrue(threeTo.towardsStation)
        assertEquals(18 * 3600, threeFrom.departureSeconds)
        assertEquals("6475", threeFrom.stopName)
        assertEquals("6470", threeFrom.stationStopName)
        assertEquals(18 * 3600, threeTo.departureSeconds)
        assertEquals(18 * 3600, nineFrom.departureSeconds)
        assertEquals(18 * 3600 + 2 * 60, aliFrom.departureSeconds)
        assertEquals(setOf(BusLine.Nine, BusLine.Alibegovac),
            schedule.trips.filter { it.line.label.startsWith("9") }.map { it.line }.toSet())
        assertEquals("Pijaca, izlaz", aliTo.stationStopName)
        assertEquals("Pijaca, ulaz", aliFrom.stopName)
        assertEquals("Novo naselje", aliTo.stopName)
    }

    @Test
    fun newFeedKeepsLastNightWhenAnEditionStartsToday() {
        val schedule = importFixture()
        val next = schedule.copy(validity = DateRange(saturday, sunday),
            trips = schedule.trips.filter { it.id == "saturday" || it.id == "sunday" })
        val service = BusScheduleService(BusTimetable(listOf(schedule)).accepting(next))
        val saturdayBuses = service.departures(saturday.atTransitTime(LocalTime.MIDNIGHT),
            saturday.atTransitTime(LocalTime.NOON), false)
        assertEquals(listOf("weekday41", "saturday"), saturdayBuses.map { it.trip.id })
    }

    @Test
    fun stateAndReligiousHolidaysAreHandledAccordingToFootnoteType() {
        val national = TrainRule(excludedDays = setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY),
            excludesStateHolidays = true)
        val saturdayAndEve = TrainRule(excludedDays = setOf(DayOfWeek.SATURDAY),
            excludesBeforeStateHolidays = true)
        assertFalse(national.runsOn(LocalDate.parse("2026-11-11")))
        assertTrue(national.runsOn(LocalDate.parse("2026-11-12")))
        assertFalse(national.runsOn(LocalDate.parse("2027-02-15")))
        assertFalse(national.runsOn(LocalDate.parse("2026-02-17")))
        assertFalse(saturdayAndEve.runsOn(LocalDate.parse("2026-11-10")))
        assertTrue(saturdayAndEve.runsOn(sunday))
        assertTrue(SerbianHolidays.isReligiousHoliday(LocalDate.parse("2026-04-10")))
        assertTrue(SerbianHolidays.isReligiousHoliday(LocalDate.parse("2026-04-13")))
        assertFalse(SerbianHolidays.isStateHoliday(LocalDate.parse("2026-04-13")))
    }

    private fun importFixture(): BusSchedule {
        val patterns = listOf(
            Triple("3", listOf("6536", "6668", "6475"), listOf("6475", "6470", "7361")),
            Triple("4", listOf("6937", "16639"), listOf("16640", "6937")),
            Triple("9", listOf("13219", "6668", "6475"), listOf("6475", "6470", "13218")),
            Triple("9A", listOf("13219", "6918", "12591"), listOf("12591", "6936", "13218"))
        )
        val names = mapOf("6918" to "\"Pijaca, izlaz\"", "6936" to "\"Pijaca, ulaz\"",
            "13219" to "Novo naselje")
        val stopIds = patterns.flatMap { it.second + it.third }.distinct()
        val routes = patterns.mapIndexed { index, (name, _, _) -> "route$index,$name,3" }
        val trips = mutableListOf<String>()
        val times = mutableListOf<String>()
        fun addTrip(id: String, route: Int, service: String, stops: List<String>, hours: Int,
                    minutes: Int, minutesBetweenStops: Int = 2) {
            trips += "$id,route$route,$service,0,Isti natpis"
            stops.forEachIndexed { index, stop ->
                val time = "%02d:%02d:00".format(java.util.Locale.ROOT, hours, minutes + minutesBetweenStops * index)
                times += "$id,$stop,${index + 1},$time"
            }
        }

        patterns.forEachIndexed { index, (name, inbound, outbound) ->
            val line = name.lowercase(java.util.Locale.ROOT)
            addTrip("weekday${line}0", index, "weekday", inbound, 18, 0)
            addTrip("weekday${line}1", index, "weekday", outbound, if (name == "4") 24 else 18,
                if (name == "4") 5 else 0, if (name == "3") 4 else 2)
        }
        addTrip("saturday", 1, "saturday", patterns[1].third, 10, 0)
        addTrip("sunday", 1, "sunday", patterns[1].third, 11, 0)
        addTrip("unrelated", 2, "weekday", listOf("13219", "6470", "6475"), 18, 0)

        val entries = mapOf(
            "stops.txt" to csv("stop_id,stop_name", stopIds.map { "$it,${names[it] ?: it}" }),
            "routes.txt" to csv("route_id,route_short_name,route_type", routes),
            "trips.txt" to csv("trip_id,route_id,service_id,direction_id,trip_headsign", trips),
            "stop_times.txt" to csv("trip_id,stop_id,stop_sequence,departure_time", times.reversed()),
            "calendar.txt" to csv("service_id,monday,tuesday,wednesday,thursday,friday,saturday,sunday,start_date,end_date",
                listOf("weekday,1,0,0,0,1,0,0,20261127,20261130")),
            "calendar_dates.txt" to csv("service_id,date,exception_type",
                listOf("saturday,20261128,1", "sunday,20261129,1", "weekday,20261130,2")),
            "feed_info.txt" to csv("feed_start_date,feed_end_date", listOf("20261127,20261130"))
        )
        val file = File.createTempFile("bus-tests", ".zip")
        try {
            ZipOutputStream(file.outputStream()).use { output ->
                entries.forEach { (name, csv) ->
                    output.putNextEntry(ZipEntry(name))
                    output.write(csv.toByteArray(Charsets.UTF_8))
                    output.closeEntry()
                }
            }
            return GtfsImporter.read(file)
        } finally {
            file.delete()
        }
    }

    private fun csv(header: String, values: List<String>) = (listOf(header) + values).joinToString("\r\n")
}
