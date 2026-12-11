package com.vyalov.slobodnavoznja

import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import java.io.File
import java.text.Normalizer
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.util.Locale
import kotlin.math.abs

internal object RailPdfImporter {
    fun read(file: File, sha256: String, lastModified: Instant?): RailEdition =
        PDDocument.load(file, MemoryUsageSetting.setupMixed(8_000_000)).use { document ->
            require(document.numberOfPages in 1..40) { "Nevažeći broj stranica u PDF-u" }
            val extractor = PositionExtractor()
            extractor.getText(document)
            val info = document.documentInformation
            val revision = (info.modificationDate ?: info.creationDate)?.timeInMillis?.let(Instant::ofEpochMilli)
            RailPdfTable.read(extractor.pages, sha256, revision ?: lastModified)
        }

    private class PositionExtractor : PDFTextStripper() {
        val pages = mutableListOf<List<PdfGlyph>>()
        private var currentPage = mutableListOf<PdfGlyph>()

        init {
            sortByPosition = true
        }

        override fun startPage(page: PDPage) {
            currentPage = mutableListOf()
            super.startPage(page)
        }

        override fun writeString(text: String, textPositions: MutableList<TextPosition>) {
            textPositions.forEach { position ->
                val value = position.unicode
                if (value.isNotBlank()) {
                    currentPage += PdfGlyph(value, position.xDirAdj.toDouble(), position.yDirAdj.toDouble(),
                        position.widthDirAdj.toDouble())
                }
            }
        }

        override fun endPage(page: PDPage) {
            pages += currentPage.toList()
            super.endPage(page)
        }
    }
}

internal data class PdfGlyph(val text: String, val x: Double, val y: Double, val width: Double) {
    val center: Double get() = x + width / 2
}

internal object RailPdfTable {
    fun read(pages: List<List<PdfGlyph>>, sha256: String, revisionAt: Instant?): RailEdition {
        val tables = pages.mapNotNull { page ->
            val rows = rows(page)
            val title = rows.firstOrNull { row ->
                val text = row.text.normalized()
                "beograd centar" in text && "petrovaradin" in text &&
                    ('-' in text || '–' in text || '→' in text)
            } ?: return@mapNotNull null
            val titleText = title.text.normalized()
            val direction = if (titleText.indexOf("beograd centar") < titleText.indexOf("petrovaradin")) {
                TravelDirection.FromBelgrade
            } else TravelDirection.ToBelgrade
            PdfTablePage(direction, rows.filter { it.y > title.y })
        }
        require(tables.map { it.direction }.toSet().size == TravelDirection.entries.size) {
            "PDF ne sadrži obe tabele za Beograd i Novi Sad"
        }
        val periods = tables.flatMap { page -> page.rows.mapNotNull { period(it.text) } }.toSet()
        require(periods.size == 1) { "Period važenja nije jednoznačan" }
        val validity = periods.single()
        require(validity.end.toEpochDay() - validity.start.toEpochDay() <= 740) { "Nevažeći PDF period" }

        val parsed = tables.flatMap { table ->
            val notes = table.rows.flatMap { row -> footnotes(row.text) }.toMap()
            val directionNotes = tables.filter { it.direction == table.direction }
                .flatMap { other -> other.rows.flatMap { row -> footnotes(row.text) } }
                .groupBy({ it.first }, { it.second })
            parseColumns(table, validity) { mark ->
                notes[mark] ?: directionNotes[mark]?.distinct()?.singleOrNull()
            }
        }
        val trips = parsed.distinct()
        require(trips.groupBy { it.direction to it.number }.values.all { versions ->
            if (versions.size == 1) true else periodDays(validity).none { date ->
                versions.count { it.rule.runsOn(date) } > 1
            }
        }) { "U PDF-u ima suprotstavljenih vremena za isti voz" }
        require(TravelDirection.entries.all { direction -> Station.entries.all { station ->
            trips.any { trip -> trip.direction == direction && station in trip.stations }
        } }) { "Nedostaje potvrđen polazak ili dolazak za jednu od stanica" }
        return RailEdition(validity, revisionAt, sha256, trips)
    }

