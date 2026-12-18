package com.readingtracker

import com.readingtracker.data.*
import com.readingtracker.export.*
import com.readingtracker.service.QuoteText
import com.readingtracker.service.ReaderScreen
import com.readingtracker.stats.StatsCalc
import com.readingtracker.ui.home.HomeData
import com.readingtracker.ui.home.placeLongRow
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class RegressionTest {
    private val date = LocalDate.of(2026, 12, 1)
    private fun at(day: LocalDate = date) = day.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private val now = at() + 12 * 3600000L
    private val book = Book(1, "Тест", "Автор", Book.PKG_PAPER, "Бумажная книга", startDate = at())
    private fun manual(minutes: Long) = book.copy(manualMinutes = minutes, totalMinutes = minutes)

    @Test fun manualAndTimedMinutesAreCountedOnce() {
        val session = ReadingSession(bookId = 1, startTime = at(), endTime = at() + 900000, appPackage = "paper")
        val b = manual(120).copy(totalMinutes = 135)
        val s = StatsCalc.compute(listOf(b), listOf(session), now)
        assertEquals(135L, s.todayMinutes)
        assertEquals(135L, s.weekMinutes)
        assertEquals(135L, s.monthMinutes)
        assertEquals(135L, s.totalMinutes)
        assertEquals(135L, s.weekdayMinutes.sum())
        assertEquals(15L, s.hourMinutes.sum())
        assertEquals(1, s.currentStreak)
    }

    @Test fun twoManualEntriesReachHomeAndCalendar() {
        val done = manual(15).copy(id = 2, status = Book.STATUS_FINISHED, endDate = at())
        val home = HomeData.compute(listOf(manual(120), done), emptyList(), now = now)
        assertEquals(135, home.week.last())
        assertEquals(135L, home.todayMinutes)
        assertEquals(1, home.streak)
        assertEquals(1, home.finishedThisMonth.size)
    }

    @Test fun manualMinutesPreserveTotalOverMonthBoundary() {
        val b = manual(10).copy(startDate = at(date.minusDays(2)), endDate = at(), status = Book.STATUS_FINISHED)
        val s = StatsCalc.compute(listOf(b), emptyList(), now)
        assertEquals(10L, s.dayMinutes.values.sum())
        assertEquals(7L, s.prevMonthMinutes)
        assertEquals(3L, s.monthMinutes)
        assertEquals(3, s.currentStreak)
    }

    @Test fun exportDaysIncludeManualTime() {
        val job = ExportJob(false, setOf(Book.STATUS_READING), emptyList(), TagPlace.LAST,
            from = date, to = date, parts = setOf(StatsPart.DAYS, StatsPart.SUMMARY), csv = true)
        val output = Exporter.build(job, listOf(manual(120)), emptyList())
        assertTrue(output.any { it.text.contains("2026-12-01;вт;120") })
    }

    @Test fun currentCardWinsOverStaleLastStatusWithoutErasingHistory() {
        val b = manual(15).copy(status = Book.STATUS_FINISHED, endDate = at())
        val old = Reading(bookId = 1, number = 1, startDate = at(date.minusDays(5)),
            endDate = at(date.minusDays(2)), status = Book.STATUS_ABANDONED, reread = false)
        val latest = old.copy(number = 2, startDate = at(), endDate = null, reread = true)
        val sessions = listOf(ReadingSession(bookId = 1, startTime = at(), endTime = at() + 60000, appPackage = "paper"))
        val reads = listOf(old, latest)
        val expanded = Readings.expand(listOf(b), sessions, reads, now)
        assertEquals(listOf(Book.STATUS_ABANDONED, Book.STATUS_FINISHED), expanded.map { it.status })
        assertEquals(16L, expanded.sumOf { it.totalMinutes })
        assertEquals(sessions, Readings.sessionsWithStatus(listOf(b), sessions, reads, setOf(Book.STATUS_FINISHED)))
        assertTrue(Readings.sessionsWithStatus(listOf(b), sessions, reads, setOf(Book.STATUS_ABANDONED)).isEmpty())
    }

    @Test fun shelfAndStackUseDifferentLimits() {
        val books = (1L..3L).map { book.copy(id = it) } + book.copy(id = 4, status = Book.STATUS_PAUSED)
        val home = HomeData.compute(books, emptyList(), now = now)
        assertEquals(0, home.finishedThisMonth.size)
        assertEquals(4, home.pending)
        assertEquals(3, home.reading.size)
        assertTrue(home.reading.none { it.id == 4L })
    }

    @Test fun glassOnlyChangesAtCycleBoundaryOrReset() {
        fun home(n: Int, after: Int = 0): HomeData {
            val b = manual(n.toLong()).copy(status = Book.STATUS_FINISHED, endDate = at(date.plusDays(n - 1L)))
            return HomeData.compute(listOf(b), emptyList(), now = at(date.plusDays(n - 1L + after)))
        }
        assertEquals(home(1).glassSeed, home(30).glassSeed)
        assertEquals(home(30).glassSeed, home(30, 1).glassSeed)
        assertNotEquals(home(30).glassSeed, home(31).glassSeed)
        assertNotEquals(home(30).glassSeed, home(30, 2).glassSeed)
        assertEquals(home(30, 2).glassSeed, home(30, 4).glassSeed)
    }

    @Test fun datesInOneMonthAndAcrossMonths() {
        val b = book.copy(status = Book.STATUS_FINISHED, endDate = at(date.plusDays(6)))
        assertEquals("1–7 декабря 2026", Exporter.whenText(b))
        assertEquals("30 ноября — 7 декабря 2026", Exporter.whenText(b.copy(startDate = at(date.minusDays(1)))))
        assertEquals("1 декабря 2026", Exporter.whenText(b.copy(endDate = at())))
        assertEquals(2, BookActions.daysOnBook(b.copy(startDate = at() - 1, endDate = at())))
    }

    @Test fun titleMatchingIgnoresCaseQuotesAndSpaces() {
        assertTrue(ReaderScreen.sameTitle("«Ёж   и  лес»", "еж и ЛЕС"))
        assertFalse(ReaderScreen.sameTitle("Том один", "Том два"))
    }

    @Test fun oneTypoOnlySuggestsACandidate() {
        assertTrue(ReaderScreen.possibleTypo("Зелёный лес", "Зелёный лсе"))
        assertTrue(ReaderScreen.possibleTypo("Короткая сказка", "Корткая сказка"))
        assertFalse(ReaderScreen.possibleTypo("Том номер 1", "Том номер 2"))
        assertFalse(ReaderScreen.possibleTypo("Лес", "Лис"))
        assertFalse(ReaderScreen.possibleTypo("Зелёный лес", "Красный лес"))
    }

    @Test fun quoteHeaderRemovedOnlyAtStart() {
        val body = "Длинный абзац с текстом страницы, который нужно оставить."
        val parts = QuoteText.withoutHeader(listOf("/ Тест /", body, "Тест"), "Тест")
        assertEquals(listOf(body, "Тест"), parts)
        assertEquals(listOf(body), QuoteText.withoutHeader(listOf("/ Тест / $body"), "Тест"))
        assertEquals(listOf("Тест продолжается"), QuoteText.withoutHeader(listOf("Тест продолжается"), "Тест"))
        assertTrue(QuoteText.usablePage(parts))
        assertFalse(QuoteText.usablePage(emptyList()))
        assertFalse(QuoteText.usablePage(listOf("Копировать")))
    }

    @Test fun explicitDaysSurvivePeriodFilterAndInvalidDataFallsBack() {
        val d = date.minusDays(2)
        val b = manual(80).copy(startDate=at(d), endDate=at(),
            allocation=StatsCalc.encodeDays(mapOf(d to 25L,date to 55L)))
        val s = StatsCalc.compute(listOf(b), emptyList(), now)
        assertEquals(55L,s.todayMinutes)
        assertEquals(25L,s.dayMinutes[d])
        assertEquals(80L,s.totalMinutes)
        val fallback = StatsCalc.compute(listOf(b.copy(allocation="bad")),emptyList(),now)
        assertEquals(26L,fallback.todayMinutes)
        assertEquals(80L,fallback.totalMinutes)
    }

    @Test fun stackCanRotateBothWaysWithoutChangingShelf() {
        val books = (1L..4).map { book.copy(id=it,startDate=at()+it) }
        val rotated = HomeData.compute(books,emptyList(),now=now,topId=2)
        assertEquals(listOf(2L,4L,3L),rotated.reading.map { it.id })
        assertEquals(2L,rotated.book?.id)
        assertEquals(4,rotated.pending)
        assertEquals(4L,HomeData.compute(books,emptyList(),now=now,topId=1).book?.id)
    }

    @Test fun oneCardDespiteTwoAttempts() {
        val b = book.copy(status=Book.STATUS_FINISHED,endDate=now)
        val attempts = listOf(Reading(1,1,1,at()-1000,at(),Book.STATUS_ABANDONED,false),
            Reading(2,1,2,at(),now,Book.STATUS_FINISHED,true))
        val job = ExportJob(false,setOf(Book.STATUS_FINISHED,Book.STATUS_ABANDONED),emptyList(),TagPlace.LAST,
            from=date,to=date,parts=setOf(StatsPart.SUMMARY))
        val body = Exporter.build(job,listOf(b),emptyList(),attempts).first().text
        assertTrue(body.contains("книг брошено | 0"))
        assertTrue(body.contains("книг дочитано | 1"))
        assertEquals(2,Readings.parts(b,attempts,emptyList()).size)
    }

    @Test fun mixedExportRespectsNotesQuotesAndHiddenFields() {
        val all = listOf(book,book.copy(id=2,title="Б",notes="Пометка"),book.copy(id=3,title="В"))
        val job = ExportJob(true,setOf(Book.STATUS_READING),emptyList(),TagPlace.LAST,
            fields=BookField.values().toSet(),mixed=true)
        val quotes = listOf(Quote(bookId=3,text="Слова"))
        val files = Exporter.build(job,all,emptyList(),quotes=quotes)
        assertEquals(3,files.size)
        val list = files.first().text
        assertTrue(list.contains("Тест") && list.contains("[[Б]]") && list.contains("[[В]]"))
        assertFalse(list.contains("Пометка"))
        assertTrue(files.single { it.name=="Б.md" }.text.contains("Пометка"))
        assertTrue(files.single { it.name=="В.md" }.text.contains("Слова"))
        val limited = Exporter.build(job.copy(fields=setOf(BookField.MAIN)),all,emptyList(),quotes=quotes)
        assertEquals(1,limited.size)
        assertFalse(limited.first().text.contains("Пометка"))
    }

    @Test fun returningAfterGapIsMeasuredByEmptyDays() {
        val b = manual(80).copy(allocation=StatsCalc.encodeDays(mapOf(date.minusDays(8) to 25L,date to 55L)))
        assertEquals(7L, com.readingtracker.rewards.Achievements.longestPause(b,emptyList()))
    }

    @Test fun authorSpellingAndMultipleDevices() {
        val a = book.copy(title="Стихотворения",author="Полонская")
        assertTrue(BookMerge.similar(a,a.copy(id=2,author="Полонскаа", appPackage="custom")))
        assertFalse(BookMerge.similar(a,a.copy(id=3,author="Иванов")))
    }

    @Test fun emptyGlassAndFirstDayAfterBreakHaveTheSamePattern() {
        val yesterday = manual(15).copy(startDate=at(date.minusDays(3)))
        val empty = HomeData.compute(listOf(yesterday), emptyList(), now=now)
        val first = HomeData.compute(listOf(yesterday, manual(5).copy(id=2)), emptyList(), now=now)
        assertEquals(0, empty.streak)
        assertEquals(1, first.streak)
        assertEquals(empty.glassSeed, first.glassSeed)
        assertEquals(HomeData.compute(emptyList(),emptyList(),now=now).glassSeed,
            HomeData.compute(listOf(manual(10)),emptyList(),now=now).glassSeed)
    }

    @Test fun secondGlassStaysUntilSixtyDays() {
        fun seed(n: Int): Long {
            val end = at(date.plusDays(n - 1L))
            val b = manual(n.toLong()).copy(status=Book.STATUS_FINISHED, endDate=end)
            return HomeData.compute(listOf(b),emptyList(),now=end).glassSeed
        }
        assertEquals(seed(31),seed(60))
        assertNotEquals(seed(60),seed(61))
    }

    @Test fun shelfCountsEveryOpenBookIncludingPausedAndRereading() {
        val open = (1L..10).map { book.copy(id=it, status=when(it) {
            in 1L..6L -> Book.STATUS_PAUSED
            7L -> Book.STATUS_REREADING
            else -> Book.STATUS_READING
        }) }
        val finished = (11L..18).map { book.copy(id=it, status=Book.STATUS_FINISHED, endDate=now) }
        val home = HomeData.compute(open + finished,emptyList(),now=now)
        assertEquals(8,home.finishedThisMonth.size)
        assertEquals(10,home.pending)
        assertEquals(3,home.reading.size)
    }

    @Test fun everyOpenBookHasItsOwnSpaceInLongRows() {
        for (n in listOf(5, 6, 8, 10, 20, 40)) for (scale in listOf(1f, 0.6f)) {
            var drawn = 0
            var previousLeft = 94f
            val left = placeLongRow(n, 94f, scale, kotlin.random.Random(12)) { x, w, h, angle ->
                assertTrue(x + h * kotlin.math.sin(Math.toRadians(angle.toDouble())) < previousLeft)
                previousLeft = x - w
                drawn++
            }
            assertEquals(n, drawn)
            assertEquals(previousLeft, left, 0.001f)
            val measured = placeLongRow(n, 0f, scale, kotlin.random.Random(12)) { _, _, _, _ -> }
            assertEquals(94f - left, -measured, 0.001f)
        }
    }

    @Test fun datesKeepBothYearsAndIgnoreTimeWithinADay() {
        val b = book.copy(status=Book.STATUS_FINISHED, endDate=now)
        assertEquals("1 декабря 2026", Exporter.whenText(b))
        assertEquals("31 декабря 2025 — 1 декабря 2026",
            Exporter.whenText(b.copy(startDate=at(LocalDate.of(2025,12,31)))))
    }

    @Test fun quotePreservesRepetitionsAwayFromPageBoundary() {
        val a = QuoteText.cleanPage(listOf("Да.", "Когда?", "Да."), false)
        assertEquals("Да.\n\nКогда?\n\nДа.", a)
        val b = "Да.\n\nСейчас.\n\nКогда?"
        val m = QuoteText.merge(a,b,true)
        assertEquals("$a\n\nСейчас.\n\nКогда?", m.text)
        assertEquals(b, m.text.substring(m.pageStart,m.pageEnd))
        assertEquals(0,m.shift)
        assertEquals(m.text,QuoteText.merge(m.text,b,true).text)
    }

    @Test fun quoteCanGrowAtEitherEndAndKeepsSelection() {
        val left = "Один.\n\nДва.\n\nТри."
        val right = "Два.\n\nТри.\n\nЧетыре."
        val m = QuoteText.merge(right,left,false)
        assertEquals("Один.\n\n$right",m.text)
        assertEquals(m.text,QuoteText.merge(left,right,true).text)
        assertEquals(left,m.text.substring(m.pageStart,m.pageEnd))
        assertEquals(right,m.text.substring(m.shift))
        assertEquals(0,QuoteText.merge(m.text,left,false).shift)
        assertEquals("Не тут.\n\nтут.",QuoteText.merge("Не тут.","тут.",true).text)
        assertEquals("тут.\n\nтут. И там.",QuoteText.merge("тут. И там.","тут.",false).text)
    }

    @Test fun sequentialPagesKeepExactOrder() {
        var buf = "0"
        for (i in 1..100) {
            val page = "${i - 1}\n\n$i"
            val m = QuoteText.merge(buf,page,true)
            assertEquals(page,m.text.substring(m.pageStart,m.pageEnd))
            buf = m.text
        }
        assertEquals((0..100).joinToString("\n\n"),buf)
    }
}
