package com.vyalov.slobodnavoznja

import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate

internal interface ScheduleCodec<T> {
    fun encode(snapshot: ScheduleSnapshot<T>): String
    fun decode(text: String): ScheduleSnapshot<T>
}

internal object ScheduleJson {
    private const val BUS_SCHEMA = 2

    val rail: ScheduleCodec<RailSchedule> = codec(
        encode = { schedule -> array(schedule.editions, ::railEdition) },
        decode = { _, editions ->
            RailSchedule(editions.read(::readRailEdition)).also { require(it.newest != null) }
        }
    )

    val bus: ScheduleCodec<BusTimetable> = codec(
        schema = BUS_SCHEMA,
        encode = { schedule -> array(schedule.editions, ::busEdition) },
        decode = { schema, editions ->
            BusTimetable(editions.read { readBusEdition(it, schema) }).also { require(it.newest != null) }
        }
    )

    private fun <T> codec(
        schema: Int = 1,
        encode: (T) -> JSONArray,
        decode: (Int, JSONArray) -> T
    ): ScheduleCodec<T> = object : ScheduleCodec<T> {
        override fun encode(snapshot: ScheduleSnapshot<T>): String = JSONObject()
            .put("schema", schema)
            .put("sha256", snapshot.sha256)
            .put("updatedAt", snapshot.updatedAt.toString())
            .put("etag", snapshot.validators.etag)
            .put("lastModified", snapshot.validators.lastModified)
            .put("editions", encode(snapshot.schedule))
            .toString()

        override fun decode(text: String): ScheduleSnapshot<T> {
            val json = JSONObject(text)
            val version = json.getInt("schema")
            require(version in 1..schema) { "Nepoznata verzija podataka" }
            return ScheduleSnapshot(decode(version, json.getJSONArray("editions")), json.getString("sha256"),
                HttpValidators(json.optionalString("etag"), json.optionalString("lastModified")),
                Instant.parse(json.getString("updatedAt")))
        }
    }

    private fun railEdition(edition: RailEdition): JSONObject = JSONObject()
        .putRange(edition.validity)
        .put("revisionAt", edition.revisionAt?.toString())
        .put("sha256", edition.sha256)
        .put("trips", array(edition.trips) { trip ->
            JSONObject()
                .put("direction", trip.direction.name)
                .put("number", trip.number)
                .put("category", trip.category)
                .put("belgrade", trip.belgrade.toArray())
                .put("stations", JSONObject().apply {
                    trip.stations.forEach { (station, time) -> put(station.name, time.toArray()) }
                })
                .put("rule", rule(trip.rule))
        })

    private fun readRailEdition(json: JSONObject): RailEdition {
        val trips = json.getJSONArray("trips").read { row ->
            val stations = row.getJSONObject("stations")
            TrainTrip(TravelDirection.valueOf(row.getString("direction")), row.getString("number"),
                row.getString("category"), row.getJSONArray("belgrade").readClock(),
                Station.entries.mapNotNull { station ->
                    stations.optJSONArray(station.name)?.let { station to it.readClock() }
                }.toMap(), readRule(row.getJSONObject("rule")))
        }
        require(trips.isNotEmpty())
        return RailEdition(json.readRange(), json.optionalString("revisionAt")?.let(Instant::parse),
            json.getString("sha256"), trips)
    }

    private fun busEdition(edition: BusSchedule): JSONObject = JSONObject()
        .putRange(edition.validity)
        .put("services", JSONObject().apply {
            edition.services.forEach { (id, service) ->
                put(id, JSONObject().apply {
                    service.validity?.let { putRange(it) }
                    put("days", array(service.days) { it.name })
                    put("exceptions", JSONObject().apply {
                        service.exceptions.forEach { (date, active) -> put(date.toString(), active) }
                    })
                })
            }
        })
        .put("trips", array(edition.trips) { trip ->
            JSONArray().put(trip.id).put(trip.line.name).put(trip.towardsStation).put(trip.serviceId)
                .put(trip.departureSeconds).put(trip.stopName).put(trip.stationStopName)
        })

