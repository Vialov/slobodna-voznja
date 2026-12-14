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

internal data class SchedulesState(
    val rail: Map<RailDay, OnlineScheduleEntry<List<TrainLeg>>> = emptyMap(),
    val busTimetable: BusTimetable? = null,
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

    private val gtfs = GtfsFeed()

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

    private fun state() = SchedulesState(rail.entries, gtfs.snapshot?.schedule, nsmart.entries, rail.checking,
        rail.checking || gtfs.checking || nsmart.checking)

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

    private inner class GtfsFeed {
        private val file = AtomicFile(File(context.noBackupFilesDir, BUS_SCHEDULE_FILE))
        private val refresher = GtfsRefresh(HttpScheduleDownloader(context.cacheDir, 40_000_000))
        private var loaded = false
        private var forceAfterLoad = false
        var snapshot: BusScheduleSnapshot? = null
            private set
        var checking = false
            private set

        fun start(force: Boolean) {
            if (!loaded) {
                forceAfterLoad = forceAfterLoad || force
                if (checking) return
                checking = true
                publish()
                worker.execute {
                    val local = readLocal()
                    handler.post {
                        loaded = true
                        snapshot = local
                        checking = false
                        publish()
                        val forced = forceAfterLoad
                        forceAfterLoad = false
                        start(forced)
                    }
                }
                return
            }

            if (checking || listeners.isEmpty() || !networkAvailable()) return
            val now = Instant.now()
            val lastAttempt = preferences.getLong(BUS_LAST_ATTEMPT, 0)
            val elapsed = Duration.between(Instant.ofEpochMilli(lastAttempt), now)
            if (!force && !elapsed.isNegative && elapsed < Duration.ofHours(24)) return
            preferences.edit { putLong(BUS_LAST_ATTEMPT, now.toEpochMilli()) }
            val previous = snapshot
            checking = true
            publish()
            worker.execute {
                val result = runCatching {
                    Log.d("ScheduleRepository", "GTFS request")
                    val fetched = refresher.fetch(previous, now)
                    if (fetched != previous) writeLocal(fetched)
                    Log.d("ScheduleRepository", if (fetched != previous) "GTFS saved" else "GTFS unchanged")
                    fetched
                }.onFailure { Log.w("ScheduleRepository", "Unable to refresh GTFS schedule", it) }
                handler.post {
                    snapshot = result.getOrNull() ?: previous
                    checking = false
                    publish()
                }
            }
        }

        private fun readLocal(): BusScheduleSnapshot? {
            val bundled = runCatching {
                context.assets.open(BUS_SCHEDULE_FILE).bufferedReader().use { BusScheduleJson.decode(it.readText()) }
            }.onFailure { Log.w("ScheduleRepository", "Unable to read bundled GTFS schedule", it) }.getOrNull()
            if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return bundled
            val cached = runCatching {
                file.openRead().bufferedReader().use { BusScheduleJson.decode(it.readText()) }
            }.onFailure { Log.w("ScheduleRepository", "Unable to read cached GTFS schedule", it) }.getOrNull()
            if (cached == null || bundled == null) return cached ?: bundled
            return if (compareValuesBy(cached, bundled,
                    { it.schedule.newest?.validity?.start }, { it.updatedAt }) >= 0) cached else bundled
        }

        private fun writeLocal(snapshot: BusScheduleSnapshot) {
            val json = BusScheduleJson.encode(snapshot)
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
        private const val BUS_SCHEDULE_FILE = "bus-schedule.json"
        private const val BUS_LAST_ATTEMPT = "bus.lastAttempt"

        @Volatile private var instance: ScheduleRepository? = null

        fun get(context: Application): ScheduleRepository =
            instance ?: synchronized(this) {
                instance ?: ScheduleRepository(context).also { instance = it }
            }
    }
}