    private fun parseColumns(
        table: PdfTablePage,
        validity: DateRange,
        note: (String) -> String?
    ): List<TrainTrip> {
        val numberRow = table.rows.single { it.text.normalized().startsWith("broj voza") }
        val anchorWords = numberRow.words().filter { it.text.matches(Regex("\\d{3,7}")) }
        require(anchorWords.isNotEmpty() && anchorWords.map { it.text }.distinct().size == anchorWords.size)
        val firstColumn = anchorWords.first().center
        val gap = anchorWords.zipWithNext { a, b -> b.center - a.center }.minOrNull() ?: 32.0
        require(gap >= 14) { "Kolone brojeva vozova se preklapaju" }
        val labelBoundary = firstColumn - minOf(16.0, gap / 2)
        fun label(row: PdfRow): String = row.textBefore(labelBoundary).normalized()

        val categoryRow = table.rows.single { label(it) == "vrsta voza" }
        val calendarRow = table.rows.singleOrNull { label(it) == "kalendar saobracaja" }
        val targetRows = table.rows.filter { it.y > numberRow.y }
            .mapNotNull { row -> stopLabel(label(row))?.let { it to row } }
            .groupBy({ it.first }, { it.second })
        require(targetRows.keys.containsAll(RailStop.entries)) {
            "Nedostaje red stanice u smeru ${table.direction.label}"
        }
        require(targetRows.values.all { it.size in 1..2 }) { "Nejasni redovi za dolazak i polazak" }
        val chronologicalRows = targetRows.flatMap { (stop, stopRows) ->
            stopRows.map { row -> StopRow(stop, row) }
        }.sortedBy { it.row.y }
        val outbound = table.direction == TravelDirection.FromBelgrade

        return anchorWords.mapIndexedNotNull { index, anchor ->
            val left = if (index == 0) labelBoundary else (anchorWords[index - 1].center + anchor.center) / 2
            val right = if (index == anchorWords.lastIndex) anchor.center + 24
                else (anchor.center + anchorWords[index + 1].center) / 2
            fun cell(row: PdfRow): String = row.textBetween(left, right)
            val category = cell(categoryRow)
            require(category.matches(Regex("[\\p{L}][\\p{L}0-9]{0,11}"))) {
                "Nepoznata vrsta voza ${anchor.text}: $category"
            }
            val rawClocks = chronologicalRows.associateWith { parseTime(cell(it.row)) }
            fun relevantClock(stop: RailStop, departure: Boolean): ClockCell? {
                val entries = chronologicalRows.filter { it.stop == stop }
                return rawClocks[if (departure) entries.last() else entries.first()]
            }
            if (relevantClock(RailStop.Belgrade, outbound) == null ||
                listOf(RailStop.Petrovaradin, RailStop.Tps).none { relevantClock(it, !outbound) != null }) {
                return@mapIndexedNotNull null
            }
            val rule = calendarRow?.let { cell(it) }.orEmpty().split(Regex("[\\s,;/]+"))
                .filter(String::isNotEmpty)
                .fold(TrainRule()) { result, mark ->
                    val description = note(mark) ?: error("Nedostaje fusnota $mark za voz ${anchor.text}")
                    applyNote(result, description, validity)
                }
            if (periodDays(validity).none(rule::runsOn)) return@mapIndexedNotNull null
            require(rawClocks.values.none { it?.marked == true }) {
                "Nepoznata oznaka vremena za voz ${anchor.text}"
            }

            var previous = -1
            val clockValues = rawClocks.mapValues { (_, time) ->
                time?.let {
                    var seconds = it.seconds
                    while (seconds < previous) seconds += SECONDS_PER_DAY
                    require(previous < 0 || seconds - previous <= 6 * 3600) {
                        "Nevažeći redosled vremena voza ${anchor.text}"
                    }
                    previous = seconds
                    seconds
                }
            }
            fun stopClock(stop: RailStop): StopClock {
                val entries = chronologicalRows.filter { it.stop == stop }
                return StopClock(clockValues[entries.first()], clockValues[entries.last()])
            }
            val belgrade = stopClock(RailStop.Belgrade)
            val stations = mapOf(
                Station.Petrovaradin to stopClock(RailStop.Petrovaradin),
                Station.Tps to stopClock(RailStop.Tps)
            ).filterValues { if (outbound) it.arrival != null else it.departure != null }
            TrainTrip(table.direction, anchor.text, category, belgrade, stations, rule)
        }
    }

    private fun rows(glyphs: List<PdfGlyph>): List<PdfRow> {
        val groups = mutableListOf<MutableList<PdfGlyph>>()
        glyphs.sortedBy { it.y }.forEach { glyph ->
            val row = groups.lastOrNull()?.takeIf { abs(it.first().y - glyph.y) <= 2.0 }
                ?: mutableListOf<PdfGlyph>().also(groups::add)
            if (row.none { it.text == glyph.text && abs(it.x - glyph.x) <= 1.25 }) row += glyph
        }
        return groups.map { PdfRow(it.first().y, it.sortedBy(PdfGlyph::x)) }
    }

    private fun stopLabel(label: String): RailStop? {
        val station = label.removeSuffix(" dolazak").removeSuffix(" polazak").trimEnd()
        return when (station) {
            "beograd centar" -> RailStop.Belgrade
            "petrovaradin" -> RailStop.Petrovaradin
            "novi sad tps", "tps novi sad" -> RailStop.Tps
            else -> null
        }
    }

