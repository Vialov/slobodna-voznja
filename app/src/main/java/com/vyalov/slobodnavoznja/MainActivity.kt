package com.vyalov.slobodnavoznja

import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.core.text.buildSpannedString
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.AppBarLayout
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.ceil

class MainActivity : AppCompatActivity() {
    private val repository by lazy { ScheduleRepository.get(application) }
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var scheduleControls: AppBarLayout
    private lateinit var results: RecyclerView
    private lateinit var feedLayout: LinearLayoutManager
    private val feedAdapter = TrainFeedAdapter()
    private lateinit var routeButton: Button
    private lateinit var refreshButton: Button
    private lateinit var dateLabel: TextView
    private val dayButtons = linkedMapOf<DayChoice, Button>()
    private val timeButtons = linkedMapOf<TimeChoice, Button>()
    private var data = SchedulesState()
    private var requestedSelection: ScheduleSelection? = null
    private var direction = TravelDirection.FromBelgrade
    private var dayChoice: DayChoice? = null
    private var timeChoice = TimeChoice.Now
    private var selectedTime: Instant? = null
    private var positionAtSelection = true
    private var followFirstTrain = false
    private var retainedPosition: FeedPosition? = null
    private val expanded = mutableSetOf<String>()
    private val delays = mutableMapOf<String, Int>()
    private val rememberedBuses = mutableMapOf<String, MutableSet<String>>()
    private var renderedMinute: Instant? = null

