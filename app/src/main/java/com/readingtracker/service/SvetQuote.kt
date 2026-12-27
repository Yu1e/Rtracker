package com.readingtracker.service

/** Границы считаются в том же тексте, который виден на экране, включая правки. */
internal class SvetQuote(initial: String) {
    var text = initial
        private set
    var start = 0
        private set
    var end = initial.length
        private set
    val selected get() = text.substring(start, end).trim()

    enum class Step(val left: Boolean, val extend: Boolean) {
        EARLIER_SENTENCE(true,true), EARLIER_WORD(true,true),
        DROP_FIRST_WORD(true,false), DROP_FIRST_SENTENCE(true,false),
        DROP_LAST_SENTENCE(false,false), DROP_LAST_WORD(false,false),
        LATER_WORD(false,true), LATER_SENTENCE(false,true), PAGE(false,true)
    }

    fun select(a: Int, b: Int) {
        start = minOf(a,b).coerceIn(0,text.length)
        end = maxOf(a,b).coerceIn(start,text.length)
    }

    /** Касание задаёт точку отсчёта, но не отменяет уже настроенные границы. */
    fun placeCursor(offset: Int) {
        if (start == end) select(offset,offset)
    }

    fun edit(fresh: String, at: Int, removed: Int, added: Int) {
        val delta = added - removed
        val a = when {
            start <= at -> start
            start >= at + removed -> start + delta
            else -> at
        }
        val b = when {
            end < at -> end
            end >= at + removed -> end + delta
            else -> at + added
        }
        text = fresh
        select(a,b)
    }

    fun needsPage(op: Step) = op == Step.PAGE ||
        (op.extend && if (op.left) start == 0 else end == text.length)

    private fun next(op: Step) = with(QuoteText) {
        when(op) {
            Step.EARLIER_SENTENCE -> startPlusSentence(text,start).let { if (it >= start) 0 else it }
            Step.EARLIER_WORD -> startPlusWord(text,start).let { if (it == start && start > 0) 0 else it }
            Step.DROP_FIRST_WORD -> startMinusWord(text,start,end)
            Step.DROP_FIRST_SENTENCE -> startMinusSentence(text,start,end)
            Step.DROP_LAST_SENTENCE -> endMinusSentence(text,start,end)
            Step.DROP_LAST_WORD -> endMinusWord(text,start,end)
            Step.LATER_WORD -> endPlusWord(text,end)
            Step.LATER_SENTENCE -> endPlusSentence(text,end)
            Step.PAGE -> text.length
        }
    }

    fun available(op: Step): Boolean {
        if (text.isBlank()) return false
        if (needsPage(op)) return true
        val target = next(op)
        return if (op.left) target != start && target < end else target != end && target > start
    }

    fun move(op: Step) {
        if (!available(op)) return
        val n = next(op)
        if (op.left) start = n else end = n
    }

    /** Не превращаем физический разрыв внутри предложения в конец абзаца. */
    fun extend(op: Step, fresh: String): Boolean {
        if (fresh.isBlank() || !needsPage(op)) return false
        val left = if (op.left) fresh else text
        val right = if (op.left) text else fresh
        val empty = start == end
        val merged = QuoteText.merge(left,right,true)
        val combined = if (merged.pageStart == left.length + 2 &&
            left.trimEnd('»','”','"',')',']').lastOrNull() !in listOf('.','!','?','…') &&
            !right.startsWith("—")) {
            val glue = if (left.endsWith('-') || right.first() in ".,;:!?»") "" else " "
            left + glue + right
        } else merged.text
        val shift = combined.length - text.length
        if (shift <= 0) return false
        if (op.left) { start += shift; end += shift }
        text = combined
        if (empty && op == Step.PAGE) placeCursor(text.length) else move(op)
        return true
    }
}