    private fun period(text: String): DateRange? {
        val match = periodPattern.find(text) ?: return null
        val first = dateParts(match.groupValues[1])
        val last = dateParts(match.groupValues[2])
        if (first.year == null && last.year == null) return null
        return range(first, last, first.year ?: last.year!!, last.year ?: first.year!!)
    }

    private fun range(first: DateParts, last: DateParts, firstYear: Int, lastYear: Int): DateRange {
        val crossesYear = first.month * 32 + first.day > last.month * 32 + last.day
        val start = first.date(if (crossesYear && first.year == null && last.year != null) lastYear - 1 else firstYear)
        val end = last.date(if (crossesYear && last.year == null) firstYear + 1 else lastYear)
        return DateRange(start, end)
    }

    private fun footnotes(text: String): List<Pair<String, String>> {
        if (!Regex("^\\s*$noteMark\\s+").containsMatchIn(text)) return emptyList()
        val matches = Regex("($noteMark)\\s+(.+?)(?=\\s+$noteMark\\s+|$)").findAll(text)
        return matches.map { it.groupValues[1] to it.groupValues[2].trim() }.toList()
    }

    private fun applyNote(rule: TrainRule, description: String, validity: DateRange): TrainRule {
        val text = description.normalized().replace(Regex("\\s+"), " ").trim().trimEnd('.')
        val excluded = text.startsWith("ne saobraca ")
        val operates = text.startsWith("saobraca ")
        require(excluded || operates) { "Nepoznata fusnota: $description" }
        val dates = datePattern.findAll(text).map { dateParts(it.value) }.toList()
        if (dates.isNotEmpty()) {
            val explicit = Regex("^(ne )?saobraca (samo )?(dana )?$dateSyntax(,? (i )?$dateSyntax)*$")
            if (explicit.matches(text)) {
                val entries = dates.map { it.inPeriod(validity) }.toSet()
                return if (excluded) rule.copy(excludedDates = rule.excludedDates + entries)
                else rule.copy(onlyDates = rule.onlyDates + entries)
            }
            if (operates && Regex("^saobraca od $dateSyntax do $dateSyntax( ?g)?$").matches(text)) {
                val first = dates.first()
                val last = dates.last()
                val startYear = first.year ?: last.year ?: first.inPeriod(validity).year
                val endYear = last.year ?: startYear
                val range = range(first, last, startYear, endYear)
                return rule.copy(startsOn = maxOf(rule.startsOn ?: range.start, range.start),
                    endsOn = minOf(rule.endsOn ?: range.end, range.end))
            }
            if (operates && Regex("^saobraca (od|do) $dateSyntax( ?g)?$").matches(text)) {
                val date = dates.single().inPeriod(validity)
                return if (text.startsWith("saobraca od ")) rule.copy(startsOn = maxOf(rule.startsOn ?: date, date))
                else rule.copy(endsOn = minOf(rule.endsOn ?: date, date))
            }
            error("Nepoznata kalendarska fusnota: $description")
        }

        val words = text.removePrefix(if (excluded) "ne saobraca " else "saobraca ")
            .removePrefix("samo ")
        val beforeHoliday = "dan pre drzavnog praznika" in words
        val stateHoliday = Regex("drzavnim? praznikom|drzavnim praznicima").containsMatchIn(words)
        val religiousHoliday = Regex("verskim? praznikom|verskim praznicima").containsMatchIn(words)
        val weekDays = weekNames.filterKeys { weekday -> Regex("\\b$weekday\\b").containsMatchIn(words) }
            .values.flatten().toSet()
        val rest = words
            .replace("dan pre drzavnog praznika", "")
            .replace(Regex("drzavnim? praznikom|drzavnim praznicima|verskim? praznikom|verskim praznicima"), "")
            .replace(Regex("\\b(${weekNames.keys.joinToString("|")}|i)\\b"), "")
            .replace(Regex("[ ,]"), "")
        require(rest.isEmpty() && (weekDays.isNotEmpty() || beforeHoliday || stateHoliday || religiousHoliday)) {
            "Nepoznata kalendarska fusnota: $description"
        }
        return if (excluded) {
            rule.copy(excludedDays = rule.excludedDays + weekDays,
                excludesStateHolidays = rule.excludesStateHolidays || stateHoliday,
                excludesBeforeStateHolidays = rule.excludesBeforeStateHolidays || beforeHoliday,
                excludesReligiousHolidays = rule.excludesReligiousHolidays || religiousHoliday)
        } else {
            require(!beforeHoliday && !stateHoliday && !religiousHoliday)
            rule.copy(onlyDays = rule.onlyDays + weekDays)
        }
    }

