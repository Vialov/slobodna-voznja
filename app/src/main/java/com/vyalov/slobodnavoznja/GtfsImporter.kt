package com.vyalov.slobodnavoznja

import java.io.BufferedReader
import java.io.File
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.zip.ZipFile

internal object GtfsImporter {
    fun read(file: File): BusSchedule = ZipFile(file).use { zip ->
        val stops = mutableMapOf<String, String>()
        zip.rows("stops.txt", "stop_id", "stop_name") { row ->
            stops[row["stop_id"]] = row["stop_name"]
        }

        val routes = mutableMapOf<String, String>()
        zip.rows("routes.txt", "route_id", "route_short_name", "route_type") { row ->
            val shortName = row["route_short_name"].trim().uppercase(Locale.ROOT)
            if (row["route_type"] == "3" && shortName in setOf("3", "4", "9", "9A")) {
                routes[row["route_id"]] = shortName
            }
        }

        val trips = mutableMapOf<String, RouteTrip>()
        zip.rows("trips.txt", "trip_id", "route_id", "service_id") { row ->
            routes[row["route_id"]]?.let { trips[row["trip_id"]] = RouteTrip(it, row["service_id"]) }
        }

        val timesByTrip = mutableMapOf<String, MutableList<GtfsStopTime>>()
        zip.rows("stop_times.txt", "trip_id", "stop_sequence", "stop_id", "departure_time") { row ->
            val tripId = row["trip_id"]
            if (tripId in trips) {
                timesByTrip.getOrPut(tripId, ::mutableListOf).add(
                    GtfsStopTime(row["stop_sequence"].toInt(), row["stop_id"],
                        row["departure_time"].takeIf(String::isNotBlank)?.let(::parseGtfsTime),
                        row["pickup_type"] in setOf("", "0"), row["drop_off_type"] in setOf("", "0"))
                )
            }
        }

        val departures = trips.mapNotNull { (id, trip) ->
            val times = timesByTrip[id].orEmpty().sortedBy { it.sequence }
            classify(id, trip, times, stops)
        }
        require(departures.map { it.line to it.towardsStation }.toSet().size == BusLine.entries.size * 2) {
            "Nedostaju potvrđeni smerovi gradskih linija"
        }

        val calendars = mutableMapOf<String, BusService>()
        val serviceIds = departures.map { it.serviceId }.toSet()
        val days = DayOfWeek.entries.associateWith { it.name.lowercase(Locale.ROOT) }
        if (zip.getEntry("calendar.txt") != null) {
            val headers = (listOf("service_id", "start_date", "end_date") + days.values).toTypedArray()
            zip.rows("calendar.txt", *headers) { row ->
                val id = row["service_id"]
                if (id in serviceIds) {
                    val active = days.filterValues { field ->
                        val flag = row[field]
                        require(flag == "1" || flag == "0")
                        flag == "1"
                    }.keys
                    calendars[id] = BusService(DateRange(gtfsDate(row["start_date"]), gtfsDate(row["end_date"])),
                        active, emptyMap())
                }
            }
        }

        val exceptions = mutableMapOf<String, MutableMap<LocalDate, Boolean>>()
        if (zip.getEntry("calendar_dates.txt") != null) {
            zip.rows("calendar_dates.txt", "service_id", "date", "exception_type") { row ->
                val id = row["service_id"]
                if (id in serviceIds) {
                    val flag = row["exception_type"]
                    require(flag in setOf("1", "2"))
                    val serviceExceptions = exceptions.getOrPut(id, ::mutableMapOf)
                    val previous = serviceExceptions.put(gtfsDate(row["date"]), flag == "1")
                    require(previous == null || previous == (flag == "1")) { "Sukob u GTFS kalendaru" }
                }
            }
        }
        val services = serviceIds.associateWith { id ->
            val calendar = calendars[id]
            val overrides = exceptions[id]
            require(calendar != null || overrides != null) { "Nedostaje GTFS kalendar za $id" }
            BusService(calendar?.validity, calendar?.days.orEmpty(), overrides.orEmpty())
        }
        val starts = services.values.flatMap { service ->
            listOfNotNull(service.validity?.start?.takeIf { service.days.isNotEmpty() }) +
                service.exceptions.filterValues { it }.keys
        }
        val ends = services.values.flatMap { service ->
            listOfNotNull(service.validity?.end?.takeIf { service.days.isNotEmpty() }) +
                service.exceptions.filterValues { it }.keys
        }
        require(starts.isNotEmpty()) { "GTFS nema aktivnih polazaka" }
        var start = starts.min()
        var end = ends.max()
        if (zip.getEntry("feed_info.txt") != null) {
            zip.rows("feed_info.txt") { row ->
                row["feed_start_date"].takeIf(String::isNotBlank)?.let { start = maxOf(start, gtfsDate(it)) }
                row["feed_end_date"].takeIf(String::isNotBlank)?.let { end = minOf(end, gtfsDate(it)) }
            }
        }
        val validity = DateRange(start, end)
        require(validity.end.toEpochDay() - validity.start.toEpochDay() <= 740) { "Nevažeći GTFS period" }
        val activeServices = services.filterValues { service ->
            generateSequence(start) { date -> date.plusDays(1).takeIf { it <= end } }.any(service::runsOn)
        }.keys
        val activeTrips = departures.filter { it.serviceId in activeServices }
        require(activeTrips.map { it.line to it.towardsStation }.toSet().size == BusLine.entries.size * 2) {
            "Nedostaju aktivni polasci gradskih linija"
        }
        BusSchedule(validity, services.filterKeys { it in activeServices }, activeTrips)
    }

