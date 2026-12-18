package com.readingtracker.ui.quotes

import androidx.core.widget.doAfterTextChanged
import android.widget.EditText
import android.widget.Toast
import com.readingtracker.data.*
import androidx.room.withTransaction

object QuoteTools {
    fun mark(field: EditText) {
        val a = minOf(field.selectionStart, field.selectionEnd)
        val b = maxOf(field.selectionStart, field.selectionEnd)
        if (a < 0 || a == b) {
            Toast.makeText(field.context, "Сначала выдели фрагмент", Toast.LENGTH_SHORT).show()
            return
        }
        field.text.insert(b,"==")
        field.text.insert(a,"==")
        field.setSelection(b + 4)
    }

    fun marker(field: EditText) = android.widget.Button(field.context).apply {
        text = "Маркировать"
        isAllCaps = false
        setOnClickListener { mark(field) }
    }

    fun adapt(dialog: androidx.appcompat.app.AlertDialog, field: EditText) {
        val w = dialog.window ?: return
        val cfg = field.resources.configuration
        w.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        fun expand() {
            if (cfg.fontScale >= 1.2f || cfg.screenHeightDp < 560 || field.lineCount > 7)
                w.setLayout(-1, -1)
        }
        field.post { expand() }
        field.setOnFocusChangeListener { _, has -> if (has) expand() }
        field.doAfterTextChanged { field.post { expand() } }
    }

    suspend fun store(db: AppDatabase, q: Quote, previous: Quote?): Boolean = db.withTransaction {
        if (db.bookDao().getBookById(q.bookId) == null) return@withTransaction false
        val same = previous != null && previous.bookId == q.bookId &&
            db.quoteDao().forBook(q.bookId).any { it == previous }
        if (same && previous != null) {
            db.quoteDao().update(previous.copy(text = q.text, tags = q.tags, draft = q.draft || previous.draft))
        } else db.quoteDao().insert(q.copy(id = 0))
        true
    }
}
