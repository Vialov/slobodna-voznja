package com.vyalov.slobodnavoznja

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit

internal val BELGRADE_ZONE: ZoneId = ZoneId.of("Europe/Belgrade")
internal const val SECONDS_PER_DAY = 86_400

internal enum class TravelDirection(val label: String) {
    FromBelgrade("Beograd → Novi Sad"),
    ToBelgrade("Novi Sad → Beograd")
}

internal enum class Station(val label: String) {
    Petrovaradin("Petrovaradin"),
    Tps("TPS Novi Sad")
}

internal enum class BusLine(
    val label: String,
    val station: Station,
    val rideMinutes: Long,
    val shortWaitMinutes: LongRange
) {
    Three("3", Station.Petrovaradin, 40, 5L..7L),
    Four("4", Station.Tps, 40, 3L..5L),
    Nine("9", Station.Petrovaradin, 55, 5L..7L),
    Alibegovac("9 · ALI", Station.Petrovaradin, 55, 5L..7L)
}

internal enum class DayChoice(val label: String, private val days: Set<DayOfWeek>) {
    Weekday("Radni dan", DayOfWeek.entries.take(5).toSet()),
    Saturday("Subota", setOf(DayOfWeek.SATURDAY)),
    Sunday("Nedelja", setOf(DayOfWeek.SUNDAY));

    fun dateFrom(today: LocalDate): LocalDate =
        (0L..6L).map(today::plusDays).first { it.dayOfWeek in days }

    companion object {
        fun forDate(date: LocalDate): DayChoice = entries.first { date.dayOfWeek in it.days }
    }
}

internal data class DateRange(val start: LocalDate, val end: LocalDate) {
    init {
        require(start <= end)
    }

    operator fun contains(date: LocalDate): Boolean = date >= start && date <= end
}

internal data class TrainRule(
    val excludedDays: Set<DayOfWeek> = emptySet(),
    val excludesStateHolidays: Boolean = false,
    val excludesBeforeStateHolidays: Boolean = false,
    val startsOn: LocalDate? = null,
    val endsOn: LocalDate? = null,
    val excludesReligiousHolidays: Boolean = false,
    val onlyDays: Set<DayOfWeek> = emptySet(),
    val excludedDates: Set<LocalDate> = emptySet(),
    val onlyDates: Set<LocalDate> = emptySet()
) {
    fun runsOn(date: LocalDate): Boolean =
        (startsOn == null || date >= startsOn) &&
            (endsOn == null || date <= endsOn) &&
            (onlyDays.isEmpty() || date.dayOfWeek in onlyDays) &&
            date.dayOfWeek !in excludedDays &&
            date !in excludedDates &&
            (onlyDates.isEmpty() || date in onlyDates) &&
            !(excludesStateHolidays && SerbianHolidays.isStateHoliday(date)) &&
            !(excludesBeforeStateHolidays && SerbianHolidays.isStateHoliday(date.plusDays(1))) &&
            !(excludesReligiousHolidays && SerbianHolidays.isReligiousHoliday(date))
}

internal object SerbianHolidays {
    fun isStateHoliday(date: LocalDate): Boolean =
        date in stateHolidays(date.year) || date in stateHolidays(date.year - 1)

    private fun stateHolidays(year: Int): Set<LocalDate> {
        val holidays = listOf(1 to 1, 1 to 2, 2 to 15, 2 to 16, 5 to 1, 5 to 2, 11 to 11)
            .map { (month, day) -> LocalDate.of(year, month, day) }
        val observed = holidays.filter { it.dayOfWeek == DayOfWeek.SUNDAY }.map { sunday ->
            generateSequence(sunday.plusDays(1)) { it.plusDays(1) }
                .first { it.dayOfWeek.value <= 5 && it !in holidays && !isReligiousHoliday(it) }
        }
        return (holidays + observed).toSet()
    }

