package com.readingtracker.service

/** Снимок события, сам узел Android после возврата из onAccessibilityEvent не храним. */
internal data class SvetSelection private constructor(val source: String, val start: Int, val end: Int) {
    val fragment get() = source.substring(start,end)

    fun locate(page: String): IntRange? {
        // Если слово повторяется, сначала привязываем к странице весь абзац.
        val paragraph = QuoteText.cleanPage(listOf(source),false)
        val at = page.indexOf(paragraph)
        if (at >= 0 && at == page.lastIndexOf(paragraph)) {
            val prefix = QuoteText.cleanPage(listOf(source.take(end)),false)
            val piece = QuoteText.cleanPage(listOf(fragment),false)
            if (piece.isNotEmpty() && prefix.endsWith(piece))
                return (at + prefix.length - piece.length) until (at + prefix.length)
        }
        // Нельзя наугад подставлять первое вхождение вместо последнего.
        val range = QuoteText.locate(page,fragment) ?: return null
        return range.takeIf { QuoteText.locate(page.substring(range.first+1),fragment) == null }
    }

    companion object {
        fun from(text: String?, a: Int, b: Int): SvetSelection? {
            if (text == null || a !in 0..text.length || b !in 0..text.length || a == b) return null
            return SvetSelection(text,minOf(a,b),maxOf(a,b)).takeIf { it.fragment.isNotBlank() }
        }
    }
}
