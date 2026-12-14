package com.vyalov.slobodnavoznja

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime

@RunWith(AndroidJUnit4::class)
class OnlineSchedulesInstrumentedTest {
    private val date = LocalDate.parse("2026-12-07")
    private val now = date.atStartOfDay(BELGRADE_ZONE).toInstant()
    private val fixture = InstrumentationRegistry.getInstrumentation().context.assets
        .open("online-schedules.json").bufferedReader().use { JSONObject(it.readText()) }

    @Test
    fun twoStationPairsMergeAndPreserveArrivalDate() {
        val direction = TravelDirection.FromBelgrade
        val petrovaradin = RailDay(date, direction, Station.Petrovaradin)
        val tps = RailDay(date, direction, Station.Tps)
        val rows = SrbijaVozSchedule.parse(petrovaradin, fixture.getJSONArray("petrovaradin"))
        val tpsRows = SrbijaVozSchedule.parse(tps, fixture.getJSONArray("tps"))
        val entries = mapOf(petrovaradin to entry(rows), tps to entry(tpsRows))
        val trains = SrbijaVozSchedule.trains(entries, date, direction)
        assertEquals(3, trains.size)
        val last = trains.single { it.number == "32420" }
        assertEquals(date.atTransitTime(LocalTime.parse("23:24")), last.belgradeTime)
        assertEquals(date.plusDays(1).atTransitTime(LocalTime.parse("00:21")), last.stationTimes[Station.Petrovaradin])
        assertEquals(date.plusDays(1).atTransitTime(LocalTime.parse("00:31")), last.stationTimes[Station.Tps])
        assertEquals(setOf(Station.Petrovaradin), trains.single { it.number == "616" }.stationTimes.keys)
        assertEquals(rows, SrbijaVozSchedule.decode(SrbijaVozSchedule.encode(rows)))

        val inbound = RailDay(date, TravelDirection.ToBelgrade, Station.Petrovaradin)
        val inboundRows = SrbijaVozSchedule.parse(inbound, fixture.getJSONArray("inbound"))
        val train = SrbijaVozSchedule.trains(mapOf(inbound to entry(inboundRows)), date, inbound.direction).single()
        assertEquals(date.plusDays(1).atTransitTime(LocalTime.parse("00:49")), train.belgradeTime)
        assertEquals(date.atTransitTime(LocalTime.parse("23:50")), train.feedTime)
    }

    @Test
    fun savedTrainAndBundledBusSchedulesProvideTransfersOfflineInBothDirections() {
        val bus = InstrumentationRegistry.getInstrumentation().targetContext.assets.open("bus-schedule.json")
            .bufferedReader().use { BusScheduleJson.decode(it.readText()).schedule }
        val end = date.atTransitTime(LocalTime.MAX)
        val buses = BusScheduleService(bus)
        val fixtures = mapOf(TravelDirection.FromBelgrade to "petrovaradin", TravelDirection.ToBelgrade to "inbound")
        fixtures.forEach { (direction, field) ->
            val key = RailDay(date, direction, Station.Petrovaradin)
            val legs = SrbijaVozSchedule.parse(key, fixture.getJSONArray(field))
            val cached = entry(SrbijaVozSchedule.decode(SrbijaVozSchedule.encode(legs)))
            val trains = SrbijaVozSchedule.trainsForFeed(mapOf(key to cached), date, direction, now)
            val departures = buses.departures(now, end, direction == TravelDirection.ToBelgrade)

            assertTrue(trains.any { train ->
                ConnectionCalculator.forTrain(train, departures, now, now).values.any { connections ->
                    connections.primary.any { it.available }
                }
            })
        }
    }

    @Test
    fun partialSameDayUpdateRetainsPastTrainsAndReplacesFutureSchedule() {
        val key = RailDay(date, TravelDirection.FromBelgrade, Station.Petrovaradin)
        val rows = SrbijaVozSchedule.parse(key, fixture.getJSONArray("petrovaradin"))
        val remaining = rows.filter { it.number == "32420" }
        val result = SrbijaVozSchedule.combine(key, rows, remaining, date.atTransitTime(LocalTime.NOON))
        assertEquals(listOf("32400", "32420"), result.map { it.number })
        assertEquals(remaining, SrbijaVozSchedule.combine(key, rows, remaining, now.minusSeconds(86_400)))
    }

    @Test
    fun nsmartUsesAllDeparturesAndFallsBackToGtfsForAnUnverifiedLine() {
        val key = BusDay(date, BusLine.Three, false)
        val departures = NSmartSchedule.parse(key, fixture.getJSONObject("nsmart"))
        assertEquals(68, departures.size)
        assertEquals("Petrovaradin-Okretnica", departures.first().stopName)
        assertEquals("Petrovaradin-Železnička stanica", departures.first().stationStopName)
        assertEquals(23 * 3600 + 23 * 60, departures.last().departureSeconds)
        assertEquals(departures, NSmartSchedule.decode(NSmartSchedule.encode(departures)))
        val bus = InstrumentationRegistry.getInstrumentation().targetContext.assets.open("bus-schedule.json")
            .bufferedReader().use { BusScheduleJson.decode(it.readText()).schedule }
        val dayEnd = date.plusDays(1).atStartOfDay(BELGRADE_ZONE).toInstant().minusSeconds(1)
        val refreshed = departures.take(1)
        val withNsmart = BusScheduleService(bus, mapOf(key to entry(refreshed))).departures(now, dayEnd, false)
        assertEquals(1, withNsmart.count { it.trip.line == BusLine.Three })
        assertTrue(withNsmart.any { it.trip.line == BusLine.Four })
        val withFailedNsmart = BusScheduleService(
            bus, mapOf(key to OnlineScheduleEntry.afterAttempt(refreshed, null, now))
        ).departures(now, dayEnd, false)
        assertEquals(68, withFailedNsmart.count { it.trip.line == BusLine.Three })
    }

    @Test
    fun serverDeadlineRecognizesJsonAndBothRetryAfterFormats() {
        assertEquals(now.plusSeconds(3437), retryDeadline(now, "5", JSONObject().put("retryAfterSeconds", 3437)))
        assertEquals(now.plusSeconds(5), retryDeadline(now, "5", null))
        assertEquals(now.plusSeconds(60), retryDeadline(now, "Sun, 6 Dec 2026 23:01:00 GMT", null))
        assertEquals(now.plusSeconds(3600), retryDeadline(now, null, null))
    }

    private fun <T> entry(value: T) = OnlineScheduleEntry(value, Instant.MAX, true)
}
