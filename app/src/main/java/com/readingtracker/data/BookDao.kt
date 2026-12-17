package com.readingtracker.data

import androidx.lifecycle.LiveData
import androidx.room.*

@Dao
interface BookDao {

    @Query("SELECT * FROM books ORDER BY startDate DESC")
    fun getAllBooks(): LiveData<List<Book>>

    @Query("SELECT * FROM books ORDER BY startDate DESC")
    suspend fun getAllBooksSync(): List<Book>

    @Query("SELECT * FROM books WHERE id = :id")
    suspend fun getBookById(id: Long): Book?

    @Query("SELECT * FROM books WHERE id = :id")
    fun observeBook(id: Long): LiveData<Book?>

    @Query("SELECT * FROM books WHERE title = :title AND author = :author LIMIT 1")
    suspend fun findBook(title: String, author: String): Book?

    @Query("SELECT DISTINCT author FROM books WHERE author != '' ORDER BY author")
    suspend fun getAllAuthors(): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertBook(book: Book): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(books: List<Book>)

    @Update
    suspend fun updateBook(book: Book)

    @Query("UPDATE books SET totalMinutes = totalMinutes + :minutes WHERE id = :id")
    suspend fun addMinutes(id: Long, minutes: Long)

    @Query("UPDATE books SET genres = :genres WHERE id = :id AND TRIM(genres) = ''")
    suspend fun fillGenres(id: Long, genres: String)

    @Query("UPDATE books SET lastNotifiedAt = :now WHERE id = :id")
    suspend fun markNotified(id: Long, now: Long)

    @Query("UPDATE books SET statusAskAt = :untilTime WHERE id = :id AND status = 'reading'")
    suspend fun deferQuestion(id: Long, untilTime: Long)

    @Query("UPDATE books SET statusAskAt = :untilTime, needsStatusCheck = 0 WHERE id = :id AND status = 'reading'")
    suspend fun deferNewBookQuestion(id: Long, untilTime: Long)

    @Delete
    suspend fun deleteBook(book: Book)

    /** Страницы из читалки: отдельным запросом, чтобы не затереть время, которое пишет служба. */
    @Query("UPDATE books SET pagesRead = :read, pagesTotal = :total WHERE id = :id")
    suspend fun setPages(id: Long, read: Int, total: Int)

    /** Адрес книги «В интернете» (последняя открытая часть). */
    @Query("UPDATE books SET url = :url WHERE id = :id")
    suspend fun setUrl(id: Long, url: String)

    @Query("UPDATE books SET author = :author WHERE id = :id AND author = ''")
    suspend fun fillAuthor(id: Long, author: String)

    @Query("DELETE FROM books")
    suspend fun deleteAll()

    /**
     * Книги, о статусе которых пора спросить в трекере:
     * без статуса и (начата новая после неё, или прошло 3 недели), и срок «позже» истёк.
     */
    @Query("""
        SELECT * FROM books
        WHERE status = 'reading'
          AND (needsStatusCheck = 1 OR startDate <= :threeWeeksAgo)
          AND (statusAskAt IS NULL OR statusAskAt <= :now)
        ORDER BY startDate ASC
    """)
    suspend fun getBooksToAsk(threeWeeksAgo: Long, now: Long): List<Book>

    /** Для уведомлений: только правило трёх недель. */
    @Query("""
        SELECT * FROM books
        WHERE status = 'reading'
          AND startDate <= :threeWeeksAgo
          AND (statusAskAt IS NULL OR statusAskAt <= :now)
          AND (lastNotifiedAt IS NULL OR lastNotifiedAt <= :weekAgo)
    """)
    suspend fun getBooksToNotify(threeWeeksAgo: Long, now: Long, weekAgo: Long): List<Book>
}
