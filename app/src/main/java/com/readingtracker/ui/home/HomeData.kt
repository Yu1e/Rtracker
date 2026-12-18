package com.readingtracker.ui.home

import com.readingtracker.data.Book
import com.readingtracker.data.Reading
import com.readingtracker.data.ReadingSession
import com.readingtracker.data.Readings
import com.readingtracker.stats.StatsCalc
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/** Всё, что показывает главный экран. */
data class HomeData(
    val today: LocalDate,
    val dayNumber: Int,
    /** Скользящие 7 дней: сегодня всегда последний справа. */
    val week: IntArray,
    val todayIndex: Int,
    /** Подписи дней под столбиками: «пт», «сб» … сегодняшний последний. */
    val weekLabels: List<String>,
    val book: Book?,
    /** Читаемые книги для стопки: первая — сверху (читалась последней), не больше трёх. */
    val reading: List<Book>,
    val bookMinutes: Long,
    val activeDays: Int,
    val finishedThisMonth: List<Book>,
    /** Призраков на полке: сколько книг во временных статусах (не больше четырёх). */
    val ghosts: Int,
    /** Книги во временном статусе — читаются или отложены: число после плюса над полкой. */
    val pending: Int,
    val todayMinutes: Long,
    val streak: Int,
    val glassSeed: Long,
    val record: Int
) {
    companion object {
        private val DAY_SHORT = arrayOf("пн", "вт", "ср", "чт", "пт", "сб", "вс")
        private val zone: ZoneId get() = ZoneId.systemDefault()
        private fun Long.toDate(): LocalDate = Instant.ofEpochMilli(this).atZone(zone).toLocalDate()

        fun compute(books: List<Book>, sessions: List<ReadingSession>, readings: List<Reading> = emptyList(),
                    now: Long = System.currentTimeMillis(), topId: Long? = null): HomeData {
            // На полке и в итогах каждая карточка учитывается один раз.
            val byReading = books
            val st = StatsCalc.compute(byReading, sessions, now)
            val today = st.today

            val first7 = today.minusDays(6)
            val week = IntArray(7) { (st.dayMinutes[first7.plusDays(it.toLong())] ?: 0L).toInt() }
            val weekLabels = (0 until 7).map { DAY_SHORT[first7.plusDays(it.toLong()).dayOfWeek.value - 1] }

            // № дня: статистика ведётся непрерывно с первого дня
            val first = listOfNotNull(
                sessions.minOfOrNull { it.startTime }?.toDate(),
                books.minOfOrNull { it.startDate }?.toDate()
            ).minOrNull() ?: today
            val dayNumber = (ChronoUnit.DAYS.between(first, today) + 1).toInt().coerceAtLeast(1)

            // Книги «сейчас читаю»: сверху та, что читалась последней
            val lastRead = HashMap<Long, Long>()
            for (s in sessions) lastRead[s.bookId] = maxOf(lastRead[s.bookId] ?: 0L, s.endTime ?: s.startTime)
            val readingAll = books.filter { Book.isReading(it.status) }
                .sortedByDescending { lastRead[it.id] ?: it.startDate }
            // В стопке три самые свежие; та, что дольше всех не открывалась, остаётся только в «книгах»
            val recent = readingAll.take(3)
            val index = recent.indexOfFirst { it.id == topId }.coerceAtLeast(0)
            val reading = recent.drop(index) + recent.take(index)
            val book = reading.firstOrNull()

            var bookMinutes = 0L
            var activeDays = 0
            if (book != null) {
                val current = Readings.parts(book, readings, sessions, now).lastOrNull()
                val from = current?.reading?.startDate ?: Long.MIN_VALUE
                val own = sessions.filter { it.bookId == book.id && it.startTime >= from }
                bookMinutes = current?.minutes ?: maxOf(book.totalMinutes, own.sumOf { Readings.sessionMinutes(it, now) })
                activeDays = StatsCalc.compute(listOf(book), own, now).dayMinutes.count { (day, m) ->
                    m > 0 && (current == null || day >= from.toDate())
                }
            }

            val monthStart = today.withDayOfMonth(1)
            val finished = byReading.filter {
                it.status == Book.STATUS_FINISHED && it.endDate != null &&
                    !it.endDate.toDate().isBefore(monthStart) && !it.endDate.toDate().isAfter(today)
            }.sortedBy { it.endDate }

            // Пустой витраж уже принадлежит следующей серии. До первого заполнения
            // его рисунок определяется последним днём чтения ДО перерыва.
            val lastDay = if (st.readToday) today else today.minusDays(1)
            val streakStart = lastDay.minusDays(st.currentStreak.toLong() - 1)
            val glassSeed = if (st.currentStreak <= StainedGlassView.CELLS) {
                val previous = st.dayMinutes.asSequence()
                    .filter { (day, minutes) -> minutes > 0 && day < streakStart }
                    .maxOfOrNull { it.key }
                -(previous?.toEpochDay() ?: 0L)
            } else {
                lastDay.toEpochDay() - (st.currentStreak - 1) % StainedGlassView.CELLS
            }
            val pending = books.count { Book.isOpen(it.status) }

            return HomeData(
                today = today,
                dayNumber = dayNumber,
                week = week,
                todayIndex = 6,
                weekLabels = weekLabels,
                book = book,
                reading = reading,
                bookMinutes = bookMinutes,
                activeDays = activeDays,
                finishedThisMonth = finished,
                ghosts = pending.coerceAtMost(4),
                pending = pending,
                todayMinutes = st.todayMinutes,
                streak = st.currentStreak,
                glassSeed = glassSeed,
                record = maxOf(st.bestStreak, st.currentStreak)
            )
        }

    }
}
