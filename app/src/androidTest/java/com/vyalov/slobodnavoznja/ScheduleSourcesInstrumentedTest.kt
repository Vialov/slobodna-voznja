package com.vyalov.slobodnavoznja

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime

@RunWith(AndroidJUnit4::class)
class ScheduleSourcesInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val petrovaradin = Station.Petrovaradin
    private val tps = Station.Tps

    @Test
    fun saturdayTransferFromBelgradeUsesPetrovaradinTerminus() {
        val saturday = LocalDate.parse("2026-12-05")
        val start = saturday.atStartOfDay(BELGRADE_ZONE).toInstant()
        val end = saturday.atTransitTime(LocalTime.MAX)
        val direction = TravelDirection.FromBelgrade
        val train = trains(saturday, direction,
            petrovaradin to leg(saturday, "32412", "17:24", "18:23"),
            tps to leg(saturday, "32412", "17:24", "18:31")).single()
        val departures = BusScheduleService(bundledBus().schedule).departures(start, end, towardsStation = false)
        val connections = ConnectionCalculator.forTrain(train, departures, start, start).getValue(petrovaradin)
        val lineThree = connections.primary.single { it.bus.trip.line == BusLine.Three }
        assertEquals("Petrovaradin-Okretnica", lineThree.bus.trip.stopName)
        assertEquals(saturday.atTransitTime(LocalTime.of(18, 38)), lineThree.bus.departure)
        assertEquals(15L, lineThree.minutes)
    }

    @Test
    fun legacyBusCacheConvertsRailwayStopTimesOnce() {
        val legacy = """
            {
              "schema": 1, "sha256": "legacy", "updatedAt": "2026-12-05T00:00:00Z",
              "editions": [{
                "start": "2026-12-05", "end": "2026-12-05",
                "services": {"saturday": {"days": [], "exceptions": {"2026-12-05": true}}},
                "trips": [
                  ["three", "Three", false, "saturday", 67200, "Railway stop", "Railway stop"],
                  ["nine", "Nine", false, "saturday", 67200, "Railway stop", "Railway stop"]
                ]
              }]
            }
        """.trimIndent()
        val migrated = BusScheduleJson.decode(legacy)
        val trips = migrated.schedule.editions.single().trips
        assertEquals(listOf(seconds(18, 38), seconds(18, 39)), trips.map { it.departureSeconds })
        assertTrue(trips.all { it.stopName == "Petrovaradin-Okretnica" && it.stationStopName == "Railway stop" })
        assertEquals(migrated, BusScheduleJson.decode(BusScheduleJson.encode(migrated)))
    }

    @Test
    fun bundledBusesRemainVisibleForAfternoonAndMorningTrains() {
        val friday = LocalDate.parse("2026-12-04")
        val start = friday.minusDays(1).atStartOfDay(BELGRADE_ZONE).toInstant()
        val end = friday.atTransitTime(LocalTime.MAX)
        val trains = trains(friday, TravelDirection.ToBelgrade,
            tps to leg(friday, "32401", "04:10", "05:19"),
            petrovaradin to leg(friday, "32401", "04:20", "05:19"),
            tps to leg(friday, "12741", "05:10", "06:10"),
            petrovaradin to leg(friday, "12741", "05:20", "06:10"),
            tps to leg(friday, "12551", "16:38", "17:25"),
            petrovaradin to leg(friday, "12551", "16:47", "17:25"))
        val buses = BusScheduleService(bundledBus().schedule).departures(start, end, towardsStation = true)

        fun connections(number: String, time: String): Map<Station, StationConnections> =
            ConnectionCalculator.forTrain(trains.single { it.number == number }, buses, start,
                friday.atTransitTime(LocalTime.parse(time)))

        fun departure(connection: BusConnection): LocalTime = connection.bus.departure.atZone(BELGRADE_ZONE).toLocalTime()

        val afternoon = connections("12551", "16:10")
        val tps = afternoon.getValue(Station.Tps)
        val lineFour = tps.primary.single()
        assertEquals(LocalTime.of(15, 50), departure(lineFour))
        assertEquals(8L, lineFour.minutes)
        assertEquals(listOf("15:05", "15:20", "15:35").map(LocalTime::parse), tps.extra.map(::departure))
        assertTrue((tps.primary + tps.extra).all { it.departedFromOrigin })

        val petrovaradin = afternoon.getValue(Station.Petrovaradin)
        val lineThree = petrovaradin.primary.single { it.bus.trip.line == BusLine.Three }
        assertEquals(LocalTime.of(16, 1), departure(lineThree))
        assertEquals(6L, lineThree.minutes)
        assertTrue(lineThree.departedFromOrigin)
        assertTrue(petrovaradin.extra.none { departure(it) == LocalTime.of(15, 58) })

        val early = connections("32401", "21:00")
        assertEquals(Station.entries.toSet(), early.keys)
        assertTrue(early.values.all { it.primary.isEmpty() && it.extra.isEmpty() })
        val next = connections("12741", "21:00")
        assertEquals(Station.entries.toSet(), next.keys)
        assertTrue(next.values.all { it.scheduledOnly })
        val morningBus = next.getValue(Station.Petrovaradin).primary.single()
        assertEquals(BusLine.Three, morningBus.bus.trip.line)
        assertEquals(LocalTime.of(4, 30), departure(morningBus))
        val morningTps = next.getValue(Station.Tps)
        assertTrue(morningTps.primary.isEmpty() && morningTps.extra.isEmpty())
    }

    @Test
    fun importsGtfsDownloadAndWritesVerifiedBusSnapshot() {
        val dir = context.cacheDir
        val zip = File(dir, "jgsp-fixture.zip")
        assumeTrue("Supply the historical GTFS ZIP via adb run-as into cache/", zip.isFile)
        val busHeaders = HttpValidators("\"2a675f3bb5f4d4d059ba71a3b78e197b\"", "Thu, 26 Nov 2026 23:20:50 GMT")
        val importedAt = Instant.parse("2026-11-27T13:46:34Z")
        val busHash = zip.hash()
        assertEquals("a445c5c0b316866b314edbea8cfdf5c22c975bae4364b4cb7fab40b9e742790b", busHash)
        val bus = GtfsImporter.read(zip)
        assertEquals(DateRange(LocalDate.parse("2026-11-26"), LocalDate.parse("2026-12-10")), bus.validity)
        assertEquals(865, bus.trips.size)
        assertTrue(bus.trips.any { it.line == BusLine.Alibegovac && !it.towardsStation })
        assertTrue(bus.trips.any { it.line == BusLine.Alibegovac && it.towardsStation })

        val snapshot = BusScheduleSnapshot(BusTimetable(listOf(bus)), busHash, busHeaders, importedAt)
        val busText = BusScheduleJson.encode(snapshot)
        assertEquals(snapshot, BusScheduleJson.decode(busText))
        assertEquals(snapshot, bundledBus())
        File(dir, "bus-schedule.json").writeText(busText)
    }

    private fun bundledBus() = context.assets.open("bus-schedule.json")
        .bufferedReader().use { BusScheduleJson.decode(it.readText()) }

    private fun trains(date: LocalDate, direction: TravelDirection, vararg legs: Pair<Station, TrainLeg>): List<ScheduledTrain> {
        val entries = legs.groupBy({ RailDay(date, direction, it.first) }, { it.second })
            .mapValues { OnlineScheduleEntry(it.value, Instant.MAX, true, fullDay = true) }
        return SrbijaVozSchedule.trainsForFeed(entries, date, direction,
            date.atStartOfDay(BELGRADE_ZONE).toInstant())
    }

    private fun leg(date: LocalDate, number: String, departure: String, arrival: String) =
        TrainLeg(number, "Re", date.atTransitTime(LocalTime.parse(departure)), date.atTransitTime(LocalTime.parse(arrival)))

    private fun seconds(hour: Int, minute: Int) = hour * 3600 + minute * 60

    private fun File.hash(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        inputStream().buffered().use { input ->
            val buffer = ByteArray(32 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().hex()
    }
}