    private val observer: (SchedulesState) -> Unit = { showSchedules(it, Instant.now()) }
    private val ticker = object : Runnable {
        override fun run() {
            val now = Instant.now().truncatedTo(ChronoUnit.MINUTES)
            if (renderedMinute != now) render()
            handler.postDelayed(this, 15_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        savedInstanceState?.let(::restoreChoices)
        setContentView(buildScreen())
    }

    override fun onStart() {
        super.onStart()
        repository.subscribe(observer)
        handler.post(ticker)
    }

    override fun onStop() {
        handler.removeCallbacks(ticker)
        repository.unsubscribe(observer)
        requestedSelection = null
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("direction", direction.name)
        outState.putString("day", dayChoice?.name)
        outState.putString("time", timeChoice.name)
        outState.putBoolean("follow_first_train", followFirstTrain)
        selectedTime?.let { outState.putLong("selected_time", it.toEpochMilli()) }
        currentFeedPosition()?.let { position ->
            outState.putBundle("feed_position", Bundle().apply {
                putString("key", position.key)
                putLong("time", position.time.toEpochMilli())
                putInt("offset", position.offset)
            })
        }
        outState.putStringArrayList("expanded", ArrayList(expanded))
        outState.putBundle("delays", Bundle().apply { delays.forEach(::putInt) })
        outState.putBundle("remembered", Bundle().apply {
            rememberedBuses.forEach { (key, values) -> putStringArrayList(key, ArrayList(values)) }
        })
        super.onSaveInstanceState(outState)
    }

    private fun restoreChoices(state: Bundle) {
        direction = state.getString("direction")?.let(TravelDirection::valueOf) ?: direction
        dayChoice = state.getString("day")?.let(DayChoice::valueOf)
        val savedTimeChoice = state.getString("time")
        timeChoice = when (savedTimeChoice) {
            "First", "Morning" -> TimeChoice.Morning
            "Noon" -> TimeChoice.Noon
            "Afternoon", "Evening", "Late" -> TimeChoice.Evening
            else -> TimeChoice.Now
        }
        followFirstTrain = timeChoice == TimeChoice.Morning && state.getBoolean("follow_first_train", true)
        val restorePosition = savedTimeChoice == timeChoice.name || savedTimeChoice == null
        if (restorePosition && timeChoice != TimeChoice.Morning && state.containsKey("selected_time")) {
            selectedTime = Instant.ofEpochMilli(state.getLong("selected_time"))
        }
        state.getBundle("feed_position")?.takeIf { restorePosition }?.let { saved ->
            saved.getString("key")?.let { key ->
                retainedPosition = FeedPosition(key, Instant.ofEpochMilli(saved.getLong("time")), saved.getInt("offset"))
                positionAtSelection = false
            }
        }
        expanded += state.getStringArrayList("expanded").orEmpty()
        state.getBundle("delays")?.let { bundle ->
            bundle.keySet().forEach { key -> delays[key] = bundle.getInt(key) }
        }
        state.getBundle("remembered")?.let { bundle ->
            bundle.keySet().forEach { key -> rememberedBuses[key] = bundle.getStringArrayList(key).orEmpty().toMutableSet() }
        }
    }

    private fun buildScreen(): View {
        val root = column().apply {
            setBackgroundColor(getColor(R.color.md_background))
            setPadding(dp(14), dp(10), dp(14), 0)
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val edges = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(edges.left + dp(14), edges.top + dp(10), edges.right + dp(14), edges.bottom)
            insets
        }
        val heading = row()
        heading.addView(text(getString(R.string.app_name), 23f, bold = true), weight())
        refreshButton = button(getString(R.string.refresh_schedules)) {
            requestedSelection?.let { (direction, date) ->
                repository.select(direction, date, immediate = true, force = true)
            }
        }
            .apply { minimumWidth = dp(74) }
        heading.addView(refreshButton)
        root.addView(heading)

        routeButton = button("") {
            direction = if (direction == TravelDirection.FromBelgrade) TravelDirection.ToBelgrade
                else TravelDirection.FromBelgrade
            openSelection()
        }.apply {
            textSize = 19f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            minimumHeight = dp(52)
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            setPaddingRelative(dp(14), dp(2), dp(9), dp(2))
            setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_swap_route, 0)
            compoundDrawablePadding = dp(10)
            styleButton(this, getColor(R.color.md_surface), getColor(R.color.md_text_primary), 17, outline = true)
        }
        root.addView(routeButton, fullWidth(5))
        root.addView(buildScheduleBody(buildScheduleControls()),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return root
    }

    private fun buildScheduleControls(): View {
        val controls = column().apply { setPadding(0, dp(10), 0, 0) }
        val days = row().apply {
            background = rounded(getColor(R.color.md_surface_variant), 18)
            setPadding(dp(3), dp(2), dp(3), dp(2))
        }
        DayChoice.entries.forEach { choice ->
            val chip = button(choice.label) {
                val now = Instant.now()
                dayChoice = if (choice == DayChoice.forDate(now.transitDate())) null else choice
                openSelection(now, recalculateTime = true)
            }
            dayButtons[choice] = chip
            days.addView(chip, weight())
        }
        controls.addView(days, fullWidth())
        dateLabel = text("", 15f, bold = true).apply { setPadding(dp(3), 0, 0, 0) }
        controls.addView(dateLabel, fullWidth(9))

        TimeChoice.entries.forEach { choice ->
            timeButtons[choice] = button(choice.label) {
                timeChoice = choice
                openSelection(recalculateTime = true)
            }.apply { minimumHeight = dp(48) }
        }
        controls.addView(TrainJumpButtons(this, timeButtons.values.toList()), fullWidth(5))
        return controls
    }

    private fun buildScheduleBody(controls: View): View {
        val matchParent = ViewGroup.LayoutParams.MATCH_PARENT
        val wrapContent = ViewGroup.LayoutParams.WRAP_CONTENT
        val body = CoordinatorLayout(this).apply { id = R.id.schedule_body }
        val panel = ScrollView(this).apply {
            isNestedScrollingEnabled = false
            addView(controls)
        }
        scheduleControls = AppBarLayout(this).apply {
            id = R.id.schedule_controls
            setBackgroundColor(getColor(R.color.md_background))
            stateListAnimator = null
            elevation = 0f
            addView(panel, AppBarLayout.LayoutParams(matchParent, wrapContent).apply {
                scrollFlags = AppBarLayout.LayoutParams.SCROLL_FLAG_SCROLL or
                    AppBarLayout.LayoutParams.SCROLL_FLAG_ENTER_ALWAYS or AppBarLayout.LayoutParams.SCROLL_FLAG_SNAP
            })
            addOnOffsetChangedListener(AppBarLayout.OnOffsetChangedListener { bar, offset ->
                val hidden = bar.totalScrollRange > 0 && offset == -bar.totalScrollRange
                panel.importantForAccessibility = if (hidden) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                    else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                panel.descendantFocusability = if (hidden) ViewGroup.FOCUS_BLOCK_DESCENDANTS
                    else ViewGroup.FOCUS_AFTER_DESCENDANTS
                if (hidden && panel.hasFocus()) panel.clearFocus()
            })
        }
        body.addView(scheduleControls, CoordinatorLayout.LayoutParams(matchParent, wrapContent).apply {
            behavior = object : AppBarLayout.Behavior() {
                init {
                    // Let the panel scroll its own contents on short screens.
                    setDragCallback(object : DragCallback() {
                        override fun canDrag(appBarLayout: AppBarLayout) = false
                    })
                }

                override fun onMeasureChild(parent: CoordinatorLayout, child: AppBarLayout,
                    parentWidthMeasureSpec: Int, widthUsed: Int, parentHeightMeasureSpec: Int, heightUsed: Int): Boolean {
                    val heightLimit = View.MeasureSpec.getSize(parentHeightMeasureSpec) * 3 / 5
                    val heightSpec = View.MeasureSpec.makeMeasureSpec(heightLimit, View.MeasureSpec.AT_MOST)
                    parent.onMeasureChild(child, parentWidthMeasureSpec, widthUsed, heightSpec, heightUsed)
                    return true
                }
            }
        })

        feedLayout = LinearLayoutManager(this)
        results = RecyclerView(this).apply {
            layoutManager = feedLayout
            adapter = feedAdapter
            itemAnimator = null
            setPadding(0, dp(12), 0, dp(24))
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                    if (newState != RecyclerView.SCROLL_STATE_IDLE) followFirstTrain = false
                }

                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    if (dy != 0) followFirstTrain = false
                }
            })
        }
        body.addView(results, CoordinatorLayout.LayoutParams(matchParent, matchParent).apply {
            behavior = AppBarLayout.ScrollingViewBehavior()
        })
        return body
    }

    private fun openSelection(now: Instant = Instant.now(), recalculateTime: Boolean = false) {
        if (recalculateTime) selectedTime = null
        followFirstTrain = timeChoice == TimeChoice.Morning
        positionAtSelection = true
        retainedPosition = null
        results.stopScroll()
        render(now)
    }

    private fun currentFeedPosition(): FeedPosition? {
        if (!results.isLayoutRequested) {
            val first = feedLayout.findViewByPosition(feedLayout.findFirstVisibleItemPosition())
            val holder = first?.let { results.getChildViewHolder(it) as? TrainFeedHolder }
            holder?.train?.let { train ->
                return FeedPosition(train.key, train.feedTime, feedLayout.getDecoratedTop(holder.itemView) - results.paddingTop)
            }
        }
        return retainedPosition
    }

    internal fun showSchedules(updated: SchedulesState, now: Instant) {
        val previous = data
        data = updated
        val schedulesChanged = previous.rail !== updated.rail || previous.busTimetable !== updated.busTimetable ||
            previous.nsmart !== updated.nsmart
        val emptyMessageChanged = feedAdapter.isEmpty && previous.loadingRail != updated.loadingRail
        if (schedulesChanged || emptyMessageChanged || requestedSelection == null ||
            renderedMinute != now.truncatedTo(ChronoUnit.MINUTES)) {
            render(now)
        } else if (previous.checking != updated.checking) {
            updateRefreshButton()
        }
    }

    private fun render(now: Instant = Instant.now()) {
        renderedMinute = now.truncatedTo(ChronoUnit.MINUTES)
        val today = now.transitDate()
        val referenceDate = dayChoice?.dateFrom(today) ?: today
        if (selectedTime?.let { it.transitDate() != referenceDate } == true) {
            selectedTime = null
            positionAtSelection = true
            retainedPosition = null
            followFirstTrain = timeChoice == TimeChoice.Morning
        }
        val position = if (positionAtSelection || followFirstTrain) null else currentFeedPosition()
        val reference = selectedTime ?: timeChoice.reference(now, referenceDate)
            .also { selectedTime = it }
        val selection = ScheduleSelection(direction, referenceDate, today)
        if (selection != requestedSelection) {
            val initial = requestedSelection == null
            requestedSelection = selection
            repository.select(direction, referenceDate, immediate = initial)
        }
        val route = direction.label
        routeButton.text = buildSpannedString {
            append(route)
            val arrow = route.indexOf('→')
            if (arrow >= 0) {
                setSpan(ForegroundColorSpan(getColor(R.color.md_primary)), arrow, arrow + 1,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        routeButton.contentDescription = getString(R.string.change_direction, route)
        dayButtons.forEach { (choice, chip) ->
            styleChip(chip, choice == DayChoice.forDate(referenceDate))
        }
        timeButtons.forEach { (choice, chip) -> styleChip(chip, choice == timeChoice, outline = true) }
        val trains = SrbijaVozSchedule.trainsForFeed(data.rail, referenceDate, direction, now)
        val displayTime = if (timeChoice == TimeChoice.Morning) trains.firstOrNull()?.feedTime ?: reference else reference
        dateLabel.text = getString(R.string.date_at_time, dateFormat.format(referenceDate), time(displayTime))
        updateRefreshButton()

        val bus = BusScheduleService(data.busTimetable ?: BusTimetable(emptyList()), data.nsmart,
            JgspSundaySchedule::bundled)
        if (trains.isEmpty()) {
            retainedPosition = position
            if (results.isNestedScrollingEnabled) {
                results.stopScroll()
                results.isNestedScrollingEnabled = false
                scheduleControls.setExpanded(true, false)
            }
            feedAdapter.showEmpty(if (data.loadingRail) R.string.loading_trains else R.string.no_train_schedule)
            return
        }
        if (!results.isNestedScrollingEnabled) results.isNestedScrollingEnabled = true

        val outbound = direction == TravelDirection.FromBelgrade
        val firstBusDate = if (outbound) referenceDate else referenceDate.minusDays(1)
        val firstBusTime = firstBusDate.atStartOfDay(BELGRADE_ZONE).toInstant()
        val lastBusTime = if (outbound) trains.maxOf { train ->
            train.lastStationTime.plus((delays[train.key] ?: 0).toLong(), ChronoUnit.MINUTES)
        }.plus(1, ChronoUnit.DAYS) else trains.maxOf { it.lastStationTime }
        val departures = bus.departures(firstBusTime, lastBusTime, !outbound)
        feedAdapter.showTrains(trains) { train ->
            trainCard(train, reference, now, firstBusTime, departures, bus)
        }
        val savedIndex = position?.let { saved -> trains.indexOfFirst { it.key == saved.key } } ?: -1
        val index = when {
            savedIndex >= 0 -> savedIndex
            position != null -> trains.feedPositionAt(position.time)
            else -> trains.feedPositionAt(reference, timeChoice == TimeChoice.Now && referenceDate == today, delays)
        }
        val offset = if (savedIndex >= 0) position?.offset ?: 0 else 0
        val train = trains[index]
        retainedPosition = FeedPosition(train.key, train.feedTime, offset)
        positionAtSelection = false
        feedLayout.scrollToPositionWithOffset(index, offset)
    }

    private fun updateRefreshButton() {
        val checking = data.checking
        refreshButton.isEnabled = !checking
        refreshButton.text = getString(if (checking) R.string.checking_schedules else R.string.refresh_schedules)
        styleButton(refreshButton, getColor(R.color.md_primary_container), getColor(R.color.md_primary_variant), 16)
        refreshButton.alpha = if (checking) 0.7f else 1f
    }

    private fun trainCard(
        train: ScheduledTrain,
        reference: Instant,
        now: Instant,
        firstBusTime: Instant,
        buses: List<ScheduledBus>,
        busSchedule: BusScheduleService
    ): View {
        val outbound = train.direction == TravelDirection.FromBelgrade
        val manualDelay = delays[train.key] ?: 0
        val passed = train.hasPassed(now, manualDelay)
        val inTransit = outbound && train.belgradeTime < now && !passed
        val delay = if (passed) 0 else manualDelay
        val remembered = if (passed) emptySet() else rememberedBuses[train.key].orEmpty()
        val stations = ConnectionCalculator.forTrain(train, buses, firstBusTime, now, manualDelay, remembered)
        val card = column().apply {
            background = rounded(getColor(R.color.md_surface), 18,
                getColor(if (inTransit) R.color.md_primary else R.color.md_outline))
            setPadding(dp(10), dp(5), dp(10), dp(10))
        }
        val name = "${train.category} ${train.number}"
        val belgrade = getString(if (outbound) R.string.departure_from_belgrade else R.string.arrival_in_belgrade,
            datedTime(train.belgradeTime, reference))
        val transit = when {
            passed -> getString(R.string.train_passed)
            inTransit -> getString(R.string.in_transit)
            else -> null
        }
        val chevron = ImageView(this).apply {
            setImageResource(R.drawable.ic_expand_more)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val titleRow = row().apply {
            addView(text(name, 15f, secondary = true).apply { useWeight(500) }, weight())
            transit?.let { label ->
                addView(text(label, 12f, bold = true).apply {
                    setTextColor(getColor(if (passed) R.color.md_text_secondary else R.color.md_primary_variant))
                    setPadding(dp(7), dp(3), dp(7), dp(3))
                    maxWidth = dp(resources.configuration.screenWidthDp / 2)
                    background = rounded(getColor(if (passed) R.color.md_surface_variant else R.color.md_primary_container), 8)
                }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(5) })
            }
            addView(chevron, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginStart = dp(8) })
        }
        val header = column().apply {
            minimumHeight = dp(48)
            isFocusable = true
            setPadding(dp(3), dp(4), dp(3), dp(3))
            background = RippleDrawable(ColorStateList.valueOf(0x246750A4),
                rounded(getColor(R.color.md_surface), 10), null)
            contentDescription = listOfNotNull(name, train.direction.label, belgrade, transit).joinToString(". ")
            titleRow.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            addView(titleRow, fullWidth())
            addView(trainRoute(train, reference).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            }, fullWidth(4))
        }
        ViewCompat.setAccessibilityDelegate(header, object : AccessibilityDelegateCompat() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = Button::class.java.name
            }
        })
        card.addView(header, fullWidth())
        val details = column()
        card.addView(details, fullWidth(4))
        val visibleBuses = mutableSetOf<String>()

        fun showDetails() {
            val isExpanded = train.key in expanded
            chevron.rotation = if (isExpanded) 180f else 0f
            ViewCompat.setStateDescription(header, getString(if (isExpanded) R.string.train_expanded else R.string.train_collapsed))
            ViewCompat.replaceAccessibilityAction(header, AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK,
                getString(if (isExpanded) R.string.collapse_train else R.string.expand_train)) { view, _ ->
                view.performClick()
            }
            details.removeAllViews()
            visibleBuses.clear()
            stations.entries.sortedBy { train.stationTimes.getValue(it.key) }.forEachIndexed { index, (station, connections) ->
                val missed = if (isExpanded) connections.missed else connections.missed.filter {
                    it.bus.key in remembered && it.minutes < it.bus.trip.line.shortWaitMinutes.first
                }
                val shown = (connections.primary + missed + if (isExpanded) connections.extra else emptyList())
                    .sortedBy { it.bus.departure }
                shown.filter { it.available }.mapTo(visibleBuses) { it.bus.key }
                details.addView(stationSection(train, station, reference, shown, busSchedule, delay, isExpanded,
                    connections.scheduledOnly, connections.scheduledOnly && !passed),
                    fullWidth(if (index == 0) 0 else 7))
            }
            if (outbound && !passed && (isExpanded || delay > 0)) {
                details.addView(delayControls(train.key, delay, visibleBuses), fullWidth(5))
            }
            if (!isExpanded && stations.values.any { it.extra.isNotEmpty() }) {
                val more = button(getString(R.string.more_departures)) {
                    if (details.findFocus() != null) header.requestFocus()
                    header.performClick()
                }.apply {
                    minimumHeight = dp(48)
                    setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_expand_more, 0)
                    compoundDrawablePadding = dp(4)
                    styleButton(this, getColor(R.color.md_surface), getColor(R.color.md_primary_variant), 10)
                }
                details.addView(more, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT).apply { gravity = Gravity.CENTER_HORIZONTAL })
            }
        }
        header.setOnClickListener {
            if (!expanded.add(train.key)) expanded.remove(train.key)
            showDetails()
        }
        showDetails()
        return card
    }

    private fun trainRoute(train: ScheduledTrain, reference: Instant): View {
        val outbound = train.direction == TravelDirection.FromBelgrade
        val clock = trainTime(train.belgradeTime, reference, departure = outbound)
        val noviSad = text(getString(R.string.novi_sad), 16f, secondary = true)
        val arrow = routeArrow()
        if (outbound) {
            val origin = fittingRow(clock, stationName(getString(R.string.belgrade)), gap = 8)
            val destination = row().apply {
                addView(arrow, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(4) })
                addView(noviSad)
            }
            return fittingRow(origin, destination, gap = 8, alignTrailing = true)
        }

        val origin = row().apply {
            addView(noviSad)
            addView(arrow, LinearLayout.LayoutParams(0, dp(16), 1f).apply { marginStart = dp(8) })
        }
        clock.gravity = Gravity.END
        val destination = column().apply {
            gravity = Gravity.END
            addView(clock)
            addView(text(getString(R.string.belgrade_arrival_label), 14f, secondary = true))
        }
        return fittingRow(origin, destination, gap = 8, alignTrailing = true,
            leadingMinimumWidth = naturalWidth(noviSad) + dp(32))
    }

    private fun routeArrow() = object : View(this) {
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = getColor(R.color.md_text_secondary)
            strokeWidth = resources.displayMetrics.density * 1.25f
            strokeCap = Paint.Cap.ROUND
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (width < dp(8)) return
            val center = width / 2f
            val halfLength = minOf((width - dp(2)) / 2f, dp(60).toFloat())
            val end = center + halfLength
            val middle = height / 2f
            val head = dp(4).toFloat()
            canvas.drawLine(center - halfLength, middle, end, middle, stroke)
            canvas.drawLine(end - head, middle - head, end, middle, stroke)
            canvas.drawLine(end - head, middle + head, end, middle, stroke)
        }
    }

    private fun delayControls(key: String, delay: Int, visibleBuses: Set<String>): View = row().apply {
        addView(text(getString(R.string.train_delay, delay), 13f, bold = true), weight())
        addView(button("−5") { adjustDelay(key, -5, visibleBuses) }.apply {
            contentDescription = getString(R.string.reduce_delay)
            isEnabled = delay > 0
            alpha = if (isEnabled) 1f else 0.45f
        })
        addView(button("+5") { adjustDelay(key, 5, visibleBuses) }.apply {
            contentDescription = getString(R.string.increase_delay)
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(4) })
    }

    private fun stationSection(
        train: ScheduledTrain,
        station: Station,
        reference: Instant,
        connections: List<BusConnection>,
        busSchedule: BusScheduleService,
        delay: Int,
        expanded: Boolean,
        scheduledOnly: Boolean,
        showPastLabel: Boolean
    ): View = column().apply {
        background = rounded(getColor(R.color.md_surface_variant), 13)
        setPadding(dp(11), dp(9), dp(11), dp(9))
        val outbound = train.direction == TravelDirection.FromBelgrade
        val instant = train.stationTimes.getValue(station)
        val adjusted = instant.plus(delay.toLong(), ChronoUnit.MINUTES)
        val timeDescription = when {
            !outbound -> R.string.station_departure
            delay > 0 -> R.string.estimated_station_arrival
            else -> R.string.station_arrival
        }
        val clock = trainTime(adjusted, reference, departure = !outbound).apply {
            contentDescription = getString(timeDescription, datedTime(adjusted, reference))
        }
        val stationTitle = column().apply {
            addView(stationName(station.label))
            if (delay > 0) {
                addView(numberText(getString(R.string.scheduled_time, datedTime(instant, reference)), 12f,
                    secondary = true))
            }
            if (showPastLabel) {
                addView(text(getString(R.string.train_passed), 12f, secondary = true))
            }
        }
        val stationHeading = fittingRow(clock, stationTitle, gap = 8)
        val stationHeader = fittingRow(stationHeading, journeyDuration(train.journeyMinutesAt(station)),
            gap = 8, alignTrailing = true)
        addView(stationHeader, fullWidth())
        if (connections.isNotEmpty()) {
            addView(View(this@MainActivity).apply { setBackgroundColor(getColor(R.color.md_outline)) },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply { topMargin = dp(7) })
        }
        if (connections.isEmpty()) {
            val towardsStation = train.direction == TravelDirection.ToBelgrade
            val message = if (!busSchedule.hasSchedule(instant.transitDate(), towardsStation)) R.string.no_bus_schedule
                else R.string.no_connections
            addView(text(getString(message), 12f, secondary = true), fullWidth(5))
        }
        connections.forEachIndexed { index, connection ->
            addView(busRow(connection, reference, expanded, scheduledOnly), fullWidth(if (index == 0) 5 else 2))
        }
    }

    private fun journeyDuration(minutes: Long): View {
        val hours = minutes / 60
        val remainingMinutes = minutes % 60
        val label = when {
            hours == 0L -> getString(R.string.journey_duration_minutes, remainingMinutes)
            remainingMinutes == 0L -> getString(R.string.journey_duration_hours, hours)
            else -> getString(R.string.journey_duration_hours_minutes, hours, remainingMinutes)
        }
        return numberText(label, 13f, secondary = true, fontWeight = 500).apply {
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_journey_clock, 0, 0, 0)
            compoundDrawablePadding = dp(4)
            contentDescription = getString(R.string.scheduled_journey_duration, label)
        }
    }

    private fun busRow(connection: BusConnection, reference: Instant, expanded: Boolean, scheduledOnly: Boolean): View = column().apply {
        val trip = connection.bus.trip
        val departure = connection.bus.departure
        val arrival = connection.estimatedArrival
        val shortTransfer = arrival != null && !connection.available
        val mutedDeparture = scheduledOnly || connection.departedFromOrigin || (arrival == null && !connection.available)
        val aliLine = getString(R.string.alibegovac_line)
        val lineLabel = if (trip.line == BusLine.Alibegovac) aliLine else trip.line.label
        val muted = getColor(R.color.transfer_missed_text)
        val departureTime = numberText(time(departure), 18f, fontWeight = 600).apply {
            if (mutedDeparture) setTextColor(muted)
        }
        val departureClock = timeAndDate(departure, reference, departureTime)
        val times = if (arrival == null) departureClock else {
            val estimate = timeAndDate(arrival, reference,
                numberText(getString(R.string.bus_arrival_estimate_suffix, time(arrival)), 16f, secondary = true))
            estimate.contentDescription = getString(R.string.bus_arrival_estimate_suffix, datedTime(arrival, reference))
            fittingRow(departureClock, estimate, gap = 6)
        }
        val line = text(lineLabel, 14f, bold = true).apply {
            setTextColor(if (mutedDeparture) muted else getColor(R.color.md_primary_variant))
        }
        val lineWidth = maxOf(dp(52), ceil(line.paint.measureText(aliLine)).toInt() + dp(8))
        val lineAndTimes = row().apply {
            gravity = Gravity.TOP
            addView(line, LinearLayout.LayoutParams(lineWidth, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(times, weight())
        }
        val interval = when {
            connection.available || arrival != null -> getString(R.string.transfer_minutes, connection.minutes)
            scheduledOnly -> getString(R.string.scheduled_connection_too_short)
            else -> getString(R.string.missed_connection)
        }
        val wait = numberText(interval, 14f, secondary = true, fontWeight = 500).apply {
            gravity = Gravity.END
            when {
                connection.isShortWait -> setTextColor(getColor(R.color.transfer_short_wait))
                arrival == null && connection.available -> setTextColor(getColor(R.color.transfer_buffer))
                shortTransfer -> setTextColor(getColor(R.color.schedule_warning))
                scheduledOnly -> setTextColor(muted)
                !connection.available -> setTextColor(getColor(R.color.schedule_warning))
                connection.departedFromOrigin -> setTextColor(muted)
                arrival != null -> setTextColor(getColor(R.color.transfer_buffer))
            }
            if (connection.available || arrival != null) {
                val description = when {
                    connection.isShortWait -> R.string.short_wait_minutes
                    arrival == null -> R.string.wait_minutes
                    else -> R.string.buffer_minutes
                }
                contentDescription = getString(description, connection.minutes)
            }
        }
        addView(fittingRow(lineAndTimes, wait, gap = 6, alignTrailing = true,
            leadingMinimumWidth = lineWidth + naturalWidth(departureClock)).apply {
            gravity = Gravity.TOP
            minimumHeight = dp(28)
        }, fullWidth())
        val stop = when {
            trip.line == BusLine.Alibegovac && !expanded -> null
            trip.towardsStation && trip.line == BusLine.Alibegovac ->
                getString(R.string.stop_to_stop, trip.stopName, trip.stationStopName)
            trip.towardsStation || trip.line == BusLine.Alibegovac -> trip.stopName
            else -> null
        }
        stop?.let {
            addView(text(it.replace("-", "-\u200B"), 13f, secondary = true).apply {
                contentDescription = it
                if (mutedDeparture) setTextColor(muted)
            }, fullWidth())
        }
        if (shortTransfer) {
            addView(text(getString(R.string.short_transfer), 12f, secondary = true).apply {
                setTextColor(getColor(R.color.schedule_warning))
            }, fullWidth())
        }
        if (connection.departedFromOrigin) {
            addView(text(getString(R.string.bus_departed_from_origin), 12f, secondary = true), fullWidth())
        }
    }

    private fun emptyState(message: Int): View = text(getString(message), 15f, secondary = true).apply {
        background = rounded(getColor(R.color.md_surface), 17, getColor(R.color.md_outline))
        setPadding(dp(12), dp(14), dp(12), dp(14))
    }

    private fun adjustDelay(key: String, increment: Int, visibleBuses: Set<String>) {
        if (increment > 0) rememberedBuses.getOrPut(key, ::mutableSetOf).addAll(visibleBuses)
        val updated = ((delays[key] ?: 0) + increment).coerceAtLeast(0)
        if (updated == 0) {
            delays.remove(key)
            rememberedBuses.remove(key)
        } else delays[key] = updated
        render()
    }

    private fun datedTime(instant: Instant, reference: Instant): String {
        val date = instant.transitDate()
        return if (date == reference.transitDate()) time(instant)
        else getString(R.string.time_on_date, time(instant), shortDateFormat.format(date))
    }

    private fun time(instant: Instant): String = timeFormat.format(instant.atZone(BELGRADE_ZONE))

    private fun trainTime(instant: Instant, reference: Instant, departure: Boolean) =
        timeAndDate(instant, reference,
            numberText(time(instant), 30f, secondary = !departure, fontWeight = if (departure) 700 else 600))

    private fun timeAndDate(instant: Instant, reference: Instant, digits: TextView) = column().apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        contentDescription = datedTime(instant, reference)
        digits.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(digits, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT))
        val date = instant.transitDate()
        if (date != reference.transitDate()) {
            addView(numberText(shortDateFormat.format(date), 12f, secondary = true).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun stationName(label: String) = text(label, 19f).apply { useWeight(600) }

    private fun numberText(value: String, size: Float, secondary: Boolean = false, fontWeight: Int = 400) =
        text(value, size, secondary = secondary).apply {
            fontFeatureSettings = "tnum"
            includeFontPadding = false
            if (fontWeight != 400) useWeight(fontWeight)
        }

    private fun TextView.useWeight(fontWeight: Int) {
        typeface = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P -> Typeface.create(Typeface.DEFAULT, fontWeight, false)
            fontWeight >= 700 -> Typeface.DEFAULT_BOLD
            else -> Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun row() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }

    private fun naturalWidth(view: View): Int {
        val unspecified = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        view.measure(unspecified, unspecified)
        return view.measuredWidth
    }

    // Keep related values on one row where they fit and stack them at larger font scales.
    private fun fittingRow(
        leading: View,
        trailing: View,
        gap: Int,
        alignTrailing: Boolean = false,
        leadingMinimumWidth: Int? = null
    ): LinearLayout = object : LinearLayout(this) {
        private var stacked: Boolean? = null

        init {
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            addView(leading)
            addView(trailing)
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val stack = MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED &&
                (leadingMinimumWidth ?: naturalWidth(leading)) + dp(gap) + naturalWidth(trailing) >
                MeasureSpec.getSize(widthMeasureSpec)
            if (stacked != stack) {
                stacked = stack
                orientation = if (stack) VERTICAL else HORIZONTAL
                leading.layoutParams = when {
                    stack -> fullWidth()
                    alignTrailing -> weight()
                    else -> LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                }
                trailing.layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    if (stack) {
                        gravity = if (alignTrailing) Gravity.END else Gravity.START
                        topMargin = dp(2)
                    } else {
                        marginStart = dp(gap)
                    }
                }
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }

    private fun fullWidth(top: Int = 0) =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(top) }

    private fun weight() = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)

    private fun text(value: String, size: Float, bold: Boolean = false, secondary: Boolean = false) =
        TextView(this).apply {
            text = value
            textSize = size
            if (bold) typeface = Typeface.DEFAULT_BOLD
            setTextColor(getColor(if (secondary) R.color.md_text_secondary else R.color.md_text_primary))
        }

    private fun button(label: String, action: () -> Unit) = Button(this).apply {
        text = label
        textSize = 13f
        isAllCaps = false
        minWidth = 0
        minimumWidth = dp(48)
        minimumHeight = dp(44)
        setPadding(dp(8), dp(2), dp(8), dp(2))
        setOnClickListener { action() }
        stateListAnimator = null
        styleButton(this, getColor(R.color.md_surface_variant), getColor(R.color.md_primary_variant), 13)
    }

    private fun styleChip(button: Button, selection: Boolean, outline: Boolean = false) {
        button.isSelected = selection
        val fill = if (selection) R.color.md_primary else if (outline) R.color.md_surface else R.color.md_surface_variant
        styleButton(button, getColor(fill),
            getColor(if (selection) R.color.md_on_primary else R.color.md_text_primary), 14, outline && !selection)
        button.typeface = if (selection) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }

    private fun styleButton(button: Button, fill: Int, foreground: Int, radius: Int, outline: Boolean = false) {
        button.setTextColor(foreground)
        button.background = RippleDrawable(ColorStateList.valueOf(0x246750A4),
            rounded(fill, radius, getColor(R.color.md_outline).takeIf { outline }), null)
    }

    private fun rounded(fill: Int, radius: Int, border: Int? = null) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
        border?.let { setStroke(dp(1), it) }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private data class FeedPosition(val key: String, val time: Instant, val offset: Int)

    private data class ScheduleSelection(val direction: TravelDirection, val date: LocalDate, val today: LocalDate)

    private class TrainFeedHolder(val container: FrameLayout) : RecyclerView.ViewHolder(container) {
        var train: ScheduledTrain? = null
    }

    private inner class TrainFeedAdapter : RecyclerView.Adapter<TrainFeedHolder>() {
        private var trains = emptyList<ScheduledTrain>()
        private var emptyMessage = R.string.loading_trains
        private lateinit var createCard: (ScheduledTrain) -> View

        val isEmpty: Boolean get() = trains.isEmpty()

        fun showTrains(items: List<ScheduledTrain>, createCard: (ScheduledTrain) -> View) {
            trains = items
            this.createCard = createCard
            notifyDataSetChanged()
        }

        fun showEmpty(message: Int) {
            trains = emptyList()
            emptyMessage = message
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = trains.size.coerceAtLeast(1)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TrainFeedHolder =
            TrainFeedHolder(FrameLayout(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(9) }
            })

        override fun onBindViewHolder(holder: TrainFeedHolder, position: Int) {
            val train = trains.getOrNull(position)
            holder.train = train
            holder.container.removeAllViews()
            val card = if (train == null) emptyState(emptyMessage) else createCard(train)
            holder.container.addView(card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    private enum class TimeChoice(val label: String, private val fixedTime: LocalTime? = null) {
        Now("Sada"),
        Morning("Jutro", LocalTime.MIDNIGHT),
        Noon("Podne", LocalTime.NOON),
        Evening("Veče", LocalTime.of(18, 0));

        fun reference(now: Instant, date: LocalDate): Instant =
            fixedTime?.let(date::atTransitTime) ?: if (date == now.transitDate()) now
                else date.atTransitTime(now.atZone(BELGRADE_ZONE).toLocalTime().truncatedTo(ChronoUnit.MINUTES))
    }

    private companion object {
        val timeFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
        val shortDateFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("dd.MM.", Locale.ROOT)
        val dateFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("dd.MM.yyyy.", Locale.ROOT)
    }
}
