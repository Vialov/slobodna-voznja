package com.vyalov.slobodnavoznja

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.util.AtomicFile
import android.util.Log
import androidx.core.content.edit
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.Executors

internal const val BUS_URL =
    "https://gitlab.com/api/v4/projects/vekejsn%2Fgtfs-generators/packages/generic/" +
        "novi_sad-gtfs/latest/novi_sad_gtfs.zip"

internal data class FeedState<T>(
    val snapshot: ScheduleSnapshot<T>? = null,
    val checking: Boolean = false,
    val failed: Boolean = false
)

internal data class SchedulesState(
    val rail: Map<RailDay, OnlineScheduleEntry<List<TrainLeg>>> = emptyMap(),
    val gtfs: FeedState<BusTimetable> = FeedState(),
    val nsmart: Map<BusDay, OnlineScheduleEntry<List<BusTrip>>> = emptyMap(),
    val loadingRail: Boolean = false,
    val checking: Boolean = false
)

internal class ScheduleRepository private constructor(private val context: Application) {
    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newFixedThreadPool(3)
    private val preferences = context.getSharedPreferences("schedule_refresh", Context.MODE_PRIVATE)
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val listeners = linkedSetOf<(SchedulesState) -> Unit>()
    private var publishing = false

    private val rail = OnlineScheduleFeed(
        File(context.noBackupFilesDir, "srbija-voz.json"), SrbijaVozSchedule, handler, worker,
        ::networkAvailable, ::publish
    )
    private val nsmart = OnlineScheduleFeed(
        File(context.noBackupFilesDir, "nsmart.json"), NSmartSchedule, handler, worker,
        ::networkAvailable, ::publish
    )

    private val gtfs = LocalFeed(
        "bus", ScheduleJson.bus,
        ScheduleRefresh(BUS_URL, HttpScheduleDownloader(context.cacheDir, 40_000_000),
            importDownload = { source, existing, now ->
                val parsed = GtfsImporter.read(source.path)
                require(parsed.validity.end >= now.transitDate()) { "GTFS red vožnje je istekao" }
                (existing ?: BusTimetable(emptyList())).accepting(parsed)
                    .retainingFrom(now.transitDate().minusDays(5))
            }),
        preferCache = { cached, seed ->
            compareValuesBy(cached, seed, { it.schedule.newest?.validity?.start }, { it.updatedAt }) >= 0
        }
    )

    fun subscribe(listener: (SchedulesState) -> Unit) {
        listeners += listener
        listener(state())
    }

    fun unsubscribe(listener: (SchedulesState) -> Unit) {
        listeners -= listener
        if (listeners.isEmpty()) {
            rail.stop()
            nsmart.stop()
        }
    }

    fun select(direction: TravelDirection, date: LocalDate, immediate: Boolean, force: Boolean = false) {
        val today = Instant.now().transitDate()
        rail.select(SrbijaVozSchedule.days(date, direction), SrbijaVozSchedule.initialDays(today), immediate, force,
            prefetch = SrbijaVozSchedule.prefetchDays(today, direction))
        val towardsStation = direction == TravelDirection.ToBelgrade
        nsmart.select(BusLine.entries.map { BusDay(date, it, towardsStation) }, emptyList(), immediate, force)
        gtfs.start(force)
    }

    private fun state() = SchedulesState(rail.entries, gtfs.state, nsmart.entries, rail.checking,
        rail.checking || gtfs.state.checking || nsmart.checking)

    private fun networkAvailable(): Boolean = connectivity?.let { manager ->
        manager.getNetworkCapabilities(manager.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    } == true

    private fun publish() {
        if (publishing) return
        publishing = true
        handler.post {
            publishing = false
            val snapshot = state()
            listeners.toList().forEach { it(snapshot) }
        }
    }

    private inner class LocalFeed<T>(
        private val name: String,
        private val codec: ScheduleCodec<T>,
        private val refresher: ScheduleRefresh<T>,
        private val preferCache: (ScheduleSnapshot<T>, ScheduleSnapshot<T>) -> Boolean
    ) {
        private val file = AtomicFile(File(context.noBackupFilesDir, "$name-schedule.json"))
        private var loaded = false
        private var forceAfterLoad = false
        var state = FeedState<T>()
            private set

        fun start(force: Boolean) {
            if (!loaded) {
                forceAfterLoad = forceAfterLoad || force
                if (state.checking) return
                state = state.copy(checking = true)
                publish()
                worker.execute {
                    val local = readLocal()
                    handler.post {
                        loaded = true
                        state = FeedState(snapshot = local)
                        publish()
                        val forced = forceAfterLoad
                        forceAfterLoad = false
                        start(forced)
                    }
                }
                return
            }

            if (state.checking || listeners.isEmpty() || !networkAvailable()) return
            val now = Instant.now()
            val lastAttempt = preferences.getLong("$name.lastAttempt", 0)
            val elapsed = Duration.between(Instant.ofEpochMilli(lastAttempt), now)
            if (!force && !elapsed.isNegative && elapsed < Duration.ofHours(24)) return
            preferences.edit { putLong("$name.lastAttempt", now.toEpochMilli()) }
            val previous = state.snapshot
            state = state.copy(checking = true, failed = false)
            publish()
            worker.execute {
                val result = runCatching {
                    Log.d("ScheduleRepository", "GTFS request")
                    val fetched = refresher.fetch(previous, now, force)
                    if (fetched != previous) writeLocal(fetched)
                    Log.d("ScheduleRepository", if (fetched != previous) "GTFS saved" else "GTFS unchanged")
                    fetched
                }.onFailure { Log.w("ScheduleRepository", "Unable to refresh $name schedule", it) }
                handler.post {
                    state = FeedState(result.getOrNull() ?: previous, failed = result.isFailure)
                    publish()
                }
            }
        }

        private fun readLocal(): ScheduleSnapshot<T>? {
            val bundled = runCatching {
                context.assets.open("$name-schedule.json").bufferedReader().use { codec.decode(it.readText()) }
            }.onFailure { Log.w("ScheduleRepository", "Unable to read bundled $name schedule", it) }.getOrNull()
            if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return bundled
            val cached = runCatching {
                file.openRead().bufferedReader().use { codec.decode(it.readText()) }
            }.onFailure { Log.w("ScheduleRepository", "Unable to read cached $name schedule", it) }.getOrNull()
            return when {
                cached == null -> bundled
                bundled == null || preferCache(cached, bundled) -> cached
                else -> bundled
            }
        }

        private fun writeLocal(snapshot: ScheduleSnapshot<T>) {
            val json = codec.encode(snapshot)
            val stream = file.startWrite()
            try {
                stream.write(json.toByteArray(Charsets.UTF_8))
                file.finishWrite(stream)
            } catch (failure: Exception) {
                file.failWrite(stream)
                throw failure
            }
        }
    }

    companion object {
        @Volatile private var instance: ScheduleRepository? = null

        fun get(context: Application): ScheduleRepository =
            instance ?: synchronized(this) {
                instance ?: ScheduleRepository(context).also { instance = it }
            }
    }
}