    private fun classify(
        id: String,
        trip: RouteTrip,
        times: List<GtfsStopTime>,
        stops: Map<String, String>
    ): BusTrip? {
        val first = times.firstOrNull() ?: return null
        val last = times.last()
        val line = when (trip.shortName) {
            "3" -> BusLine.Three
            "4" -> BusLine.Four
            else -> {
                if (times.any { it.id == "12591" }) BusLine.Alibegovac
                else if (trip.shortName == "9") BusLine.Nine else return null
            }
        }
        val pattern = patterns.getValue(line)
        val towardsStation = when (first.id to last.id) {
            pattern.inboundStart to pattern.inboundEnd -> true
            pattern.outboundStart to pattern.outboundEnd -> false
            else -> return null
        }
        val stationStop = if (towardsStation) {
            times.drop(1).singleOrNull { it.id == pattern.inboundStop && it.dropOff }
        } else {
            times.dropLast(1).singleOrNull { it.id == pattern.outboundStop && it.pickup }
        } ?: return null
        val departureStop = when {
            towardsStation -> first.takeIf { it.pickup }
            first.id == PETROVARADIN_TERMINUS_ID -> first
            else -> stationStop
        } ?: return null
        val departure = departureStop.departureSeconds ?: return null
        val stopName = stops[departureStop.id]?.takeIf(String::isNotBlank) ?: return null
        val stationStopName = stops[stationStop.id]?.takeIf(String::isNotBlank) ?: return null
        return BusTrip(id, line, towardsStation, trip.serviceId, departure, stopName, stationStopName)
    }

    internal val patterns = mapOf(
        BusLine.Three to BusPattern("6536", PETROVARADIN_TERMINUS_ID, "6668",
            PETROVARADIN_TERMINUS_ID, "7361", "6470"),
        BusLine.Four to BusPattern("6937", "16639", "16639", "16640", "6937", "16640"),
        BusLine.Nine to BusPattern("13219", PETROVARADIN_TERMINUS_ID, "6668",
            PETROVARADIN_TERMINUS_ID, "13218", "6470"),
        BusLine.Alibegovac to BusPattern("13219", "12591", "6918", "12591", "13218", "6936")
    )

    internal const val PETROVARADIN_TERMINUS_ID = "6475"

    internal data class BusPattern(
        val inboundStart: String, val inboundEnd: String, val inboundStop: String,
        val outboundStart: String, val outboundEnd: String, val outboundStop: String
    )

    private data class RouteTrip(val shortName: String, val serviceId: String)

    private data class GtfsStopTime(
        val sequence: Int, val id: String, val departureSeconds: Int?, val pickup: Boolean, val dropOff: Boolean
    )

    private fun gtfsDate(raw: String): LocalDate = LocalDate.parse(raw, DateTimeFormatter.BASIC_ISO_DATE)

    private fun parseGtfsTime(raw: String): Int {
        val values = raw.split(':').map(String::toInt)
        require(values.size == 3 && values[0] in 0..99 && values[1] in 0..59 && values[2] in 0..59)
        return values[0] * 3600 + values[1] * 60 + values[2]
    }

    private fun ZipFile.rows(name: String, vararg required: String, consume: (CsvRow) -> Unit) {
        val entry = getEntry(name) ?: error("GTFS nema $name")
        require(entry.size in 1..64_000_000) { "Nevažeća veličina $name" }
        getInputStream(entry).bufferedReader(Charsets.UTF_8).use { reader ->
            val columns = reader.csvRecord()?.mapIndexed { index, field -> field.removePrefix("\uFEFF") to index }
                ?.toMap() ?: error("Prazan $name")
            require(required.all(columns::containsKey)) { "Nedostaju GTFS kolone u $name" }
            while (true) {
                val record = reader.csvRecord() ?: break
                if (record.size == 1 && record.first().isBlank()) continue
                require(record.size == columns.size) { "Nevažeći GTFS red u $name" }
                consume(CsvRow(columns, record))
            }
        }
    }

    private class CsvRow(private val columns: Map<String, Int>, private val values: List<String>) {
        operator fun get(name: String): String = columns[name]?.let(values::get).orEmpty()
    }

    private fun BufferedReader.csvRecord(): List<String>? {
        var line = readLine() ?: return null
        val fields = mutableListOf<String>()
        val field = StringBuilder()
        var quoted = false
        var index = 0
        while (true) {
            while (index < line.length) {
                val character = line[index++]
                when {
                    quoted && character == '"' && line.getOrNull(index) == '"' -> {
                        index++
                        field.append('"')
                    }
                    character == '"' && (quoted || field.isEmpty()) -> quoted = !quoted
                    character == ',' && !quoted -> {
                        fields += field.toString()
                        field.clear()
                    }
                    else -> field.append(character)
                }
            }
            if (!quoted) break
            line = readLine() ?: error("Nezatvoreno GTFS polje")
            field.append('\n')
            index = 0
        }
        fields += field.toString()
        return fields
    }
}
