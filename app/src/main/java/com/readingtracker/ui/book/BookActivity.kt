package com.readingtracker.ui.book

import android.app.DatePickerDialog
import androidx.room.withTransaction
import com.readingtracker.service.ManualTimer
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.*
import com.readingtracker.data.BookMerge
import com.readingtracker.stats.StatsCalc
import java.time.LocalDate
import androidx.core.widget.doAfterTextChanged
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.readingtracker.Constants
import com.readingtracker.data.AppDatabase
import com.readingtracker.data.Book
import com.readingtracker.data.BookActions
import com.readingtracker.databinding.ActivityBookBinding
import com.readingtracker.widget.WidgetUpdater
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.*

/** Карточка книги: просмотр, правка, ручное добавление. */
class BookActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_BOOK_ID = "book_id"

        fun open(context: Context, bookId: Long) {
            context.startActivity(Intent(context, BookActivity::class.java)
                .putExtra(EXTRA_BOOK_ID, bookId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }

        fun create(context: Context) {
            context.startActivity(Intent(context, BookActivity::class.java))
        }
    }

    private lateinit var b: ActivityBookBinding
    private val db by lazy { AppDatabase.getInstance(this) }
    private val fmt = SimpleDateFormat("d MMMM yyyy", Locale("ru"))

    private var book: Book? = null
    private var startDate = System.currentTimeMillis()
    private var endDate: Long? = null
    private lateinit var sources: List<Pair<String, String>>
    private var allocation = ""
    private var allocatedTotal = 0L
    private val custom by lazy { getSharedPreferences("sources", MODE_PRIVATE) }

    private fun listSources(selected: Pair<String, String>?) {
        val names = custom.getStringSet("names", emptySet()).orEmpty().toMutableSet()
        if (selected?.second == "custom") names.add(selected.first)
        sources = Constants.sourceOptions(this) + names.sorted().map { it to "custom" }
        b.spSource.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, sources.map { it.first })
        if (selected != null) b.spSource.setSelection(sources.indexOf(selected).coerceAtLeast(0))
    }

    private fun ownSource() {
        val old = sources.getOrNull(b.spSource.selectedItemPosition)?.takeIf { it.second == "custom" }?.first
        val field = EditText(this).apply { hint = "Название устройства или источника"; setSingleLine(); setText(old) }
        val dialog = AlertDialog.Builder(this).setTitle("Свой источник").setView(field)
            .setPositiveButton("Добавить", null).setNegativeButton("Отмена", null)
        if (old != null) dialog.setNeutralButton("Переименовать", null)
        val d = dialog.show()
        fun store(rename: Boolean) {
            val name = field.text.toString().trim()
            if (name.isBlank() || sources.any { it.first.equals(name, true) && it.first != old }) {
                field.error = "Нужно уникальное название"; return
            }
            val names = custom.getStringSet("names", emptySet()).orEmpty().toMutableSet()
            if (rename && old != null) names.remove(old)
            names.add(name)
            custom.edit().putStringSet("names", names).apply()
            listSources(name to "custom")
            d.dismiss()
        }
        d.getButton(-1).setOnClickListener { store(false) }
        if (old != null) d.getButton(-3).setOnClickListener { store(true) }
    }

    private fun editDays() {
        fun date(t: Long) = java.time.Instant.ofEpochMilli(t).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
        val total = manualFromFields()
        val temp = Book(title="",author="",appName="",appPackage="",startDate=startDate,endDate=endDate,
            manualMinutes=total,allocation=allocation.takeIf { total == allocatedTotal }.orEmpty())
        val days = sortedMapOf<LocalDate,Long>()
        StatsCalc.manualDays(temp) { day, m -> days[day] = m }
        val start = date(startDate)
        val end = date(endDate ?: System.currentTimeMillis())
        val count = (end.toEpochDay() - start.toEpochDay() + 1).coerceIn(1,3660)
        for (i in 0 until count) days.putIfAbsent(start.plusDays(i), 0L)
        val dates = days.keys.toList()
        val list = ListView(this).apply { setItemsCanFocus(true) }
        list.adapter = object : BaseAdapter() {
            override fun getCount() = dates.size
            override fun getItem(i: Int) = dates[i]
            override fun getItemId(i: Int) = i.toLong()
            override fun getView(i: Int, v: View?, parent: android.view.ViewGroup): View {
                val day = dates[i]
                val row = LinearLayout(this@BookActivity).apply { setPadding(36,4,36,4); gravity = android.view.Gravity.CENTER_VERTICAL }
                row.addView(TextView(row.context).apply { text = day.format(java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy")) },
                    LinearLayout.LayoutParams(0,-2,1f))
                row.addView(EditText(row.context).apply {
                    inputType = android.text.InputType.TYPE_CLASS_NUMBER
                    filters = arrayOf(android.text.InputFilter.LengthFilter(7))
                    setText(days.getValue(day).toString())
                    setSelectAllOnFocus(true)
                    doAfterTextChanged { days[day] = it.toString().toLongOrNull() ?: 0L }
                },LinearLayout.LayoutParams(0,-2,1f))
                return row
            }
        }
        AlertDialog.Builder(this).setTitle("Минуты по дням").setView(list)
            .setPositiveButton("Применить") { _, _ ->
                allocation = StatsCalc.encodeDays(days)
                allocatedTotal = days.values.sum()
                b.etManualHours.setText((allocatedTotal / 60).toString())
                b.etManualMinutes.setText((allocatedTotal % 60).toString())
            }.setNeutralButton("Поровну") { _, _ -> allocation = "" }
            .setNegativeButton("Отмена",null).show()
    }

    private fun selectMerge(a: Book) = lifecycleScope.launch {
        val candidates = db.bookDao().getAllBooksSync().filter { it.id != a.id }
            .sortedByDescending { BookMerge.similar(a,it) }
        if (candidates.isEmpty()) {
            Toast.makeText(this@BookActivity,"Других карточек нет",Toast.LENGTH_SHORT).show()
            return@launch
        }
        AlertDialog.Builder(this@BookActivity).setTitle("С какой книгой объединить?")
            .setItems(candidates.map { Book.displayName(it) + "\n" + it.appName + " · " + fmt.format(Date(it.startDate)) }.toTypedArray()) { _, i ->
                confirmMerge(a, candidates[i])
            }.show()
    }

    private fun confirmMerge(a: Book, other: Book) {
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32,8,32,8) }
        fun pick(label: String, x: String, y: String): () -> Boolean {
            if (x == y) return { false }
            panel.addView(TextView(this).apply { text = label })
            val spinner = Spinner(this).apply {
                adapter = ArrayAdapter(this@BookActivity, android.R.layout.simple_spinner_dropdown_item,
                    listOf(x,y).map { it.ifBlank { "—" } })
                if (x.isBlank()) setSelection(1)
            }
            panel.addView(spinner)
            return { spinner.selectedItemPosition == 1 }
        }
        val title = pick("Название",a.title,other.title)
        val author = pick("Автор",a.author,other.author)
        val source = pick("Источник",a.appName,other.appName)
        val url = pick("Адрес",a.url,other.url)
        val rating = pick("Оценка",a.rating?.toString().orEmpty(),other.rating?.toString().orEmpty())
        val pages = pick("Страницы","${a.pagesRead}/${a.pagesTotal}","${other.pagesRead}/${other.pagesTotal}")
        panel.addView(TextView(this).apply {
            text = "Останется одна карточка. История, жанры, цитаты и заметки сохранятся. Время сложится (${formatMinutes(a.totalMinutes + other.totalMinutes)}). Статус — по последнему прочтению. Несохранённые правки формы пропадут."
        })
        AlertDialog.Builder(this).setTitle("Объединить сохранённые карточки?")
            .setView(ScrollView(this).apply { addView(panel) })
            .setNegativeButton("Отмена",null).setPositiveButton("Объединить") { _, _ ->
                val selected = a.copy(title=if(title()) other.title else a.title,
                    author=if(author()) other.author else a.author,
                    rating=if(rating()) other.rating else a.rating,
                    url=if(url()) other.url else a.url,
                    appName=if(source()) other.appName else a.appName, appPackage=if(source()) other.appPackage else a.appPackage,
                    pagesRead=if(pages()) other.pagesRead else a.pagesRead, pagesTotal=if(pages()) other.pagesTotal else a.pagesTotal)
                lifecycleScope.launch {
                    if (listOf(a,other).any { ManualTimer.isRunningFor(it.id) || com.readingtracker.service.ReadingTrackerService.currentBookId == it.id } || !BookMerge.combine(db,a,other,selected)) {
                        Toast.makeText(this@BookActivity,"Останови таймер и открой карточку заново",Toast.LENGTH_LONG).show()
                    } else {
                        androidx.core.app.NotificationManagerCompat.from(this@BookActivity).cancel(BookActions.notificationId(other.id))
                        WidgetUpdater.update(this@BookActivity)
                        finish()
                        open(this@BookActivity,a.id)
                    }
                }
            }.show()
    }

    private var status = Book.STATUS_READING
    private var genres = mutableListOf<String>()
    private val tiles by lazy {
        listOf(b.stReading to Book.STATUS_READING, b.stFinished to Book.STATUS_FINISHED,
            b.stPaused to Book.STATUS_PAUSED, b.stAbandoned to Book.STATUS_ABANDONED,
            b.stRereading to Book.STATUS_REREADING)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        com.readingtracker.ui.RtTheme.apply(this)
        super.onCreate(savedInstanceState)
        b = ActivityBookBinding.inflate(layoutInflater)
        setContentView(b.root)

        listSources(null)
        b.ownSource.setOnClickListener { ownSource() }
        b.days.setOnClickListener { editDays() }
        b.spSource.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) {
                b.urlBlock.visibility = if (sources.getOrNull(pos)?.second == Book.PKG_ONLINE) View.VISIBLE else View.GONE
            }
            override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
        }
        b.rating.onChange = { updateRatingLabel(it) }
        b.btnStartDate.setOnClickListener { pickDate(startDate) { startDate = it; updateDates() } }
        b.btnEndDate.setOnClickListener { pickEndDate() }
        b.btnSave.setOnClickListener { save() }
        b.btnOpenReader.setOnClickListener {
            if (status == Book.STATUS_FINISHED || status == Book.STATUS_ABANDONED) {
                AlertDialog.Builder(this).setMessage("Начать перечитывание?")
                    .setPositiveButton("Да") { _, _ -> save(read = true) }
                    .setNegativeButton("Отмена", null).show()
            } else save(read = true)
        }
        b.tvGenres.setOnClickListener { pickGenres() }
        updateGenres()
        for ((tile, st) in tiles) {
            tile.status = st
            tile.setOnClickListener { pickStatus(st) }
        }

        lifecycleScope.launch {
            val authors = db.bookDao().getAllAuthors()
            b.etAuthor.setAdapter(ArrayAdapter(this@BookActivity,
                android.R.layout.simple_dropdown_item_1line, authors))
        }

        val id = intent.getLongExtra(EXTRA_BOOK_ID, -1)
        if (id > 0) {
            actionsEnabled(false)
            loadBook(id)
        } else setupNew()
    }

    private fun setupNew() {
        b.tvHeader.text = "Новая книга"
        showStatus(Book.STATUS_READING)
        b.spSource.setSelection(sources.indexOfFirst { it.second == Book.PKG_PAPER }.coerceAtLeast(0))
        updateRatingLabel(0)
        updateDates()
        b.manualTimeBlock.visibility = View.VISIBLE
    }

    private fun showManual(minutes: Long) {
        b.manualTimeBlock.visibility = View.VISIBLE
        if (minutes > 0) {
            b.etManualHours.setText((minutes / 60).toString())
            b.etManualMinutes.setText((minutes % 60).toString())
        }
    }

    /** Часы и минуты из полей; пустые поля — ноль, минуты больше 59 тоже принимаются. */
    private fun manualFromFields(): Long {
        val h = b.etManualHours.text?.toString()?.trim()?.toLongOrNull() ?: 0L
        val m = b.etManualMinutes.text?.toString()?.trim()?.toLongOrNull() ?: 0L
        return (h * 60 + m).coerceAtLeast(0)
    }

    private fun loadBook(id: Long) {
        lifecycleScope.launch {
            val bk = db.bookDao().getBookById(id)
            if (bk == null) { finish(); return@launch }
            book = bk
            allocation = bk.allocation
            allocatedTotal = bk.manualMinutes
            b.mergeBooks.visibility = View.VISIBLE
            b.mergeBooks.setOnClickListener { book?.let { selectMerge(it) } }
            if (bk.appPackage == "custom") listSources(bk.appName to bk.appPackage)
            b.tvHeader.visibility = View.GONE
            b.etTitle.setText(bk.title)
            b.etAuthor.setText(bk.author, false)
            val idx = sources.indexOfFirst { it.second == bk.appPackage && (it.second != "custom" || it.first == bk.appName) }
                .takeIf { it >= 0 } ?: sources.indexOfFirst { it.first == bk.appName }
            if (idx >= 0) b.spSource.setSelection(idx)
            startDate = bk.startDate
            endDate = bk.endDate
            updateDates()
            showStatus(bk.status)
            b.rating.value = bk.rating ?: 0
            updateRatingLabel(bk.rating ?: 0)
            b.etNotes.setText(bk.notes)
            b.etUrl.setText(bk.url)
            genres = Book.splitGenres(bk.genres).toMutableList()
            updateGenres()

            showBookStats(bk)
            showReadings(bk)

            // Цитаты книги
            val nQuotes = db.quoteDao().countForBook(bk.id)
            b.btnQuotes.visibility = if (nQuotes > 0) View.VISIBLE else View.GONE
            b.btnQuotes.text = "цитаты: $nQuotes"
            b.btnQuotes.setOnClickListener { com.readingtracker.ui.quotes.QuotesActivity.open(this@BookActivity, bk.id) }
            b.btnAddQuote.visibility = View.VISIBLE
            b.btnAddQuote.setOnClickListener {
                com.readingtracker.ui.quotes.QuoteDialog.show(this@BookActivity, bk.id) {
                    lifecycleScope.launch {
                        val n = db.quoteDao().countForBook(bk.id)
                        b.btnQuotes.visibility = if (n > 0) View.VISIBLE else View.GONE
                        b.btnQuotes.text = "цитаты: $n"
                    }
                }
            }

            actionsEnabled(true)
            b.btnDelete.visibility = View.VISIBLE
            b.btnDelete.setOnClickListener { confirmDelete(bk) }
        }
    }

    private fun showStatus(st: String) {
        status = st
        for ((tile, s) in tiles) tile.checked = s == st
        updateDates()
    }

    /** Нажатие на плитку: рамка переходит, у сохранённой книги статус меняется сразу. */
    private fun actionsEnabled(enabled: Boolean) {
        b.btnSave.isEnabled = enabled
        b.btnOpenReader.isEnabled = enabled
        b.btnStartDate.isEnabled = enabled
        b.btnEndDate.isEnabled = enabled
        tiles.forEach { it.first.isEnabled = enabled }
    }

    private fun pickStatus(st: String) {
        if (st == status) return
        val end = if (Book.isOpen(st)) null else endDate ?: System.currentTimeMillis()
        setStatusKeepingEnd(st, end)
    }

    /**
     * Прочтения — только у книги, которую перечитывают после первой карточки:
     * «Первое: с 2 по 19 октября 2026, 7 ч 12 мин», … и «Всего за все прочтения».
     */
    private suspend fun showReadings(bk: Book) {
        val parts = com.readingtracker.data.Readings.parts(bk, db.readingDao().forBook(bk.id), db.sessionDao().getSessionsForBook(bk.id))
        if (parts.size < 2) { b.tvReadings.visibility = View.GONE; return }
        val text = buildString {
            for (p in parts) {
                val r = p.reading
                val shown = bk.copy(startDate = r.startDate, endDate = r.endDate, status = r.status)
                val state = when (r.status) {
                    Book.STATUS_REREADING, Book.STATUS_READING -> ", идёт"
                    Book.STATUS_PAUSED -> ", отложено"
                    Book.STATUS_ABANDONED -> ", брошено"
                    else -> ""
                }
                append(com.readingtracker.data.Readings.ordinal(r.number)).append(": ")
                    .append(com.readingtracker.export.Exporter.whenText(shown)).append(state)
                    .append(", ").append(formatMinutes(p.minutes)).append('\n')
            }
            append("Всего за все прочтения: ").append(formatMinutes(parts.sumOf { it.minutes }))
        }
        b.tvReadings.text = text
        b.tvReadings.visibility = View.VISIBLE
    }

    private suspend fun showBookStats(bk: Book) {
        val sessions = db.sessionDao().getSessionsForBook(bk.id)
        // Книга внесена руками (нет записанных подходов) или время уже добавлялось вручную
        showManual(bk.manualMinutes)
        val parts = com.readingtracker.data.Readings.expand(listOf(bk), sessions, db.readingDao().forBook(bk.id))
        val readingDays = com.readingtracker.stats.StatsCalc.compute(parts, sessions).dayMinutes.count { it.value > 0 }
        val text = buildString {
            appendLine("Время за чтением: ${formatMinutes(bk.totalMinutes)}" +
                if (bk.manualMinutes > 0 && sessions.isNotEmpty()) " (из них вручную ${formatMinutes(bk.manualMinutes)})" else "")
            appendLine("Дней на книгу: ${BookActions.daysOnBook(bk)}" +
                if (bk.endDate == null) " (и продолжается)" else "")
            appendLine("Дней с чтением: $readingDays")
            if (readingDays > 0) appendLine("В среднем за день чтения: ${formatMinutes(bk.totalMinutes / readingDays)}")
            if (bk.pagesTotal > 0) appendLine("Страницы: ${bk.pagesRead} из ${bk.pagesTotal}")
            appendLine("Сеансов чтения: ${sessions.size}")
            sessions.lastOrNull()?.let {
                appendLine("Последний раз: ${SimpleDateFormat("d MMMM, HH:mm", Locale("ru")).format(Date(it.startTime))}")
            }
        }.trim()
        b.tvBookStats.text = text
        b.tvBookStats.visibility = View.VISIBLE
    }

    private fun updateGenres() {
        b.tvGenres.text = if (genres.isEmpty()) "не указан  ▾" else genres.joinToString(", ") + "  ▾"
    }

    /** Жанры галочками: у книги их может быть несколько. */
    private fun pickGenres() {
        val all = Book.GENRES
        val checked = BooleanArray(all.size) { all[it] in genres }
        val grid = android.widget.GridLayout(this).apply { columnCount = 2 }
        all.forEachIndexed { i, name ->
            grid.addView(CheckBox(this).apply {
                text = name
                isChecked = checked[i]
                setOnCheckedChangeListener { _, on -> checked[i] = on }
            }, GridLayout.LayoutParams().apply { width = 0; columnSpec = GridLayout.spec(GridLayout.UNDEFINED,1f) })
        }
        AlertDialog.Builder(this)
            .setTitle("Жанр")
            .setView(ScrollView(this).apply { addView(grid) })
            .setPositiveButton("Готово") { _, _ ->
                // Жанры не из списка (если появятся) сохраняются
                val extra = genres.filter { it !in all }
                genres = (all.filterIndexed { i, _ -> checked[i] } + extra).toMutableList()
                updateGenres()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun updateRatingLabel(v: Int) {
        b.tvRating.text = if (v == 0) "Оценка: без оценки" else "Оценка: $v из 10"
    }

    private fun updateDates() {
        val end = endDate
        val word = if (status == Book.STATUS_ABANDONED) "Брошена" else "Дочитана"
        val first = fmt.format(Date(startDate))
        val last = end?.let { fmt.format(Date(it)) }
        val left = when {
            last == null -> first
            last == first -> ""
            first.substringAfter(' ') == last.substringAfter(' ') -> first.substringBefore(' ')
            first.substringAfterLast(' ') == last.substringAfterLast(' ') -> first.substringBeforeLast(' ')
            else -> first
        }
        b.btnStartDate.text = if (left.isEmpty()) "Начата в тот же день" else "Начата\n$left"
        b.btnEndDate.text = "$word\n${last ?: "—"}"
        b.btnStartDate.contentDescription = "Начата $first"
    }

    private fun pickDate(initial: Long, onPicked: (Long) -> Unit) {
        val cal = Calendar.getInstance().apply { timeInMillis = initial }
        DatePickerDialog(this, { _, y, m, d ->
            val c = Calendar.getInstance().apply {
                timeInMillis = initial
                set(Calendar.YEAR, y); set(Calendar.MONTH, m); set(Calendar.DAY_OF_MONTH, d)
            }
            onPicked(c.timeInMillis)
        }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show()
    }

    /** Дата «Дочитана»: книга, которая читалась или была отложена, сразу становится дочитанной. */
    private fun pickEndDate() {
        if (endDate == null) {
            pickDate(System.currentTimeMillis()) { setEnd(it) }
        } else {
            AlertDialog.Builder(this)
                .setItems(arrayOf("Изменить дату", "Убрать дату")) { _, which ->
                    if (which == 0) pickDate(endDate!!) { setEnd(it) }
                    else {
                        endDate = null
                        // Без даты книга снова читается
                        if (status == Book.STATUS_FINISHED) setStatusKeepingEnd(Book.STATUS_READING, null)
                        updateDates()
                    }
                }.show()
        }
    }

    private fun setEnd(date: Long) {
        endDate = date
        if (Book.isOpen(status)) setStatusKeepingEnd(Book.STATUS_FINISHED, date)
        updateDates()
    }

    /** Статус меняется сразу (как плиткой), выбранная дата окончания сохраняется. */
    private fun setStatusKeepingEnd(st: String, end: Long?) {
        endDate = end
        showStatus(st)
        val id = book?.id ?: return
        actionsEnabled(false)
        lifecycleScope.launch {
            val fixed = db.withTransaction {
                BookActions.setStatus(this@BookActivity, id, st)
                val fresh = db.bookDao().getBookById(id) ?: return@withTransaction null
                val result = fresh.copy(endDate = end)
                db.bookDao().updateBook(result)
                BookActions.syncLastReading(this@BookActivity, result)
                result
            } ?: return@launch finish()
            book = fixed
            showReadings(fixed)
            actionsEnabled(true)
        }
    }

    private fun save(read: Boolean = false, distinct: Boolean = false) {
        val title = b.etTitle.text.toString().trim()
        val author = b.etAuthor.text.toString().trim()
        if (title.isEmpty() && author.isEmpty()) {
            b.etTitle.error = "Заполни название или автора"
            return
        }
        val source = sources[b.spSource.selectedItemPosition.coerceAtLeast(0)]
        val manualInput = if (b.manualTimeBlock.visibility == View.VISIBLE) manualFromFields() else null
        val rating = b.rating.value.takeIf { it > 0 }
        val notes = b.etNotes.text.toString()

        val base = (book ?: Book(title = title, author = author,
            appPackage = source.second, appName = source.first)).copy(
            allocation = allocation.takeIf { allocatedTotal == manualInput }.orEmpty(),
            title = title,
            author = author,
            appPackage = source.second,
            appName = source.first,
            startDate = startDate,
            endDate = endDate,
            rating = rating,
            notes = notes,
            genres = Book.joinGenres(genres),
            url = if (source.second == Book.PKG_ONLINE) b.etUrl.text?.toString()?.trim() ?: "" else (book?.url ?: "")
        ).let { bk ->
            if (b.manualTimeBlock.visibility != View.VISIBLE) bk
            else {
                val manual = manualInput ?: bk.manualMinutes
                bk.copy(
                    manualMinutes = manual,
                    totalMinutes = (bk.totalMinutes - bk.manualMinutes + manual).coerceAtLeast(0)
                )
            }
        }
        var updated = BookActions.applyStatus(base, status)
        // Явно выбранная дата окончания сохраняется
        if (endDate != null && !Book.isReading(status)) updated = updated.copy(endDate = endDate)

        actionsEnabled(false)
        lifecycleScope.launch {
            var duplicate: Book? = null
            val saved = db.withTransaction {
                val current = book
                if (current == null) {
                    if (title.isNotBlank()) duplicate = BookActions.existing(db, title, author)
                    if (!distinct && duplicate == null && title.isNotBlank())
                        duplicate = db.bookDao().getAllBooksSync().firstOrNull { BookMerge.similar(updated,it) }
                    if (duplicate != null) return@withTransaction null
                    val id = db.bookDao().insertBook(updated)
                    if (status == Book.STATUS_REREADING) BookActions.markNewAsReread(this@BookActivity, id)
                    updated.copy(id = id)
                } else {
                    val fresh = db.bookDao().getBookById(current.id) ?: return@withTransaction null
                    val manual = manualInput ?: fresh.manualMinutes
                    val result = updated.copy(
                        manualMinutes = manual,
                        totalMinutes = (fresh.totalMinutes - fresh.manualMinutes + manual).coerceAtLeast(0),
                        pagesRead = fresh.pagesRead, pagesTotal = fresh.pagesTotal
                    )
                    db.bookDao().updateBook(result)
                    BookActions.syncLastReading(this@BookActivity, result)
                    result
                }
            }
            if (saved == null) {
                actionsEnabled(true)
                val match = duplicate ?: return@launch finish()
                val exact = BookActions.existing(db,title,author) != null
                AlertDialog.Builder(this@BookActivity)
                    .setMessage("Возможно, это ${Book.displayName(match)} (${match.appName}). Открыть её карточку? Данные новой формы не сохранятся.")
                    .apply { if (!exact) setNeutralButton("Другая книга") { _, _ -> save(read,true) } }
                    .setPositiveButton("Открыть") { _, _ -> open(this@BookActivity, match.id); finish() }
                    .setNegativeButton("Вернуться", null).show()
                return@launch
            }
            WidgetUpdater.update(this@BookActivity)
            if (read) readBook(saved)
            else Toast.makeText(this@BookActivity, "Сохранено", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private suspend fun readBook(saved: Book) {
        val pkg = saved.appPackage
        val manual = pkg in com.readingtracker.ui.home.HomeFragment.OFF_PHONE
        if (!manual && packageManager.getLaunchIntentForPackage(pkg) == null) {
            Toast.makeText(this, "Сохранено. Читалка не установлена", Toast.LENGTH_LONG).show()
            return
        }
        if (!Book.isOpen(saved.status)) BookActions.setStatus(this, saved.id, Book.STATUS_REREADING)
        else if (saved.status == Book.STATUS_PAUSED) BookActions.setStatus(this, saved.id, Book.STATUS_READING)
        when {
            pkg == Book.PKG_ONLINE && saved.url.isNotBlank() ->
                com.readingtracker.service.WebReading.open(this, saved.id, saved.url)
            manual -> {
                if (!ManualTimer.isRunningFor(saved.id)) ManualTimer.start(this, saved.id)
                Toast.makeText(this, ManualTimer.hint(), Toast.LENGTH_LONG).show()
            }
            else -> {
                com.readingtracker.Prefs.setPendingBook(this, pkg, saved.id)
                com.readingtracker.launcher.ReaderLauncher.open(this, pkg)
            }
        }
    }

    private fun confirmDelete(bk: Book) {
        AlertDialog.Builder(this)
            .setTitle("Удалить книгу?")
            .setMessage("${Book.displayName(bk)} и всё время чтения по ней будут удалены.")
            .setPositiveButton("Удалить") { _, _ ->
                lifecycleScope.launch {
                    BookActions.delete(this@BookActivity, bk.id)
                    finish()
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }
}

fun formatMinutes(minutes: Long): String {
    val h = minutes / 60
    val m = minutes % 60
    return when {
        h > 0 && m > 0 -> "$h ч $m мин"
        h > 0 -> "$h ч"
        else -> "$m мин"
    }
}
