package com.readingtracker.data

import android.content.Context
import androidx.room.withTransaction
import com.readingtracker.service.ReaderScreen
import androidx.core.app.NotificationManagerCompat
import com.readingtracker.widget.WidgetUpdater

/** Общие действия над книгой: из трекера, уведомления, карточки. */
object BookActions {

    const val DAY_MS = 24 * 60 * 60 * 1000L
    const val WEEK_MS = 7 * DAY_MS
    const val THREE_WEEKS_MS = 21 * DAY_MS

    fun notificationId(bookId: Long) = 2000 + (bookId % 100_000).toInt()

    /** Правило дат для статуса. */
    fun applyStatus(book: Book, status: String): Book {
        val now = System.currentTimeMillis()
        val endDate = when (status) {
            Book.STATUS_FINISHED, Book.STATUS_ABANDONED -> book.endDate ?: now
            Book.STATUS_READING, Book.STATUS_REREADING, Book.STATUS_PAUSED -> null
            else -> book.endDate
        }
        return book.copy(
            status = status,
            endDate = endDate,
            needsStatusCheck = if (status == Book.STATUS_READING) book.needsStatusCheck else false,
            statusAskAt = if (status == Book.STATUS_READING) book.statusAskAt else null
        )
    }

    suspend fun setStatus(context: Context, bookId: Long, status: String) {
        val db = AppDatabase.getInstance(context)
        db.withTransaction {
            val book = db.bookDao().getBookById(bookId) ?: return@withTransaction
            if (status == Book.STATUS_REREADING && book.status != Book.STATUS_REREADING) {
                startReread(context, book)
            } else {
                val updated = applyStatus(book, status)
                db.bookDao().updateBook(updated)
                syncLastReading(context, updated)
            }
        }
        NotificationManagerCompat.from(context).cancel(notificationId(bookId))
        WidgetUpdater.update(context)
    }

    /** Последнее прочтение повторяет статус и дату окончания книги. */
    suspend fun syncLastReading(context: Context, book: Book) {
        val dao = AppDatabase.getInstance(context).readingDao()
        val last = dao.forBook(book.id).lastOrNull() ?: return
        if (last.status != book.status || last.endDate != book.endDate)
            dao.update(last.copy(status = book.status, endDate = book.endDate))
    }

    /**
     * «Перечитываю». У книги с карточкой прежнее чтение становится первым прочтением
     * (недочитанное — брошенным), с этой минуты идёт новое.
     */
    suspend fun startReread(context: Context, book: Book, now: Long = System.currentTimeMillis()) {
        val db = AppDatabase.getInstance(context)
        db.withTransaction {
            val current = db.bookDao().getBookById(book.id) ?: return@withTransaction
            if (current.status != Book.STATUS_REREADING) appendReading(db, current, now)
        }
    }

    private suspend fun appendReading(db: AppDatabase, book: Book, now: Long) {
        val dao = db.readingDao()
        val rs = dao.forBook(book.id)
        val closedStatus = if (book.status == Book.STATUS_FINISHED || book.status == Book.STATUS_ABANDONED) book.status
            else Book.STATUS_ABANDONED
        if (rs.isEmpty()) {
            dao.insert(Reading(bookId = book.id, number = 1, startDate = book.startDate,
                endDate = book.endDate ?: now, status = closedStatus, reread = false))
        } else {
            val last = rs.last()
            dao.update(last.copy(endDate = book.endDate ?: now, status = closedStatus))
        }
        dao.insert(Reading(bookId = book.id, number = (rs.maxOfOrNull { it.number } ?: 1) + 1,
            startDate = now, status = Book.STATUS_REREADING, reread = true))
        db.bookDao().updateBook(book.copy(status = Book.STATUS_REREADING, endDate = null,
            needsStatusCheck = false, statusAskAt = null))
    }

