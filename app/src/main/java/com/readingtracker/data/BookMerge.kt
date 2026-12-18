package com.readingtracker.data

import androidx.room.withTransaction
import com.readingtracker.service.ReaderScreen
import com.readingtracker.stats.StatsCalc
import java.time.LocalDate

object BookMerge {
    fun similar(a: Book, b: Book): Boolean {
        fun close(x: String, y: String) = ReaderScreen.normalize(x) == ReaderScreen.normalize(y) ||
            ReaderScreen.possibleTypo(x, y)
        return a.id != b.id && a.title.isNotBlank() && b.title.isNotBlank() &&
            close(a.title, b.title) && (a.author.isBlank() || b.author.isBlank() || close(a.author, b.author))
    }

    suspend fun combine(db: AppDatabase, keep: Book, other: Book, fields: Book): Boolean = db.withTransaction {
        val pair = listOf(keep, other)
        if (keep.id == other.id || pair.any { db.bookDao().getBookById(it.id) != it ||
                db.sessionDao().getSessionsForBook(it.id).any { s -> s.endTime == null } }) return@withTransaction false
        val days = sortedMapOf<LocalDate, Long>()
        val history = pair.flatMap { b ->
            StatsCalc.manualDays(b) { day, minutes -> days[day] = (days[day] ?: 0L) + minutes }
            db.readingDao().forBook(b.id).ifEmpty {
                listOf(Reading(bookId = b.id, number = 1, startDate = b.startDate,
                    status = b.status, endDate = b.endDate, reread = b.status == Book.STATUS_REREADING))
            }.let { rs -> rs.dropLast(1) + rs.last().copy(status = b.status, endDate = b.endDate) }
        }.sortedBy { it.startDate }
        val last = history.last()
        val merged = fields.copy(id = keep.id, startDate = history.first().startDate,
            status = last.status, endDate = last.endDate,
            manualMinutes = pair.sumOf { it.manualMinutes }, allocation = StatsCalc.encodeDays(days),
            totalMinutes = pair.sumOf { it.totalMinutes },
            notes = pair.map { it.notes }.filter { it.isNotBlank() }.distinct().joinToString("\n\n"),
            genres = Book.joinGenres(pair.flatMap { Book.splitGenres(it.genres) }))
        db.bookDao().updateBook(merged)
        pair.forEach { db.readingDao().deleteForBook(it.id) }
        db.readingDao().insertAll(history.mapIndexed { i, r ->
            r.copy(id = 0, number = i + 1, bookId = keep.id)
        })
        db.sessionDao().move(other.id, keep.id)
        db.quoteDao().move(other.id, keep.id)
        db.bookDao().deleteBook(other)
        true
    }
}
