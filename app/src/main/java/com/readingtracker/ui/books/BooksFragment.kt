package com.readingtracker.ui.books

import android.os.Bundle
import android.view.*
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.recyclerview.widget.LinearLayoutManager
import android.widget.Toast
import com.readingtracker.data.Book
import com.readingtracker.databinding.FragmentBooksBinding
import com.readingtracker.service.ManualTimer
import com.readingtracker.ui.book.BookActivity

class BooksFragment : Fragment() {

    private var _b: FragmentBooksBinding? = null
    private val b get() = _b!!
    private val vm: BooksViewModel by viewModels()

    override fun onCreateView(i: LayoutInflater, c: ViewGroup?, s: Bundle?): View {
        _b = FragmentBooksBinding.inflate(i, c, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        b.btnQuotes.setOnClickListener { com.readingtracker.ui.quotes.QuotesActivity.open(requireContext()) }
        val adapter = BooksAdapter(
            onOpen = { book -> BookActivity.open(requireContext(), book.id) },
            onStatusChange = { book, status -> vm.setStatus(book, status) },
            onTimer = { book -> toggleTimer(book) }
        )
        b.recyclerView.layoutManager = LinearLayoutManager(requireContext())
        b.recyclerView.adapter = adapter

        val states = listOf("", Book.STATUS_READING, Book.STATUS_REREADING, Book.STATUS_FINISHED,
            Book.STATUS_PAUSED, Book.STATUS_ABANDONED)
        val compact = object : androidx.recyclerview.widget.RecyclerView.Adapter<SimpleRow>() {
            var rows = emptyList<Book>()
            override fun getItemCount() = rows.size
            override fun onCreateViewHolder(parent: ViewGroup, type: Int) = SimpleRow(android.widget.TextView(parent.context).apply {
                val d = resources.displayMetrics.density
                setPadding((16*d).toInt(),(6*d).toInt(),(16*d).toInt(),(6*d).toInt())
                textSize = 15f
                isFocusable = true
            })
            override fun onBindViewHolder(h: SimpleRow, i: Int) {
                val book = rows[i]
                h.text.text = Book.displayName(book)
                h.text.setOnClickListener { BookActivity.open(it.context, book.id) }
            }
        }
        fun refresh() {
            if (_b == null) return
            val state = states.getOrNull(b.statusFilter.selectedItemPosition).orEmpty()
            val list = vm.allBooks.value.orEmpty().filter { state.isEmpty() || it.status == state }
            b.compact.visibility = if (state == Book.STATUS_FINISHED) View.VISIBLE else View.GONE
            if (state == Book.STATUS_FINISHED && b.compact.isChecked) {
                compact.rows = list
                if (b.recyclerView.adapter !== compact) b.recyclerView.adapter = compact
                compact.notifyDataSetChanged()
            } else {
                if (b.recyclerView.adapter !== adapter) b.recyclerView.adapter = adapter
                adapter.submitList(list)
            }
            b.tvEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
            b.tvEmpty.text = if (state.isEmpty()) "Книг пока нет. Добавь книгу кнопкой +." else "Нет книг с таким статусом"
        }
        b.statusFilter.adapter = android.widget.ArrayAdapter(requireContext(),android.R.layout.simple_spinner_dropdown_item,
            states.map { if(it.isEmpty()) "Все статусы" else Book.statusLabel(it) })
        b.statusFilter.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) = refresh()
            override fun onNothingSelected(p: android.widget.AdapterView<*>?) = Unit
        }
        b.compact.setOnCheckedChangeListener { _, _ -> refresh() }
        vm.allBooks.observe(viewLifecycleOwner) { refresh() }
        com.readingtracker.data.AppDatabase.getInstance(requireContext()).quoteDao().observeBookIds()
            .observe(viewLifecycleOwner) { adapter.quoted = it.toSet(); adapter.notifyDataSetChanged() }

        b.fabAdd.setOnClickListener { BookActivity.create(requireContext()) }
        ManualTimer.addListener(timerChanged)
    }

    private class SimpleRow(val text: android.widget.TextView) : androidx.recyclerview.widget.RecyclerView.ViewHolder(text)

    private val timerChanged: () -> Unit = { _b?.recyclerView?.adapter?.notifyDataSetChanged() }

    /** Ручной таймер для любой книги: если трекер не поймал чтение или читается в другой читалке. */
    private fun toggleTimer(book: Book) {
        val ctx = requireContext()
        if (ManualTimer.isRunningFor(book.id)) {
            ManualTimer.stop(ctx)
            return
        }
        // Дочитанная или брошенная книга: таймер — значит перечитывание, сначала спросить
        if (book.status == Book.STATUS_FINISHED || book.status == Book.STATUS_ABANDONED) {
            val name = book.title.ifBlank { book.author }.ifBlank { "Без названия" }
            androidx.appcompat.app.AlertDialog.Builder(ctx)
                .setMessage("«$name» уже есть в трекере, статус «${com.readingtracker.export.Exporter.statusWord(book.status)}». Хочешь перечитать?")
                .setPositiveButton("Да, перечитаю") { _, _ ->
                    vm.setStatus(book, Book.STATUS_REREADING)
                    ManualTimer.start(ctx, book.id)
                    Toast.makeText(ctx, ManualTimer.hint(), Toast.LENGTH_LONG).show()
                }
                .setNegativeButton("Трекер на паузу", null)
                .show()
            return
        }
        if (!Book.isReading(book.status)) vm.setStatus(book, Book.STATUS_READING)
        ManualTimer.start(ctx, book.id)
        Toast.makeText(ctx, ManualTimer.hint(), Toast.LENGTH_LONG).show()
    }

    override fun onDestroyView() {
        ManualTimer.removeListener(timerChanged)
        super.onDestroyView()
        _b = null
    }
}