    fun isReligiousHoliday(date: LocalDate): Boolean {
        if (date.monthValue == 1 && date.dayOfMonth == 7) return true
        // Julian computus, followed by the Julian-to-Gregorian calendar offset.
        val year = date.year
        val epact = (19 * (year % 19) + 15) % 30
        val weekday = (2 * (year % 4) + 4 * (year % 7) - epact + 34) % 7
        val month = (epact + weekday + 114) / 31
        val day = (epact + weekday + 114) % 31 + 1
        val easter = LocalDate.of(year, month, day).plusDays((year / 100 - year / 400 - 2).toLong())
        return date >= easter.minusDays(2) && date <= easter.plusDays(1)
    }
}

internal data class StopClock(val arrival: Int?, val departure: Int?)

internal data class TrainTrip(
    val direction: TravelDirection,
    val number: String,
    val category: String,
    val belgrade: StopClock,
    val stations: Map<Station, StopClock>,
    val rule: TrainRule = TrainRule()
)

internal data class RailEdition(
    val validity: DateRange,
    val revisionAt: Instant?,
    val sha256: String,
    val trips: List<TrainTrip>
)

internal data class RailSchedule(val editions: List<RailEdition>) {
    val newest: RailEdition? get() = editions.maxByOrNull { it.validity.start }

    fun activeOn(date: LocalDate): RailEdition? = editions
        .filter { it.validity.start <= date }
        .maxByOrNull { it.validity.start }
        ?.takeIf { date in it.validity }

    fun accepting(edition: RailEdition): RailSchedule {
        val last = newest
        if (last != null) {
            require(edition.validity.start >= last.validity.start) { "Starije izdanje reda vožnje" }
            if (edition.validity.start == last.validity.start) {
                require(last.revisionAt != null && edition.revisionAt?.isAfter(last.revisionAt) == true) {
                    "Novije izdanje reda vožnje nije potvrđeno"
                }
            }
        }
        return RailSchedule(editions.filter { it.validity.start != edition.validity.start } + edition)
    }

    fun retainingFrom(date: LocalDate): RailSchedule = RailSchedule(editions.since(date) { it.validity.start })
}

internal data class BusService(
    val validity: DateRange?,
    val days: Set<DayOfWeek>,
    val exceptions: Map<LocalDate, Boolean>
) {
    fun runsOn(date: LocalDate): Boolean = exceptions[date] ?: (
        validity != null && date in validity && date.dayOfWeek in days
    )
}

internal data class BusTrip(
    val id: String,
    val line: BusLine,
    val towardsStation: Boolean,
    val serviceId: String,
    val departureSeconds: Int,
    val stopName: String,
    val stationStopName: String
)

internal data class BusSchedule(
    val validity: DateRange,
    val services: Map<String, BusService>,
    val trips: List<BusTrip>
)

internal data class BusTimetable(val editions: List<BusSchedule>) {
    val newest: BusSchedule? get() = editions.maxByOrNull { it.validity.start }

    fun activeOn(date: LocalDate): BusSchedule? = editions
        .filter { it.validity.start <= date }
        .maxByOrNull { it.validity.start }
        ?.takeIf { date in it.validity }

    fun accepting(schedule: BusSchedule): BusTimetable {
        val start = schedule.validity.start
        require(newest?.let { start >= it.validity.start } != false) { "Stariji GTFS red vožnje" }
        return BusTimetable(editions.filter { it.validity.start != start } + schedule)
    }

    fun retainingFrom(date: LocalDate): BusTimetable = BusTimetable(editions.since(date) { it.validity.start })
}

private fun <T : Any> List<T>.since(date: LocalDate, start: (T) -> LocalDate): List<T> =
    listOfNotNull(filter { start(it) <= date }.maxByOrNull(start)) + filter { start(it) > date }

internal data class ScheduledTrain(
    val trip: TrainTrip,
    val serviceDate: LocalDate,
    val belgradeTime: Instant,
    val stationTimes: Map<Station, Instant>,
    val fromComparableDay: Boolean = false
) {
    val key: String get() = "${trip.direction.name}/$serviceDate/${trip.number}/$belgradeTime"
    val feedTime: Instant get() = if (trip.direction == TravelDirection.FromBelgrade) belgradeTime else stationTimes.values.min()
    val lastStationTime: Instant get() = stationTimes.values.max()

    fun journeyMinutesAt(station: Station): Long {
        val stationTime = stationTimes.getValue(station)
        return when (trip.direction) {
            TravelDirection.FromBelgrade -> ChronoUnit.MINUTES.between(belgradeTime, stationTime)
            TravelDirection.ToBelgrade -> ChronoUnit.MINUTES.between(stationTime, belgradeTime)
        }
    }

    fun hasPassed(now: Instant, delay: Int): Boolean =
        lastStationTime.plus(delay.toLong(), ChronoUnit.MINUTES) < now
}