    private fun readBusEdition(json: JSONObject, schema: Int): BusSchedule {
        val services = json.getJSONObject("services")
        val trips = json.getJSONArray("trips")
        val calendar = services.keys().asSequence().associateWith { serviceId ->
            val row = services.getJSONObject(serviceId)
            val exceptions = row.getJSONObject("exceptions")
            BusService(row.takeIf { it.has("start") }?.readRange(), row.readDays("days"),
                exceptions.keys().asSequence().associate { LocalDate.parse(it) to exceptions.getBoolean(it) })
        }
        val departures = List(trips.length()) { index ->
            val row = trips.getJSONArray(index)
            val trip = BusTrip(row.getString(0), BusLine.valueOf(row.getString(1)), row.getBoolean(2),
                row.getString(3), row.getInt(4), row.getString(5), row.getString(6))
            if (schema == 1) legacyBusTrip(trip) else trip
        }
        require(departures.isNotEmpty() && departures.all { it.serviceId in calendar })
        return BusSchedule(json.readRange(), calendar, departures)
    }

    private fun legacyBusTrip(trip: BusTrip): BusTrip {
        if (trip.towardsStation) return trip
        // Version 1 saved the railway stop times. The legacy GTFS offsets from Okretnica
        // were constant for these routes. New imports read the terminal times directly.
        val secondsAfterTerminal = when (trip.line) {
            BusLine.Three -> 120
            BusLine.Nine -> 60
            else -> return trip
        }
        return trip.copy(departureSeconds = trip.departureSeconds - secondsAfterTerminal,
            stopName = "Petrovaradin-Okretnica")
    }

    private fun rule(rule: TrainRule): JSONObject = JSONObject()
        .put("excludedDays", array(rule.excludedDays) { it.name })
        .put("stateHolidays", rule.excludesStateHolidays)
        .put("beforeStateHolidays", rule.excludesBeforeStateHolidays)
        .put("religiousHolidays", rule.excludesReligiousHolidays)
        .put("startsOn", rule.startsOn?.toString())
        .put("endsOn", rule.endsOn?.toString())
        .put("onlyDays", array(rule.onlyDays) { it.name })
        .put("onlyDates", array(rule.onlyDates) { it.toString() })
        .put("excludedDates", array(rule.excludedDates) { it.toString() })

    private fun readRule(json: JSONObject): TrainRule = TrainRule(
        excludedDays = json.readDays("excludedDays"),
        excludesStateHolidays = json.getBoolean("stateHolidays"),
        excludesBeforeStateHolidays = json.getBoolean("beforeStateHolidays"),
        startsOn = json.optionalString("startsOn")?.let(LocalDate::parse),
        endsOn = json.optionalString("endsOn")?.let(LocalDate::parse),
        excludesReligiousHolidays = json.getBoolean("religiousHolidays"),
        onlyDays = json.readDays("onlyDays"),
        excludedDates = json.readDates("excludedDates"),
        onlyDates = json.readDates("onlyDates")
    )

    private fun StopClock.toArray() = JSONArray().put(arrival ?: JSONObject.NULL).put(departure ?: JSONObject.NULL)

    private fun JSONArray.readClock() = StopClock(
        if (isNull(0)) null else getInt(0), if (isNull(1)) null else getInt(1)
    )

    private fun JSONObject.readDays(key: String): Set<DayOfWeek> = getJSONArray(key).let { values ->
        List(values.length()) { DayOfWeek.valueOf(values.getString(it)) }.toSet()
    }

    private fun JSONObject.readDates(key: String): Set<LocalDate> = getJSONArray(key).let { values ->
        List(values.length()) { LocalDate.parse(values.getString(it)) }.toSet()
    }

    private fun JSONObject.optionalString(key: String): String? = if (isNull(key)) null else getString(key)

    private fun JSONObject.putRange(range: DateRange) = put("start", range.start.toString())
        .put("end", range.end.toString())

    private fun JSONObject.readRange() = DateRange(LocalDate.parse(getString("start")),
        LocalDate.parse(getString("end")))

    private fun <T> array(values: Iterable<T>, item: (T) -> Any): JSONArray =
        JSONArray().apply { values.forEach { put(item(it)) } }

    private fun <T> JSONArray.read(item: (JSONObject) -> T): List<T> =
        List(length()) { item(getJSONObject(it)) }
}
