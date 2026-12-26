package com.readingtracker

import com.readingtracker.service.SvetQuote
import com.readingtracker.service.SvetQuote.Step.*
import org.junit.Assert.*
import org.junit.Test

class SvetQuoteTest {
    @Test fun wholePageAndParagraphs() {
        val page = "конец фразы.\n\nВторая фраза.\n\nПоследняя."
        val q = SvetQuote(page)
        assertEquals(page,q.selected)
        q.move(DROP_FIRST_SENTENCE)
        assertEquals("Вторая фраза.\n\nПоследняя.",q.selected)
        q.move(DROP_LAST_SENTENCE)
        assertEquals("Вторая фраза.",q.selected)
        q.move(EARLIER_SENTENCE)
        q.move(LATER_SENTENCE)
        assertEquals(page,q.selected)
    }

    @Test fun extendBothSides() {
        val q = SvetQuote("ветер. А потом")
        assertTrue(q.extend(EARLIER_SENTENCE,"Вечер. Поднялся сильный"))
        assertEquals("Поднялся сильный ветер. А потом",q.selected)
        assertTrue(q.extend(LATER_SENTENCE,"пошёл дождь. Стемнело."))
        assertEquals("Поднялся сильный ветер. А потом пошёл дождь.",q.selected)
        q.move(EARLIER_WORD)
        q.move(LATER_WORD)
        assertEquals(q.text,q.selected)
    }

    @Test fun repeatedPagesPreserveBeginning() {
        val q = SvetQuote("Лишнее. Первая строка.")
        q.move(DROP_FIRST_SENTENCE)
        assertTrue(q.extend(PAGE,"Вторая строка.\n\nСтык."))
        assertTrue(q.extend(PAGE,"Стык.\n\nТретья строка. Хвост."))
        q.move(DROP_LAST_SENTENCE)
        assertEquals("Первая строка.\n\nВторая строка.\n\nСтык.\n\nТретья строка.",q.selected)
        assertFalse(q.extend(PAGE,""))
        assertFalse(q.extend(PAGE,"Третья строка. Хвост."))
        assertEquals("Первая строка.",q.selected.substringBefore("\n"))
    }

    @Test fun manualRangeAndCorrections() {
        val q = SvetQuote("До. Один два три. После.")
        q.select(q.text.indexOf(" После"),4)
        q.move(DROP_FIRST_WORD)
        q.move(DROP_LAST_WORD)
        assertEquals("два",q.selected)
        assertFalse(q.available(DROP_FIRST_WORD))
        assertFalse(q.available(DROP_LAST_WORD))
        q.edit(q.text.replace("два","четыре"),q.start,3,6)
        assertEquals("четыре",q.selected)
        q.move(EARLIER_WORD)
        q.move(LATER_WORD)
        assertEquals("Один четыре три.",q.selected)
    }

    @Test fun previousSentenceBeforeOpeningQuote() {
        val q = SvetQuote("«Холодно», — сказал он. Стемнело.")
        assertTrue(q.extend(EARLIER_SENTENCE,"Лишнее. Пошёл снег."))
        assertEquals("Пошёл снег.\n\n«Холодно», — сказал он. Стемнело.",q.selected)
        q.move(DROP_FIRST_SENTENCE)
        assertEquals("«Холодно», — сказал он. Стемнело.",q.selected)
    }

    @Test fun previousWordOnly() {
        val q = SvetQuote("строка. Дальше.")
        assertTrue(q.extend(EARLIER_WORD,"Пролог. Первая"))
        assertEquals("Первая строка. Дальше.",q.selected)
        q.move(DROP_FIRST_WORD)
        assertEquals("строка. Дальше.",q.selected)
        assertFalse(q.needsPage(EARLIER_WORD))
    }
}