internal data class ScheduledBus(val trip: BusTrip, val serviceDate: LocalDate, val departure: Instant) {
    val key: String get() = "${trip.id}/$serviceDate"
}

internal fun LocalDate.atTransitTime(time: LocalTime): Instant =
    atTime(time).atZone(BELGRADE_ZONE).toInstant()

internal fun Instant.transitDate(): LocalDate = atZone(BELGRADE_ZONE).toLocalDate()

internal fun List<ScheduledTrain>.feedPositionAt(
    time: Instant,
    includeInProgress: Boolean = false,
    delays: Map<String, Int> = emptyMap()
): Int {
    if (includeInProgress && firstOrNull()?.trip?.direction == TravelDirection.FromBelgrade) {
        val recent = indices.filter { index ->
            val train = this[index]
            !train.fromComparableDay && train.belgradeTime < time &&
                train.belgradeTime >= time.minus(1, ChronoUnit.HOURS) &&
                !train.hasPassed(time, delays[train.key] ?: 0)
        }
        if (recent.isNotEmpty()) return recent.takeLast(2).first()
    }
    return indexOfFirst { train ->
        val departure = if (includeInProgress && train.trip.direction == TravelDirection.ToBelgrade) {
            train.lastStationTime
        } else train.feedTime
        departure >= time
    }.takeIf { it >= 0 } ?: lastIndex
}

internal class TrainScheduleService(private val schedule: RailSchedule) {
    fun trainsOnDay(direction: TravelDirection, date: LocalDate): List<ScheduledTrain> {
        val outbound = direction == TravelDirection.FromBelgrade
        val latestClock = schedule.editions.asSequence().flatMap { it.trips.asSequence() }
            .filter { it.direction == direction }
            .map { trip ->
                if (outbound) trip.belgrade.departure ?: 0
                else trip.stations.values.maxOfOrNull { it.departure ?: 0 } ?: 0
            }.maxOrNull() ?: 0
        val previousDays = (latestClock / SECONDS_PER_DAY).toLong()
        return (-previousDays..0L).flatMap { offset -> onDate(date.plusDays(offset), direction) }
            .mapNotNull { train ->
                if (outbound) train.takeIf { it.belgradeTime.transitDate() == date }
                else {
                    val stations = train.stationTimes.filterValues { it.transitDate() == date }
                    train.copy(stationTimes = stations).takeIf { stations.isNotEmpty() }
                }
            }.sortedWith(compareBy(ScheduledTrain::feedTime, ScheduledTrain::key))
    }

    fun trains(
        direction: TravelDirection,
        reference: Instant,
        includeInTransit: Boolean,
        delays: Map<String, Int>
    ): List<ScheduledTrain> {
        val date = reference.transitDate()
        val candidates = (-1L..2L).flatMap { offset -> onDate(date.plusDays(offset), direction) }
        val horizon = reference.plus(1, ChronoUnit.DAYS)
        if (direction == TravelDirection.ToBelgrade) {
            return candidates.mapNotNull { train ->
                val stations = train.stationTimes.filterValues { it >= reference && it <= horizon }
                if (stations.isEmpty()) null else train.copy(stationTimes = stations)
            }.sortedBy { train -> train.stationTimes.values.min() }.take(5)
        }

        val recent = if (includeInTransit) {
            candidates.filter { train ->
                train.belgradeTime < reference &&
                    train.belgradeTime >= reference.minus(1, ChronoUnit.HOURS) &&
                    train.stationTimes.values.max().plus((delays[train.key] ?: 0).toLong(), ChronoUnit.MINUTES) >
                    reference
            }.sortedBy { it.belgradeTime }.takeLast(2)
        } else {
            emptyList()
        }
        val upcoming = candidates.filter { it.belgradeTime in reference..horizon }
            .sortedBy { it.belgradeTime }
            .take(5)
        return recent + upcoming
    }

