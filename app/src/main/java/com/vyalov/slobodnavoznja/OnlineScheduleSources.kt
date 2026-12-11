package com.vyalov.slobodnavoznja

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

internal interface ScheduleDayKey {
    val date: LocalDate
    val id: String
}

internal interface ScheduleEndpoint<K : ScheduleDayKey, V> {
    val partialOnServiceDay: Boolean get() = false
    fun fetch(key: K): V?
    fun decodeKey(id: String): K
    fun encode(value: V): JSONArray
    fun decode(value: JSONArray): V
    fun combine(key: K, previous: V?, received: V, requestedAt: Instant): V = received
}

internal data class RailDay(
    override val date: LocalDate,
    val direction: TravelDirection,
    val station: Station
) : ScheduleDayKey {
    override val id: String get() = "$date/${direction.name}/${station.name}"
    private val stationId: Int get() = when (station) {
        Station.Petrovaradin -> 16807
        Station.Tps -> 24402
    }
    val origin: Int get() = if (direction == TravelDirection.FromBelgrade) 16052 else stationId
    val destination: Int get() = if (direction == TravelDirection.FromBelgrade) stationId else 16052
}

internal data class TrainLeg(
    val number: String,
    val category: String,
    val departure: Instant,
    val arrival: Instant
)

internal object SrbijaVozSchedule : ScheduleEndpoint<RailDay, List<TrainLeg>> {
    override val partialOnServiceDay = true

    fun days(date: LocalDate, direction: TravelDirection): List<RailDay> =
        Station.entries.map { RailDay(date, direction, it) }

    fun nextComparableDate(today: LocalDate): LocalDate = DayChoice.forDate(today).dateFrom(today.plusDays(1))

    fun prefetchDays(today: LocalDate, direction: TravelDirection): List<RailDay> =
        nextComparableDate(today).let { date ->
            days(date, direction) + TravelDirection.entries.filter { it != direction }.flatMap { days(date, it) }
        }

    fun initialDays(today: LocalDate): List<RailDay> = DayChoice.entries
        .map { it.dateFrom(today.plusDays(1)) }.sorted()
        .flatMap { date -> TravelDirection.entries.flatMap { days(date, it) } }

    override fun fetch(key: RailDay): List<TrainLeg>? {
        val date = key.date
        val query = "stanicaod=${key.origin}&stanicado=${key.destination}" +
            "&datum=${date.year}-${date.monthValue}-${date.dayOfMonth}&brojputnika=1&razred=2"
        val response = readScheduleResponse(
            "https://webapi1.srbvoz.rs/eKarta/api/listavozova/ListaVozova_Web?$query"
        )
        return parse(key, response as JSONArray).takeIf { it.isNotEmpty() }
    }

    fun parse(key: RailDay, rows: JSONArray): List<TrainLeg> = List(rows.length()) { index ->
        val row = rows.getJSONObject(index)
        require(row.getInt("odsifra") == key.origin && row.getInt("dosifra") == key.destination)
        val departure = key.date.atTransitTime(LocalTime.parse(row.getString("vremep")))
        val arrivalDate = LocalDate.parse(row.getString("datum_dolaska").take(10))
        val arrival = arrivalDate.atTransitTime(LocalTime.parse(row.getString("vremed")))
        require(arrival >= departure && arrivalDate <= key.date.plusDays(1))
        TrainLeg(row.getString("brvoz"), row.getString("rangs"), departure, arrival)
    }.distinct()

    override fun combine(
        key: RailDay,
        previous: List<TrainLeg>?,
        received: List<TrainLeg>,
        requestedAt: Instant
    ): List<TrainLeg> {
        if (key.date != requestedAt.transitDate()) return received
        val newNumbers = received.mapTo(mutableSetOf()) { it.number }
        return (previous.orEmpty().filter {
            it.departure < requestedAt && it.number !in newNumbers
        } + received).sortedBy { it.departure }
    }

    fun trains(entries: Map<RailDay, OnlineScheduleEntry<List<TrainLeg>>>, date: LocalDate,
               direction: TravelDirection): List<ScheduledTrain> {
        val outbound = direction == TravelDirection.FromBelgrade
        return days(date, direction).flatMap { key ->
            entries[key]?.value.orEmpty().map { key.station to it }
        }.groupBy { (_, leg) -> leg.number to if (outbound) leg.departure else leg.arrival }
            .map { (identity, legs) ->
                val (number, belgradeTime) = identity
                val stations = legs.associate { (station, leg) -> station to if (outbound) leg.arrival else leg.departure }
                val trip = TrainTrip(direction, number, legs.first().second.category, StopClock(null, null), emptyMap())
                ScheduledTrain(trip, belgradeTime.transitDate(), belgradeTime, stations)
            }.sortedWith(compareBy(ScheduledTrain::feedTime, ScheduledTrain::key))
    }

