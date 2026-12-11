package com.vyalov.slobodnavoznja

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant
import java.time.LocalDate

@RunWith(AndroidJUnit4::class)
class RailPdfTableTest {
    private val revision = Instant.parse("2026-12-04T12:00:00Z")

    @Test
    fun readsNextEditionAndAppliesNotesFromTheirOwnColumns() {
        val result = RailPdfTable.read(fixture(), "next", revision)
        assertEquals(DateRange(LocalDate.parse("2026-12-13"), LocalDate.parse("2027-12-11")), result.validity)
        val overnight = result.trips.single { it.number == "32420" }
        val direct = result.trips.single { it.number == "12640" }
        val towardBelgrade = result.trips.single { it.number == "12541" }
        assertEquals(23 * 3600 + 24 * 60, overnight.belgrade.departure)
        assertEquals(24 * 3600 + 31 * 60, overnight.stations.getValue(Station.Tps).arrival)
        assertNull(overnight.stations.getValue(Station.Tps).departure)
        assertFalse(Station.Petrovaradin in direct.stations)
        assertFalse(direct.rule.runsOn(LocalDate.parse("2026-12-13")))
        assertTrue(direct.rule.runsOn(LocalDate.parse("2026-12-14")))
        assertFalse(direct.rule.runsOn(LocalDate.parse("2027-01-01")))
        assertEquals(6 * 3600 + 37 * 60, towardBelgrade.stations.getValue(Station.Tps).arrival)
        assertEquals(6 * 3600 + 38 * 60, towardBelgrade.stations.getValue(Station.Tps).departure)
        val next = RailSchedule(emptyList()).accepting(result)
        assertNull(next.activeOn(LocalDate.parse("2026-12-12")))
        assertEquals(result, next.activeOn(LocalDate.parse("2026-12-13")))
    }

    @Test
    fun missingFootnoteRejectsEditionInsteadOfInventingCalendar() {
        assertThrows(IllegalStateException::class.java) {
            RailPdfTable.read(fixture(note = ""), "next", revision)
        }
    }

    @Test
    fun anUnrecognizedCalendarRuleRejectsEdition() {
        assertThrows(IllegalArgumentException::class.java) {
            RailPdfTable.read(fixture(note = "❶ ne saobraća u vreme posebnog režima"), "next", revision)
        }
    }

    @Test
    fun datedExceptionsAndClosedSeasonsAreRespected() {
        val explicit = RailPdfTable.read(fixture(note = "❶ saobraća samo 15. XII 2026. i 16. XII 2026."),
            "next", revision)
        val direct = explicit.trips.single { it.number == "12640" }
        assertFalse(direct.rule.runsOn(LocalDate.parse("2026-12-14")))
        assertTrue(direct.rule.runsOn(LocalDate.parse("2026-12-15")))
        assertTrue(direct.rule.runsOn(LocalDate.parse("2026-12-16")))
        assertFalse(direct.rule.runsOn(LocalDate.parse("2026-12-17")))

        val closed = RailPdfTable.read(fixture(note = "❶ saobraća od 13.VI do 14. IX 2026.g."),
            "next", revision)
        assertTrue(closed.trips.none { it.number == "12640" })
    }

    private fun fixture(note: String = "❶ ne saobraća subotom, nedeljom i državnim praznikom"): List<List<PdfGlyph>> {
        val common = arrayOf(
            arrayOf("Vrsta voza", "Re", "IR"),
            arrayOf("Broj voza", "32420", "12640"),
            arrayOf("Kalendar saobraćaja", "", "❶"),
            arrayOf("Beograd centar", "23 24", "4 57"),
            arrayOf("Petrovaradin", "0 23", "│"),
            arrayOf("Novi Sad TPS", "0 31", "5 48"),
            arrayOf("Novi Sad TPS", "", "5 49"),
            arrayOf(note),
            arrayOf("13. XII 2026. - 11. XII 2027.")
        )
        return listOf(
            glyphs(arrayOf("Beograd centar - Petrovaradin - Subotica"), *common),
            glyphs(
                arrayOf("Subotica - Petrovaradin - Beograd centar"),
                arrayOf("Vrsta voza", "IC"),
                arrayOf("Broj voza", "12541"),
                arrayOf("Kalendar saobraćaja"),
                arrayOf("TPS Novi Sad dolazak", "6 37"),
                arrayOf("TPS Novi Sad polazak", "6 38"),
                arrayOf("Petrovaradin", "6 47"),
                arrayOf("Beograd centar", "7 25")
            )
        )
    }

    private fun glyphs(vararg rows: Array<String>): List<PdfGlyph> = rows.flatMapIndexed { y, cells ->
        cells.mapIndexedNotNull { column, value ->
            if (value.isBlank()) return@mapIndexedNotNull null
            val width = value.length * 4.0
            val x = if (column == 0) 30.0 else 110.0 + 50 * column - width / 2
            PdfGlyph(value, x, y * 10.0, width)
        }
    }
}