    private fun onDate(date: LocalDate, direction: TravelDirection): List<ScheduledTrain> =
        schedule.activeOn(date)?.trips.orEmpty().mapNotNull { trip ->
            if (trip.direction != direction || !trip.rule.runsOn(date)) return@mapNotNull null
            val outbound = direction == TravelDirection.FromBelgrade
            val belgrade = (if (outbound) trip.belgrade.departure else trip.belgrade.arrival)
                ?: return@mapNotNull null
            val stationTimes = trip.stations.mapNotNull { (station, clock) ->
                val seconds = if (outbound) clock.arrival else clock.departure
                seconds?.let { station to date.pdfTime(it) }
            }.toMap()
            if (stationTimes.isEmpty()) null else ScheduledTrain(trip, date, date.pdfTime(belgrade), stationTimes)
        }

    private fun LocalDate.pdfTime(seconds: Int): Instant =
        plusDays((seconds / SECONDS_PER_DAY).toLong())
            .atTransitTime(LocalTime.ofSecondOfDay((seconds % SECONDS_PER_DAY).toLong()))
}

internal class BusScheduleService(
    private val timetable: BusTimetable,
    private val nsmart: Map<BusDay, OnlineScheduleEntry<List<BusTrip>>> = emptyMap(),
    private val bundledSunday: (BusDay) -> List<BusTrip>? = { null }
) {
    fun hasSchedule(date: LocalDate, towardsStation: Boolean): Boolean =
        timetable.activeOn(date) != null || BusLine.entries.any { line ->
            val key = BusDay(date, line, towardsStation)
            nsmart[key]?.value != null || (key.usesJgspSunday && bundledSunday(key) != null)
        }

    fun departures(from: Instant, through: Instant, towardsStation: Boolean): List<ScheduledBus> {
        if (through < from) return emptyList()
        val previousDays = (timetable.editions.maxOfOrNull { schedule ->
            schedule.trips.maxOfOrNull { it.departureSeconds } ?: 0
        } ?: 0) / SECONDS_PER_DAY
        val candidates = mutableListOf<ScheduledBus>()
        // The extra calendar day on the right accommodates the GTFS DST origin.
        var date = from.transitDate().minusDays(previousDays.toLong() + 1)
        val lastDate = through.transitDate().plusDays(1)
        while (date <= lastDate) {
            val schedule = timetable.activeOn(date)
            val overrides = BusLine.entries.mapNotNull { line ->
                val key = BusDay(date, line, towardsStation)
                val entry = nsmart[key]
                val trips = if (key.usesJgspSunday) {
                    entry?.value ?: bundledSunday(key)
                } else entry?.value?.takeIf { entry.lastAttemptSucceeded || schedule == null }
                trips?.let { line to it }
            }.toMap()
            overrides.values.flatten().forEach { trip ->
                val departure = date.atTransitTime(LocalTime.ofSecondOfDay(trip.departureSeconds.toLong()))
                if (departure in from..through) candidates += ScheduledBus(trip, date, departure)
            }
            if (schedule != null) {
                val origin = date.atTransitTime(LocalTime.NOON).minus(12, ChronoUnit.HOURS)
                val activeServices = schedule.services.filterValues { it.runsOn(date) }.keys
                schedule.trips.forEach { trip ->
                    if (trip.towardsStation == towardsStation && trip.line !in overrides &&
                        trip.serviceId in activeServices) {
                        val departure = origin.plusSeconds(trip.departureSeconds.toLong())
                        if (departure in from..through) candidates += ScheduledBus(trip, date, departure)
                    }
                }
            }
            date = date.plusDays(1)
        }
        return candidates.sortedBy { it.departure }
    }
}

internal data class BusConnection(
    val bus: ScheduledBus,
    val minutes: Long,
    val available: Boolean,
    val estimatedArrival: Instant? = null,
    val departedFromOrigin: Boolean = false
) {
    val isShortWait: Boolean
        get() = !bus.trip.towardsStation && available && minutes in bus.trip.line.shortWaitMinutes
}

