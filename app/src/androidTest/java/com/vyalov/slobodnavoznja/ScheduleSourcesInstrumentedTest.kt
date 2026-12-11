package com.vyalov.slobodnavoznja

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
    private val testAssets = InstrumentationRegistry.getInstrumentation().context.assets

    @Test
    fun bundledSchedulesWorkOfflineInBothDirections() {
        val rail = testAssets.open("pdf-rail-schedule.json").bufferedReader().use {
            ScheduleJson.rail.decode(it.readText())
        }
        val bus = context.assets.open("bus-schedule.json").bufferedReader().use {
            ScheduleJson.bus.decode(it.readText())
        }
        assertTrue(rail.schedule.editions.all { it.sha256.isNotBlank() })
        val friday = LocalDate.parse("2026-11-27")
        val start = friday.atTransitTime(LocalTime.of(6, 0))
        val end = friday.atTransitTime(LocalTime.of(23, 59))
        val trains = TrainScheduleService(rail.schedule)
        val buses = BusScheduleService(bus.schedule)
        val outbound = trains.trains(TravelDirection.FromBelgrade, start, false, emptyMap())
        val inbound = trains.trains(TravelDirection.ToBelgrade, start, false, emptyMap())
        assertTrue(outbound.any { train ->
            train.stationTimes.any { (station, arrival) ->
                ConnectionCalculator.fromTrain(station, arrival, 0, start, buses.departures(start, end, false))
                    .primary.isNotEmpty()
            }
        })
        assertTrue(inbound.any { train ->
            train.stationTimes.any { (station, departure) ->
                ConnectionCalculator.toTrain(station, departure, buses.departures(start, end, true))
                    .primary.isNotEmpty()
            }
        })
    }

    @Test
    fun saturdayTransferFromBelgradeUsesPetrovaradinTerminus() {
        val rail = testAssets.open("pdf-rail-schedule.json").bufferedReader().use {
            ScheduleJson.rail.decode(it.readText())
        }
        val bus = context.assets.open("bus-schedule.json").bufferedReader().use {
            ScheduleJson.bus.decode(it.readText())
        }
        val saturday = LocalDate.parse("2026-12-05")
        val start = saturday.atTransitTime(LocalTime.MIDNIGHT)
        val end = saturday.atTransitTime(LocalTime.MAX)
        val train = TrainScheduleService(rail.schedule).trainsOnDay(TravelDirection.FromBelgrade, saturday)
            .single { it.trip.number == "32412" }
        val departures = BusScheduleService(bus.schedule).departures(start, end, towardsStation = false)
        val connections = ConnectionCalculator.forTrain(train, departures, start, start)
            .getValue(Station.Petrovaradin)
        val lineThree = connections.primary.single { it.bus.trip.line == BusLine.Three }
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
        val codec = ScheduleJson.bus
        val migrated = codec.decode(legacy)
        val trips = migrated.schedule.editions.single().trips
        assertEquals(listOf(seconds(18, 38), seconds(18, 39)), trips.map { it.departureSeconds })
        assertTrue(trips.all { it.stopName == "Petrovaradin-Okretnica" && it.stationStopName == "Railway stop" })
        assertEquals(migrated, codec.decode(codec.encode(migrated)))
    }

    @Test
    fun bundledBusesRemainVisibleForAfternoonAndMorningTrains() {
        val rail = testAssets.open("pdf-rail-schedule.json").bufferedReader().use {
            ScheduleJson.rail.decode(it.readText())
        }
        val bus = context.assets.open("bus-schedule.json").bufferedReader().use {
            ScheduleJson.bus.decode(it.readText())
        }
        val friday = LocalDate.parse("2026-12-04")
        val start = friday.minusDays(1).atTransitTime(LocalTime.MIDNIGHT)
        val end = friday.atTransitTime(LocalTime.MAX)
        val trains = TrainScheduleService(rail.schedule).trainsOnDay(TravelDirection.ToBelgrade, friday)
        val buses = BusScheduleService(bus.schedule).departures(start, end, towardsStation = true)

        fun connections(number: String, time: String): Map<Station, StationConnections> =
            ConnectionCalculator.forTrain(trains.single { it.trip.number == number }, buses, start,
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
    fun importsSourceDownloadsAndWritesVerifiedSnapshots() {
        val dir = context.cacheDir
        val pdf = File(dir, "srbijavoz-fixture.pdf")
        val zip = File(dir, "jgsp-fixture.zip")
        assumeTrue("Source files can be supplied via adb run-as into cache/", pdf.isFile && zip.isFile)
        PDFBoxResourceLoader.init(InstrumentationRegistry.getInstrumentation().context)
        val railHeaders = HttpValidators("\"089592ffd61dd1:0\"", "Thu, 22 Oct 2026 08:13:14 GMT")
        val busHeaders = HttpValidators("\"2a675f3bb5f4d4d059ba71a3b78e197b\"", "Thu, 26 Nov 2026 23:20:50 GMT")
        val importedAt = Instant.parse("2026-11-27T13:46:34Z")
        val railHash = pdf.hash()
        val busHash = zip.hash()
        assertEquals("9010f892d5eb7f31badfa4798df303a8268671a70ebeac226cc2cef8a000829b", railHash)
        assertEquals("a445c5c0b316866b314edbea8cfdf5c22c975bae4364b4cb7fab40b9e742790b", busHash)
        val rail = RailPdfImporter.read(pdf, railHash, railHeaders.modifiedAt)
        val bus = GtfsImporter.read(zip)

        fun train(number: String) = rail.trips.single { it.number == number }
        assertEquals(DateRange(LocalDate.parse("2026-10-19"), LocalDate.parse("2026-12-12")), rail.validity)
        assertEquals(seconds(5, 54), train("12540").belgrade.departure)
        assertEquals(seconds(6, 41), train("12540").stations.getValue(Station.Tps).arrival)
        assertEquals(seconds(6, 42), train("12540").stations.getValue(Station.Tps).departure)
        assertEquals(seconds(6, 37), train("12541").stations.getValue(Station.Tps).arrival)
        assertEquals(seconds(6, 38), train("12541").stations.getValue(Station.Tps).departure)
        assertFalse(Station.Petrovaradin in train("12640").stations)
        assertEquals(seconds(24, 31), train("32420").stations.getValue(Station.Tps).arrival)
        assertEquals(seconds(24, 45), train("32421").belgrade.arrival)
        assertTrue(train("12640").rule.runsOn(LocalDate.parse("2026-11-27")))
        assertFalse(train("12640").rule.runsOn(LocalDate.parse("2026-11-28")))
        assertFalse(train("12640").rule.runsOn(LocalDate.parse("2026-11-29")))
        assertEquals(mapOf(TravelDirection.FromBelgrade to 39, TravelDirection.ToBelgrade to 39),
            rail.trips.groupingBy { it.direction }.eachCount())
        assertEquals(DateRange(LocalDate.parse("2026-11-26"), LocalDate.parse("2026-12-10")), bus.validity)
        assertEquals(865, bus.trips.size)
        assertTrue(bus.trips.any { it.line == BusLine.Alibegovac && !it.towardsStation })
        assertTrue(bus.trips.any { it.line == BusLine.Alibegovac && it.towardsStation })

        val railSnapshot = ScheduleSnapshot(RailSchedule(listOf(rail)), railHash, railHeaders, importedAt)
        val busSnapshot = ScheduleSnapshot(BusTimetable(listOf(bus)), busHash, busHeaders, importedAt)
        val railText = ScheduleJson.rail.encode(railSnapshot)
        val busText = ScheduleJson.bus.encode(busSnapshot)
        assertEquals(railSnapshot, ScheduleJson.rail.decode(railText))
        assertEquals(busSnapshot, ScheduleJson.bus.decode(busText))
        val bundledBus = context.assets.open("bus-schedule.json").bufferedReader().use {
            ScheduleJson.bus.decode(it.readText())
        }
        assertEquals(busSnapshot, bundledBus)
        assertNotNull(rail.revisionAt)
        File(dir, "rail-schedule.json").writeText(railText)
        File(dir, "bus-schedule.json").writeText(busText)
    }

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