    private fun parseTime(value: String): ClockCell? {
        if (value.isBlank() || value.all { it in "│|—–- " }) return null
        val match = clockPattern.matchEntire(value) ?: error("Nevažeće vreme u PDF-u: $value")
        val (hour, minute, mark) = match.destructured
        require(hour.toInt() in 0..47 && minute.toInt() in 0..59)
        return ClockCell(hour.toInt() * 3600 + minute.toInt() * 60, mark.isNotEmpty())
    }

    private fun dateParts(raw: String): DateParts {
        val match = datePattern.matchEntire(raw.trim()) ?: error("Nevažeći datum u PDF-u: $raw")
        val (day, month, year) = match.destructured
        return DateParts(day.toInt(), month.toIntOrNull() ?: romanMonths.indexOf(month.uppercase(Locale.ROOT)) + 1,
            year.toIntOrNull())
    }

    private fun periodDays(range: DateRange) =
        generateSequence(range.start) { date -> date.plusDays(1).takeIf { it <= range.end } }

    private fun String.normalized() =
        Normalizer.normalize(lowercase(Locale.ROOT), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
            .replace(Regex("\\s+"), " ").trim()

    private class PdfRow(val y: Double, private val glyphs: List<PdfGlyph>) {
        val text: String get() = join(glyphs)
        fun textBefore(boundary: Double): String = join(glyphs.filter { it.center < boundary })
        fun textBetween(left: Double, right: Double): String = join(glyphs.filter { it.center in left..<right })

        fun words(): List<PdfWord> {
            val words = mutableListOf<MutableList<PdfGlyph>>()
            glyphs.forEach { glyph ->
                val previous = words.lastOrNull()?.lastOrNull()
                if (previous != null && glyph.x - (previous.x + previous.width) <= 1.2) {
                    words.last().add(glyph)
                } else words.add(mutableListOf(glyph))
            }
            return words.map { word ->
                PdfWord(word.joinToString("") { it.text }, (word.first().x + word.last().x + word.last().width) / 2)
            }
        }

        private fun join(chars: List<PdfGlyph>): String = buildString {
            var previous: PdfGlyph? = null
            for (glyph in chars) {
                previous?.let { if (glyph.x - (it.x + it.width) > 1.2) append(' ') }
                append(glyph.text)
                previous = glyph
            }
        }.trim()
    }

    private enum class RailStop { Belgrade, Petrovaradin, Tps }
    private data class PdfTablePage(val direction: TravelDirection, val rows: List<PdfRow>)
    private data class PdfWord(val text: String, val center: Double)
    private data class StopRow(val stop: RailStop, val row: PdfRow)
    private data class ClockCell(val seconds: Int, val marked: Boolean)
    private data class DateParts(val day: Int, val month: Int, val year: Int?) {
        fun date(defaultYear: Int): LocalDate = LocalDate.of(year ?: defaultYear, month, day)

        fun inPeriod(period: DateRange): LocalDate {
            if (year != null) return date(year)
            val startYear = date(period.start.year)
            return if (startYear < period.start && period.start.year != period.end.year) date(period.end.year)
                else startYear
        }
    }

    private val romanMonths = "I II III IV V VI VII VIII IX X XI XII".split(' ')
    private const val monthSyntax = "(?:[IVXivx]{1,4}|[0-9]{1,2})"
    private const val dateSyntax = "\\d{1,2}\\.\\s*$monthSyntax\\s*\\.?\\s*(?:\\d{4}\\s*\\.?)?"
    private val datePattern = Regex("(\\d{1,2})\\.\\s*($monthSyntax)\\s*\\.?\\s*(\\d{4})?\\s*\\.?",
        RegexOption.IGNORE_CASE)
    private val periodPattern = Regex("($dateSyntax)\\s*[-–—]\\s*($dateSyntax)", RegexOption.IGNORE_CASE)
    private val clockPattern = Regex("(\\d{1,2})[\\s:.]*(\\d{2})\\s*([*†‡]?)")
    private const val noteMark = "(?:[❶-❿①-⑳*†‡]|[0-9]{1,2}\\))"
    private val weekNames = mapOf(
        "ponedeljkom" to listOf(DayOfWeek.MONDAY),
        "utorkom" to listOf(DayOfWeek.TUESDAY),
        "sredom" to listOf(DayOfWeek.WEDNESDAY),
        "cetvrtkom" to listOf(DayOfWeek.THURSDAY),
        "petkom" to listOf(DayOfWeek.FRIDAY),
        "subotom" to listOf(DayOfWeek.SATURDAY),
        "nedeljom" to listOf(DayOfWeek.SUNDAY),
        "vikendom" to listOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY),
        "radnim danima" to DayOfWeek.entries.take(5)
    )
}