internal data class StationConnections(
    val primary: List<BusConnection>,
    val extra: List<BusConnection>,
    val missed: List<BusConnection> = emptyList(),
    val scheduledOnly: Boolean = false
)

internal object ConnectionCalculator {
    private const val MINIMUM_INBOUND_BUFFER_MINUTES = 5L
    private const val MAXIMUM_INBOUND_BUFFER_MINUTES = 60L

    fun forTrain(
        train: ScheduledTrain,
        departures: List<ScheduledBus>,
        firstBusTime: Instant,
        now: Instant,
        delay: Int = 0,
        previouslyShown: Set<String> = emptySet()
    ): Map<Station, StationConnections> {
        val outbound = train.trip.direction == TravelDirection.FromBelgrade
        val passed = train.hasPassed(now, delay)
        return train.stationTimes.entries.sortedBy { it.value }.associate { (station, instant) ->
            val scheduledOnly = passed || (!outbound && instant < now)
            val connections = if (outbound) {
                if (scheduledOnly) fromTrain(station, instant, 0, firstBusTime, departures)
                else fromTrain(station, instant, delay, now, departures, previouslyShown)
            } else toTrain(station, instant, departures, now.takeUnless { scheduledOnly })
            station to connections.copy(scheduledOnly = scheduledOnly)
        }
    }

    fun fromTrain(
        station: Station,
        scheduledArrival: Instant,
        delay: Int,
        reference: Instant,
        departures: List<ScheduledBus>,
        previouslyShown: Set<String> = emptySet()
    ): StationConnections {
        val arrival = scheduledArrival.plus(delay.toLong(), ChronoUnit.MINUTES)
        val connections = departures.asSequence()
            .filter { !it.trip.towardsStation && it.trip.line.station == station }
            .filter { it.departure >= scheduledArrival && it.departure <= arrival.plus(1, ChronoUnit.DAYS) }
            .map {
                val wait = ChronoUnit.MINUTES.between(arrival, it.departure)
                BusConnection(it, wait, wait >= it.trip.line.shortWaitMinutes.first && it.departure >= reference)
            }
            .sortedBy { it.bus.departure }.toList()
        val available = connections.filter { it.available }
        val primary = available.distinctBy { it.bus.trip.line }
        val missed = connections.filter { !it.available && it.bus.key in previouslyShown }
        val nearbyMissed = connections.filter { !it.available && it.bus.departure >= reference }
            .distinctBy { it.bus.trip.line }
        return StationConnections(primary, (available - primary.toSet()).take(3),
            (missed + nearbyMissed).distinctBy { it.bus.key }.sortedBy { it.bus.departure })
    }

    fun toTrain(
        station: Station,
        trainDeparture: Instant,
        departures: List<ScheduledBus>,
        now: Instant? = null
    ): StationConnections {
        val earliestArrival = trainDeparture.minus(MAXIMUM_INBOUND_BUFFER_MINUTES, ChronoUnit.MINUTES)
        val latestArrival = trainDeparture.minus(1, ChronoUnit.MINUTES)
        val connections = departures.asSequence()
            .filter { it.trip.towardsStation && it.trip.line.station == station }
            .mapNotNull { bus ->
                val estimate = bus.departure.plus(bus.trip.line.rideMinutes, ChronoUnit.MINUTES)
                if (estimate !in earliestArrival..latestArrival) return@mapNotNull null
                val buffer = ChronoUnit.MINUTES.between(estimate, trainDeparture)
                BusConnection(bus, buffer, buffer >= MINIMUM_INBOUND_BUFFER_MINUTES, estimate,
                    departedFromOrigin = now != null && bus.departure < now)
            }
            .sortedByDescending { it.bus.departure }.toList()
        val primary = connections.groupBy { it.bus.trip.line }.values.map { options ->
            options.firstOrNull { it.available } ?: options.first()
        }
        return StationConnections(primary.sortedBy { it.bus.departure },
            (connections - primary.toSet()).sortedBy { it.bus.departure })
    }
}
