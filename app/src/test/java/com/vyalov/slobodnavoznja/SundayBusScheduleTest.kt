package com.vyalov.slobodnavoznja

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime

class SundayBusScheduleTest {
    private val sunday = LocalDate.parse("2026-12-06")
    private val saturday = sunday.minusDays(1)
    private val weekend = DateRange(saturday, sunday)

    @Test
    fun sundayUsesPublishedDeparturesAndSaturdayKeepsItsOwnSchedule() {
        val mixedTrips = listOf(trip("13:20"), trip("13:40"), trip("13:24").copy(serviceId = "sunday"),
            trip("13:50").copy(serviceId = "sunday"))
        val calendars = mapOf(
            "weekend" to BusService(weekend, setOf(saturday.dayOfWeek, sunday.dayOfWeek), emptyMap()),
            "sunday" to BusService(weekend, setOf(sunday.dayOfWeek), emptyMap())
        )
        val gtfs = BusSchedule(weekend, calendars, mixedTrips)
        val service = BusScheduleService(BusTimetable(listOf(gtfs)), bundledSunday = JgspSundaySchedule::bundled)

        assertEquals(listOf("13:24", "13:50"), departures(service, sunday, true))
        assertEquals(listOf("13:10", "13:37"), departures(service, sunday, false))
        assertEquals(listOf("13:20", "13:40"), departures(service, saturday, true))
    }

    @Test
    fun selectsTheEffectiveEditionAndParsesEachDirectionFromItsOwnColumn() {
        val page = """
            <select class="form-control" id='vaziod' name=vaziod>
                <option value="2026-12-13">13.12.2026</option>
                <option value="2026-10-01">01.10.2026</option>
            </select>
        """.trimIndent()
        assertEquals(LocalDate.parse("2026-10-01"), JgspSundaySchedule.editionOn(page, sunday))

        val published = """
            <table class="table table-bordered tabela-polasci">
                <tr><td valign='top' width='50%'>
                    <br/><b>13</b><sup><span class=' '>10<b></b></span></sup>
                    <br/><b>14</b><sup><span class=' '>04<b></b></span></sup>
                </td><td valign='top' width='50%'>
                    <br/><b>13</b><sup><span class=' '>24<b></b></span></sup>
                    <br/><b>00</b><sup><span class=' '>00<b></b></span></sup>
                </td></tr>
            </table>
        """.trimIndent()
        val outbound = BusDay(sunday, BusLine.Three, false)
        val inbound = BusDay(sunday, BusLine.Three, true)
        assertEquals(listOf("13:10", "14:04"), times(JgspSundaySchedule.parse(outbound, published)))
        assertEquals(listOf("00:00", "13:24"), times(JgspSundaySchedule.parse(inbound, published)))
        assertEquals(40, JgspSundaySchedule.bundled(outbound)?.size)
        assertEquals(40, JgspSundaySchedule.bundled(inbound)?.size)
    }

    @Test
    fun ignoresOldSundayCacheAndKeepsVerifiedDeparturesAfterAFailedRefresh() {
        val inbound = BusDay(sunday, BusLine.Three, true)
        val saturdayKey = BusDay(saturday, BusLine.Three, true)
        assertEquals(inbound, NSmartSchedule.decodeKey(inbound.id))
        assertEquals(saturdayKey, NSmartSchedule.decodeKey(saturdayKey.id))
        assertTrue(runCatching { NSmartSchedule.decodeKey("$sunday/Three/true") }.isFailure)

        val cached = OnlineScheduleEntry.afterAttempt(listOf(trip("13:26")), null,
            sunday.atTransitTime(LocalTime.NOON))
        val service = BusScheduleService(BusTimetable(emptyList()), mapOf(inbound to cached))
        assertEquals(listOf("13:26"), departures(service, sunday, true))
    }

    private fun times(trips: List<BusTrip>): List<String> = trips.map {
        LocalTime.ofSecondOfDay(it.departureSeconds.toLong()).toString()
    }

    private fun departures(service: BusScheduleService, date: LocalDate, towardsStation: Boolean): List<String> =
        service.departures(date.atTransitTime(LocalTime.of(13, 0)), date.atTransitTime(LocalTime.of(13, 59)),
            towardsStation).filter { it.trip.line == BusLine.Three }
            .map { it.departure.atZone(BELGRADE_ZONE).toLocalTime().toString() }

    private fun trip(time: String): BusTrip = BusTrip(time, BusLine.Three, true, "weekend",
        LocalTime.parse(time).toSecondOfDay(), "Detelinara", "Petrovaradin")
}