    fun trainsForFeed(entries: Map<RailDay, OnlineScheduleEntry<List<TrainLeg>>>, date: LocalDate,
                      direction: TravelDirection, now: Instant): List<ScheduledTrain> {
        val confirmed = trains(entries, date, direction)
        if (date != now.transitDate()) return confirmed
        val outbound = direction == TravelDirection.FromBelgrade
        val missingStations = days(date, direction).filter { entries[it]?.fullDay != true }.map { it.station }.toSet()
        if (missingStations.isEmpty()) return confirmed

        val sourceDate = nextComparableDate(date)
        val fullSource = days(sourceDate, direction).mapNotNull { key ->
            entries[key]?.takeIf { it.fullDay }?.let { key to it }
        }.toMap()
        val confirmedNumbers = confirmed.mapTo(mutableSetOf()) { it.trip.number }
        fun Instant.onToday(): Instant {
            val local = atZone(BELGRADE_ZONE)
            val dayOffset = ChronoUnit.DAYS.between(sourceDate, local.toLocalDate())
            return date.plusDays(dayOffset).atTransitTime(local.toLocalTime())
        }

        val past = trains(fullSource, sourceDate, direction)
            .filter { it.trip.number !in confirmedNumbers }
            .mapNotNull { train ->
                val belgradeTime = train.belgradeTime.onToday()
                val stations = train.stationTimes.mapValues { (_, time) -> time.onToday() }
                    .filterValues { time ->
                        if (outbound) time >= belgradeTime else time <= belgradeTime
                    }
                if (stations.isEmpty()) return@mapNotNull null
                val lastDeparture = if (outbound) belgradeTime else stations.values.max()
                if (lastDeparture >= now) return@mapNotNull null
                val missingTimes = stations.filterKeys { it in missingStations }
                if (missingTimes.isEmpty()) null else train.copy(serviceDate = belgradeTime.transitDate(),
                    belgradeTime = belgradeTime, stationTimes = missingTimes, fromComparableDay = true)
            }.distinctBy { it.trip.number }
        return (confirmed + past).sortedWith(compareBy(ScheduledTrain::feedTime, ScheduledTrain::key))
    }

    override fun decodeKey(id: String): RailDay {
        val (date, direction, station) = id.split('/')
        return RailDay(LocalDate.parse(date), TravelDirection.valueOf(direction), Station.valueOf(station))
    }

    override fun encode(value: List<TrainLeg>): JSONArray = JSONArray().apply {
        value.forEach { leg ->
            put(JSONArray().put(leg.number).put(leg.category).put(leg.departure.toString()).put(leg.arrival.toString()))
        }
    }

    override fun decode(value: JSONArray): List<TrainLeg> = List(value.length()) { index ->
        val row = value.getJSONArray(index)
        TrainLeg(row.getString(0), row.getString(1), Instant.parse(row.getString(2)), Instant.parse(row.getString(3)))
    }
}

internal data class BusDay(override val date: LocalDate, val line: BusLine, val towardsStation: Boolean) :
    ScheduleDayKey {
    val usesJgspSunday: Boolean get() = line == BusLine.Three && date.dayOfWeek == DayOfWeek.SUNDAY
    override val id: String get() = "$date/${line.name}/$towardsStation" + if (usesJgspSunday) "/jgsp" else ""
    val routeId: String get() = when (line) {
        BusLine.Three -> if (towardsStation) "21471" else "21476"
        BusLine.Four -> if (towardsStation) "21440" else "21439"
        BusLine.Nine -> if (towardsStation) "21486" else "21487"
        BusLine.Alibegovac -> if (towardsStation) "21488" else "21489"
    }
}

internal object NSmartSchedule : ScheduleEndpoint<BusDay, List<BusTrip>> {
    override fun fetch(key: BusDay): List<BusTrip>? {
        if (key.usesJgspSunday) return JgspSundaySchedule.fetch(key)
        val form = "chosen_day=${key.date}&chosen_time=0000&time=0&line_id=${key.routeId}" +
            "&update_clicked=true&direction=0"
        val response = readScheduleResponse("https://online.nsmart.rs/sr/DisplayLines/manipulate_time", form)
        return parse(key, response as JSONObject).takeIf { it.isNotEmpty() }
    }

