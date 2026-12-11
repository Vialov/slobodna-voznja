package com.vyalov.slobodnavoznja

import java.time.LocalDate
import java.time.LocalTime

internal object JgspSundaySchedule {
    private const val URL = "https://www.gspns.rs/red-voznje"
    private val bundledValidity = DateRange(LocalDate.parse("2026-10-01"), LocalDate.parse("2026-12-19"))
    private val bundledOutbound = (
        "00:00 04:30 05:10 05:50 06:30 06:57 07:24 07:50 08:17 08:44 09:10 09:37 10:04 10:30 " +
        "10:57 11:24 11:50 12:17 12:44 13:10 13:37 14:04 14:30 14:57 15:24 15:50 16:17 16:44 " +
        "17:10 17:37 18:04 18:30 18:57 19:24 20:04 20:44 21:24 22:04 22:44 23:22"
    ).split(' ').map(LocalTime::parse)
    private val bundledInbound = (
        "00:00 04:30 05:10 05:50 06:17 06:44 07:10 07:37 08:04 08:30 08:57 09:24 09:50 10:17 " +
        "10:44 11:10 11:37 12:04 12:30 12:57 13:24 13:50 14:17 14:44 15:10 15:37 16:04 16:30 " +
        "16:57 17:24 17:50 18:17 18:44 19:24 20:04 20:44 21:24 22:04 22:44 23:22"
    ).split(' ').map(LocalTime::parse)

    private val editionSelect = Regex("""<select\b[^>]*\bid=['"]vaziod['"][^>]*>(.*?)</select>""", RegexOption.DOT_MATCHES_ALL)
    private val editionOption = Regex("""<option\b[^>]*\bvalue=['"](\d{4}-\d{2}-\d{2})['"]""")
    private val table = Regex("""<table\b[^>]*\bclass=['"][^'"]*tabela-polasci[^'"]*['"][^>]*>(.*?)</table>""",
        RegexOption.DOT_MATCHES_ALL)
    private val column = Regex("""<td\b[^>]*\bwidth=['"]50%['"][^>]*>(.*?)</td>""", RegexOption.DOT_MATCHES_ALL)
    private val hour = Regex("""<br\s*/?>\s*<b>\s*(\d{2})\s*</b>(.*?)(?=<br\s*/?>|$)""", RegexOption.DOT_MATCHES_ALL)
    private val minute = Regex("""<span\b[^>]*>\s*(\d{2})\s*<""")

    fun bundled(key: BusDay): List<BusTrip>? = if (key.usesJgspSunday && key.date in bundledValidity) {
        trips(key, if (key.towardsStation) bundledInbound else bundledOutbound)
    } else null

    fun fetch(key: BusDay): List<BusTrip> {
        val page = readScheduleHtml("$URL/gradski?selected_lang=lat")
        val edition = editionOn(page, key.date)
        return parse(key, readScheduleHtml("$URL/ispis-polazaka?rv=rvg&vaziod=$edition&dan=N&linija%5B%5D=3."))
    }

    fun editionOn(html: String, date: LocalDate): LocalDate {
        val options = requireNotNull(editionSelect.find(html)).groupValues[1]
        return requireNotNull(editionOption.findAll(options)
            .map { LocalDate.parse(it.groupValues[1]) }.filter { it <= date }.maxOrNull())
    }

    fun parse(key: BusDay, html: String): List<BusTrip> {
        val body = requireNotNull(table.find(html)).groupValues[1]
        val columns = column.findAll(body).map { it.groupValues[1] }.toList()
        require(columns.size == 2)
        val selected = columns[if (key.towardsStation) 1 else 0]
        val times = hour.findAll(selected).flatMap { row ->
            val minutes = minute.findAll(row.groupValues[2]).toList()
            require(minutes.isNotEmpty())
            minutes.asSequence().map { LocalTime.parse("${row.groupValues[1]}:${it.groupValues[1]}") }
        }.distinct().sorted().toList()
        require(times.isNotEmpty())
        return trips(key, times)
    }

    private fun trips(key: BusDay, times: List<LocalTime>): List<BusTrip> {
        val origin = if (key.towardsStation) "Janka Čmelika-Oblačića Rada" else "Petrovaradin-Okretnica"
        return times.map { time ->
            val id = "${key.routeId}_${time.toString().replace(":", "")}"
            BusTrip(id, key.line, key.towardsStation, "", time.toSecondOfDay(), origin,
                "Petrovaradin-Železnička stanica")
        }
    }
}
