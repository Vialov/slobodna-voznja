package com.vyalov.slobodnavoznja

import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate

internal object BusScheduleJson {
    private const val SCHEMA = 2

    fun encode(snapshot: BusScheduleSnapshot): String = JSONObject()
        .put("schema", SCHEMA)
        .put("sha256", snapshot.sha256)
        .put("updatedAt", snapshot.updatedAt.toString())
        .put("etag", snapshot.validators.etag)
        .put("lastModified", snapshot.validators.lastModified)
        .put("editions", array(snapshot.schedule.editions, ::busEdition))
        .toString()

    fun decode(text: String): BusScheduleSnapshot {
        val json = JSONObject(text)
        val version = json.getInt("schema")
        require(version in 1..SCHEMA) { "Nepoznata verzija podataka" }
        val schedule = BusTimetable(json.getJSONArray("editions").read { readBusEdition(it, version) })
        require(schedule.editions.isNotEmpty())
        return BusScheduleSnapshot(schedule, json.getString("sha256"),
            HttpValidators(json.optionalString("etag"), json.optionalString("lastModified")),
            Instant.parse(json.getString("updatedAt")))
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

    private fun JSONObject.readDays(key: String): Set<DayOfWeek> = getJSONArray(key).let { values ->
        List(values.length()) { DayOfWeek.valueOf(values.getString(it)) }.toSet()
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