    fun parse(key: BusDay, response: JSONObject): List<BusTrip> {
        val data = response.getJSONObject("data")
        val results = data.optJSONArray("results") ?: return emptyList()
        if (results.length() == 0) return emptyList()
        val stops = List(results.length(), results::getJSONObject)
        val pattern = GtfsImporter.patterns.getValue(key.line)
        val first = if (key.towardsStation) pattern.inboundStart else pattern.outboundStart
        val last = if (key.towardsStation) pattern.inboundEnd else pattern.outboundEnd
        val station = if (key.towardsStation) pattern.inboundStop else pattern.outboundStop
        require(stops.first().getString("station_id") == first && stops.last().getString("station_id") == last)
        val departureId = if (key.towardsStation || first == GtfsImporter.PETROVARADIN_TERMINUS_ID) first else station
        val departureStop = stops.single { it.getString("station_id") == departureId }
        val stationStop = stops.single { it.getString("station_id") == station }
        val departures = departureStop.getJSONArray("departure_time")
        val stationTimes = stationStop.getJSONArray("departure_time")
        require(departures.length() == stationTimes.length())
        val departureName = departureStop.getString("station_name")
        val stationName = stationStop.getString("station_name")
        val occurrences = mutableMapOf<String, Int>()
        return (0 until departures.length()).map { index ->
            val clock = LocalTime.parse(departures.getString(index))
            LocalTime.parse(stationTimes.getString(index))
            val hhmm = clock.toString().replace(":", "")
            val occurrence = (occurrences[hhmm] ?: 0) + 1
            occurrences[hhmm] = occurrence
            val id = "${key.routeId}_$hhmm" + if (occurrence == 1) "" else "_$occurrence"
            BusTrip(id, key.line, key.towardsStation, "", clock.toSecondOfDay(), departureName, stationName)
        }
    }

    override fun decodeKey(id: String): BusDay {
        val (date, line, toward) = id.split('/')
        // Cached NSmart responses for line 3 on Sunday include Saturday departures.
        return BusDay(LocalDate.parse(date), BusLine.valueOf(line), toward.toBooleanStrict()).also {
            require(it.id == id)
        }
    }

    override fun encode(value: List<BusTrip>): JSONArray = JSONArray().apply {
        value.forEach { trip ->
            put(JSONArray().put(trip.id).put(trip.line.name).put(trip.towardsStation)
                .put(trip.departureSeconds).put(trip.stopName).put(trip.stationStopName))
        }
    }

    override fun decode(value: JSONArray): List<BusTrip> = List(value.length()) { index ->
        val row = value.getJSONArray(index)
        BusTrip(row.getString(0), BusLine.valueOf(row.getString(1)), row.getBoolean(2), "",
            row.getInt(3), row.getString(4), row.getString(5))
    }
}

internal class ScheduleRateLimit(val until: Instant) : IOException("Schedule rate limit until $until")

internal fun retryDeadline(now: Instant, retryAfter: String?, error: JSONObject?): Instant {
    val seconds = error?.optLong("retryAfterSeconds", -1)?.takeIf { it >= 0 }
        ?: retryAfter?.trim()?.toLongOrNull()?.takeIf { it >= 0 }
    val headerDate = retryAfter?.let {
        runCatching { ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant() }.getOrNull()
    }
    return seconds?.let { runCatching { now.plusSeconds(it) }.getOrNull() }
        ?: headerDate?.let { maxOf(it, now) } ?: now.plusSeconds(3600)
}

private fun readScheduleResponse(url: String, form: String? = null): Any =
    readScheduleResponse(url, form, "application/json, text/javascript, */*; q=0.01") { body ->
        runCatching { JSONTokener(body).nextValue() }.getOrNull()
    }

internal fun readScheduleHtml(url: String): String = readScheduleResponse(url, null, "text/html") { it }

private fun <T : Any> readScheduleResponse(url: String, form: String?, accept: String, decode: (String) -> T?): T {
    val connection = URL(url).openConnection() as HttpURLConnection
    try {
        connection.connectTimeout = 12_000
        connection.readTimeout = 18_000
        connection.instanceFollowRedirects = false
        connection.setRequestProperty("Accept", accept)
        if (form != null) {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            connection.setRequestProperty("X-Requested-With", "XMLHttpRequest")
            connection.outputStream.use { it.write(form.toByteArray(Charsets.UTF_8)) }
        }
        val status = connection.responseCode
        val body = (if (status in 200..299) connection.inputStream else connection.errorStream)?.use { input ->
            val bytes = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count == -1) break
                require(bytes.size() + count <= 2_000_000) { "Schedule response is too large" }
                bytes.write(buffer, 0, count)
            }
            bytes.toString("UTF-8")
        }.orEmpty()
        val payload = decode(body)
        val error = payload as? JSONObject
        if (status == 429 || error?.optString("code") == "RATE_LIMIT_EXCEEDED") {
            throw ScheduleRateLimit(retryDeadline(Instant.now(), connection.getHeaderField("Retry-After"), error))
        }
        if (status != 200) throw IOException("HTTP $status")
        return requireNotNull(payload) { "Invalid schedule response" }
    } finally {
        connection.disconnect()
    }
}
