package com.vyalov.slobodnavoznja

import android.os.Handler
import android.util.AtomicFile
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.Executor

internal data class OnlineScheduleEntry<V>(
    val value: V?,
    val refreshAfter: Instant,
    val lastAttemptSucceeded: Boolean,
    val fullDay: Boolean = false
) {
    fun isFresh(now: Instant, date: LocalDate): Boolean = refreshAfter > now &&
        !(fullDay && lastAttemptSucceeded && date == now.transitDate() && savedOnEarlierDate(refreshAfter, date))

    companion object {
        private const val SUCCESS_TTL_SECONDS = 86_400L

        fun savedOnEarlierDate(refreshAfter: Instant, date: LocalDate): Boolean =
            refreshAfter.minusSeconds(SUCCESS_TTL_SECONDS) < date.atStartOfDay(BELGRADE_ZONE).toInstant()

        fun <V> afterAttempt(previous: V?, received: V?, at: Instant, fullDay: Boolean = false) =
            OnlineScheduleEntry(received ?: previous,
                at.plusSeconds(if (received != null) SUCCESS_TTL_SECONDS else 1_800), received != null, fullDay)
    }
}

internal class OnlineScheduleFeed<K : ScheduleDayKey, V>(
    path: File,
    private val endpoint: ScheduleEndpoint<K, V>,
    private val handler: Handler,
    private val worker: Executor,
    private val networkAvailable: () -> Boolean,
    private val changed: () -> Unit
) {
    private data class Cache<K, V>(
        val pending: List<K>,
        val entries: Map<K, OnlineScheduleEntry<V>> = emptyMap(),
        val nextRequestAt: Instant = Instant.EPOCH
    )

    private val file = AtomicFile(path)
    private val queue = ScheduleRequestQueue<K>()
    private val wake = Runnable { pump() }
    private var cache: Cache<K, V>? = null
    private var reading = false
    private var foreground = false
    private var prefetch = emptyList<K>()

    val entries: Map<K, OnlineScheduleEntry<V>> get() = cache?.entries.orEmpty()
    val checking: Boolean get() = reading || queue.inFlight != null

    fun select(keys: List<K>, initial: List<K>, immediate: Boolean, force: Boolean, prefetch: List<K> = emptyList()) {
        foreground = true
        this.prefetch = prefetch
        queue.select(keys, Instant.now(), immediate, force)
        if (cache != null) {
            pump()
            return
        }
        if (reading) return
        reading = true
        worker.execute {
            val loaded = read() ?: Cache<K, V>(initial).also(::save)
            handler.post {
                reading = false
                cache = loaded
                pump()
                changed()
            }
        }
    }

    fun stop() {
        foreground = false
        queue.clearSelection()
        handler.removeCallbacks(wake)
    }

    private fun pump() {
        handler.removeCallbacks(wake)
        val current = cache ?: return
        if (!foreground || queue.inFlight != null || !networkAvailable()) return
        val now = Instant.now()
        val today = now.transitDate()
        val pending = current.pending.filter { it.date >= today }
        val fresh: (K) -> Boolean = { current.entries[it]?.isFresh(now, it.date) == true }
        val background = (prefetch.filter { it.date > today } + pending).distinct().filterNot(fresh)
        val startAt = queue.nextAt(now, current.nextRequestAt, background, fresh)
            ?: prefetch.asSequence().filter { it.date > today }.mapNotNull(current.entries::get)
                .filter { !it.fullDay && !it.lastAttemptSucceeded && it.refreshAfter > now }
                .minOfOrNull { it.refreshAfter }
            ?: return
        if (startAt > now) {
            val delay = Duration.between(now, startAt).coerceAtMost(Duration.ofDays(1))
            handler.postDelayed(wake, delay.toMillis().coerceAtLeast(1))
            return
        }
        val key = queue.start(now, current.nextRequestAt, background, fresh) ?: return
        val previous = current.entries[key]
        worker.execute {
            Log.d("OnlineSchedule", "${file.baseFile.name} request ${key.id}")
            val fetched = runCatching { endpoint.fetch(key) }
            val finishedAt = Instant.now()
            val cutoff = if (finishedAt.transitDate() == today) now else finishedAt
            val result = fetched.mapCatching { value -> value?.let { endpoint.combine(key, previous?.value, it, cutoff) } }
            val received = result.getOrNull()
            val rateLimit = result.exceptionOrNull() as? ScheduleRateLimit
            val nextRequestAt = maxOf(finishedAt.plusSeconds(3), rateLimit?.until ?: Instant.EPOCH)
            val updated = if (rateLimit != null) {
                current.copy(pending = pending, nextRequestAt = nextRequestAt)
            } else {
                val fullDay = previous?.fullDay == true ||
                    (endpoint.partialOnServiceDay && received != null && key.date > finishedAt.transitDate())
                val entry = OnlineScheduleEntry.afterAttempt(previous?.value, received, finishedAt, fullDay)
                val recent = current.entries.filterKeys { it.date >= finishedAt.transitDate().minusDays(1) }
                Cache(pending - key, recent + (key to entry), nextRequestAt)
            }
            result.exceptionOrNull()?.let { failure ->
                Log.w("OnlineSchedule", "${file.baseFile.name} ${key.id}: ${failure.message}")
            } ?: Log.d("OnlineSchedule", "${file.baseFile.name} ${key.id}: ${if (received == null) "empty" else "saved"}")
            save(updated)
            handler.post {
                cache = updated
                queue.finish(rateLimit != null)
                changed()
                pump()
            }
        }
        changed()
    }

    private fun read(): Cache<K, V>? = try {
        val root = file.openRead().bufferedReader().use { JSONObject(it.readText()) }
        require(root.getInt("schema") == 1)
        val pending = root.getJSONArray("pending")
        val entries = root.getJSONObject("entries")
        Cache(
            List(pending.length()) { endpoint.decodeKey(pending.getString(it)) },
            entries.keys().asSequence().mapNotNull { id ->
                runCatching {
                    val row = entries.getJSONObject(id)
                    val key = endpoint.decodeKey(id)
                    val value = row.optJSONArray("value")?.let(endpoint::decode)
                    val refreshAfter = Instant.parse(row.getString("refreshAfter"))
                    val succeeded = row.getBoolean("lastAttemptSucceeded")
                    val fullDay = row.optBoolean("fullDay", endpoint.partialOnServiceDay && succeeded && value != null &&
                        OnlineScheduleEntry.savedOnEarlierDate(refreshAfter, key.date))
                    key to OnlineScheduleEntry(value, refreshAfter, succeeded, fullDay)
                }.getOrNull()
            }.toMap(),
            Instant.parse(root.getString("nextRequestAt"))
        )
    } catch (_: FileNotFoundException) {
        null
    } catch (failure: Exception) {
        Log.w("OnlineSchedule", "Unable to read ${file.baseFile.name}", failure)
        null
    }

    private fun save(cache: Cache<K, V>) {
        try {
            val entries = JSONObject()
            cache.entries.forEach { (key, entry) ->
                entries.put(key.id, JSONObject()
                    .put("value", entry.value?.let(endpoint::encode))
                    .put("refreshAfter", entry.refreshAfter.toString())
                    .put("lastAttemptSucceeded", entry.lastAttemptSucceeded)
                    .put("fullDay", entry.fullDay))
            }
            val root = JSONObject()
                .put("schema", 1)
                .put("pending", JSONArray(cache.pending.map { it.id }))
                .put("nextRequestAt", cache.nextRequestAt.toString())
                .put("entries", entries)
            val stream = file.startWrite()
            try {
                stream.write(root.toString().toByteArray(Charsets.UTF_8))
                file.finishWrite(stream)
            } catch (failure: Exception) {
                file.failWrite(stream)
                throw failure
            }
        } catch (failure: Exception) {
            Log.w("OnlineSchedule", "Unable to save ${file.baseFile.name}", failure)
        }
    }
}
