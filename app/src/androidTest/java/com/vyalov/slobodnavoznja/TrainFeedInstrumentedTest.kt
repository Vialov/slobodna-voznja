package com.vyalov.slobodnavoznja

import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class TrainFeedInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun prefetchRunsWithAnExistingCacheAndSavesAdvanceCoverage() {
        val now = Instant.now()
        val date = now.transitDate()
        val visible = RailDay(date, TravelDirection.FromBelgrade, Station.Petrovaradin)
        val prefetch = visible.copy(date = SrbijaVozSchedule.nextComparableDate(date))
        val path = File.createTempFile("train-test", ".json", instrumentation.targetContext.cacheDir)
        val existing = JSONObject().put("value", JSONArray().put("today")).put("fullDay", false)
            .put("refreshAfter", now.plusSeconds(3600).toString()).put("lastAttemptSucceeded", true)
        path.writeText(JSONObject().put("schema", 1).put("pending", JSONArray())
            .put("nextRequestAt", Instant.EPOCH.toString())
            .put("entries", JSONObject().put(visible.id, existing)).toString())
        val worker = Executors.newSingleThreadExecutor()
        val fetched = mutableListOf<RailDay>()
        val done = CountDownLatch(1)
        val endpoint = object : ScheduleEndpoint<RailDay, String> {
            override val partialOnServiceDay = true
            override fun fetch(key: RailDay): String {
                fetched += key
                return "full day"
            }

            override fun decodeKey(id: String) = SrbijaVozSchedule.decodeKey(id)
            override fun encode(value: String) = JSONArray().put(value)
            override fun decode(value: JSONArray) = value.getString(0)
        }
        lateinit var feed: OnlineScheduleFeed<RailDay, String>
        feed = OnlineScheduleFeed(path, endpoint, Handler(Looper.getMainLooper()), worker, { true }) {
            if (feed.entries[prefetch]?.fullDay == true) done.countDown()
        }
        try {
            instrumentation.runOnMainSync {
                feed.select(listOf(visible), emptyList(), immediate = true, force = false, prefetch = listOf(prefetch))
            }
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(prefetch), fetched)
            val saved = JSONObject(path.readText()).getJSONObject("entries")
            assertEquals("today", saved.getJSONObject(visible.id).getJSONArray("value").getString(0))
            assertTrue(saved.getJSONObject(prefetch.id).getBoolean("fullDay"))
        } finally {
            instrumentation.runOnMainSync { feed.stop() }
            worker.shutdownNow()
            path.delete()
        }
    }

    @Test
    fun refreshStatusUpdatesTheButtonWithoutInvalidatingTheTrainList() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val now = Instant.now()
                val key = RailDay(now.transitDate(), TravelDirection.FromBelgrade, Station.Petrovaradin)
                val first = TrainLeg("test-1", "Re", now.plusSeconds(600), now.plusSeconds(3600))
                val cached = OnlineScheduleEntry(listOf(first), Instant.MAX, true, fullDay = true)
                val state = SchedulesState(rail = mapOf(key to cached))
                activity.showSchedules(state, now)

                val root = activity.findViewById<ViewGroup>(android.R.id.content)
                val feed = root.childrenRecursively().filterIsInstance<RecyclerView>().single()
                val refresh = root.childrenRecursively().filterIsInstance<Button>()
                    .single { it.text == activity.getString(R.string.refresh_schedules) }
                val adapter = requireNotNull(feed.adapter)
                var redraws = 0
                val observer = object : RecyclerView.AdapterDataObserver() {
                    override fun onChanged() { redraws++ }
                }
                adapter.registerAdapterDataObserver(observer)
                try {
                    activity.showSchedules(state.copy(checking = true, loadingRail = true), now)
                    assertFalse(refresh.isEnabled)
                    assertEquals(activity.getString(R.string.checking_schedules), refresh.text.toString())
                    activity.showSchedules(state, now)
                    assertTrue(refresh.isEnabled)
                    assertEquals(0, redraws)

                    val second = first.copy(number = "test-2", departure = now.plusSeconds(4200),
                        arrival = now.plusSeconds(6600))
                    activity.showSchedules(state.copy(rail = mapOf(key to cached.copy(value = listOf(first, second)))), now)
                    assertEquals(1, redraws)
                    assertEquals(2, adapter.itemCount)
                } finally {
                    adapter.unregisterAdapterDataObserver(observer)
                }
            }
        }
    }

    @Test
    fun fourButtonsFitAt320DpAndWrapWithLargeText() {
        instrumentation.runOnMainSync {
            checkButtonRows(fontScale = 1f, rowCount = 1)
            checkButtonRows(fontScale = 2f, rowCount = 2)
        }
    }

    private fun ViewGroup.childrenRecursively(): Sequence<View> = sequence {
        for (index in 0 until childCount) {
            val child = getChildAt(index)
            yield(child)
            if (child is ViewGroup) yieldAll(child.childrenRecursively())
        }
    }

    private fun checkButtonRows(fontScale: Float, rowCount: Int) {
        val target = instrumentation.targetContext
        val config = Configuration(target.resources.configuration).apply { this.fontScale = fontScale }
        val context = target.createConfigurationContext(config)
        val density = context.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val labels = listOf("Sada", "Jutro", "Podne", "Veče")
        val buttons = labels.map { label ->
            Button(context).apply {
                text = label
                isAllCaps = false
                textSize = 13f
                minimumWidth = dp(48)
                minimumHeight = dp(48)
                setPadding(dp(8), dp(2), dp(8), dp(2))
            }
        }
        val controls = TrainJumpButtons(context, buttons)
        val width = dp(320) - 2 * dp(14)
        controls.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        controls.layout(0, 0, width, controls.measuredHeight)
        val rows = (0 until controls.childCount).map { controls.getChildAt(it) as LinearLayout }
            .filter { it.visibility == View.VISIBLE }
        assertEquals(rowCount, rows.size)
        assertEquals(labels, rows.flatMap { row ->
            (0 until row.childCount).map { (row.getChildAt(it) as Button).text.toString() }
        })
        buttons.forEach { button ->
            assertTrue(button.left >= 0 && button.right <= width)
            assertTrue(button.width >= dp(48) && button.height >= dp(48))
            assertEquals(1, button.layout.lineCount)
        }
    }
}