    /** Новая карточка сразу с «Перечитываю»: одно прочтение, но в статистику перечитываний. */
    suspend fun markNewAsReread(context: Context, bookId: Long) {
        val db = AppDatabase.getInstance(context)
        val book = db.bookDao().getBookById(bookId) ?: return
        if (db.readingDao().forBook(bookId).isNotEmpty()) return
        db.readingDao().insert(Reading(bookId = bookId, number = 1, startDate = book.startDate,
            endDate = book.endDate, status = book.status, reread = true))
    }

    /** «Позже»: спросить снова через неделю. */
    suspend fun askLater(context: Context, bookId: Long) {
        val db = AppDatabase.getInstance(context)
        db.bookDao().deferQuestion(bookId, System.currentTimeMillis() + WEEK_MS)
        NotificationManagerCompat.from(context).cancel(notificationId(bookId))
    }

    /** «Читаю одновременно»: новая книга не повод спрашивать; дальше — обычное правило трёх недель. */
    suspend fun readingTogether(context: Context, bookId: Long) {
        val db = AppDatabase.getInstance(context)
        db.bookDao().deferNewBookQuestion(bookId, System.currentTimeMillis() + THREE_WEEKS_MS)
        NotificationManagerCompat.from(context).cancel(notificationId(bookId))
    }

    suspend fun delete(context: Context, bookId: Long) {
        val db = AppDatabase.getInstance(context)
        val book = db.bookDao().getBookById(bookId) ?: return
        db.sessionDao().deleteForBook(bookId)
        db.readingDao().deleteForBook(bookId)
        db.quoteDao().deleteForBook(bookId)
        db.bookDao().deleteBook(book)
        NotificationManagerCompat.from(context).cancel(notificationId(bookId))
        WidgetUpdater.update(context)
    }

    /**
     * Новая книга из читалки или файла. Если такая уже есть — возвращает её.
     * У предыдущей книги без статуса появляется вопрос «дочитана?» в трекере.
     */
    suspend fun addNewBook(context: Context, title: String, author: String, pkg: String, appName: String): Long {
        val db = AppDatabase.getInstance(context)
        val id = db.withTransaction {
            existing(db, title, author)?.id ?: insertNew(db, title, author, pkg, appName)
        }
        WidgetUpdater.update(context)
        return id
    }

    suspend fun existing(db: AppDatabase, title: String, author: String): Book? {
        db.bookDao().findBook(title, author)?.let { return it }
        val key = ReaderScreen.normalize(title)
        if (key.isEmpty()) return null
        val name = ReaderScreen.normalize(author)
        return db.bookDao().getAllBooksSync().firstOrNull {
            ReaderScreen.normalize(it.title) == key && ReaderScreen.normalize(it.author) == name
        }
    }

    private suspend fun insertNew(db: AppDatabase, title: String, author: String, pkg: String, appName: String): Long {
        val previousId = db.sessionDao().getLastBookIdAnyApp()
        val newId = db.bookDao().insertBook(
            Book(title = title, author = author, appPackage = pkg, appName = appName)
        )
        if (previousId != null && previousId != newId) {
            val prev = db.bookDao().getBookById(previousId)
            if (prev != null && prev.status == Book.STATUS_READING) {
                db.bookDao().updateBook(prev.copy(needsStatusCheck = true, statusAskAt = null))
            }
        }
        return newId
    }

    /** Сколько календарных дней книга в работе (включая первый и последний). */
    fun daysOnBook(book: Book, now: Long = System.currentTimeMillis()): Int {
        val end = book.endDate ?: now
        fun day(ms: Long) = java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
        return (day(end).toEpochDay() - day(book.startDate).toEpochDay()).toInt().coerceAtLeast(0) + 1
    }

    fun isStatusDue(book: Book, now: Long = System.currentTimeMillis()): Boolean =
        book.status == Book.STATUS_READING &&
            (book.needsStatusCheck || book.startDate <= now - THREE_WEEKS_MS) &&
            (book.statusAskAt == null || book.statusAskAt <= now)
}
