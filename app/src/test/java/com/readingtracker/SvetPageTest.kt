package com.readingtracker

import com.readingtracker.service.SvetPage
import com.readingtracker.service.SvetPager
import com.readingtracker.service.SvetQuote
import com.readingtracker.service.SvetQuote.Step.*
import com.readingtracker.service.SvetSelection
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SvetPageTest {
    private val first = SvetPage(8,"Книга",185,289,"Начало. Нужные слова.")
    private val second = first.copy(number=186,body="Ещё фраза.")
    private val third = first.copy(number=187,body="Конец.")

    @Test fun reverseSelectionInRepeatedText() {
        val raw = "Утро. Вечер.  Утро."
        val mark = SvetSelection.from(raw,raw.length,raw.lastIndexOf("Утро"))!!
        val page = "До. Утро. Вечер. Утро. После."
        assertEquals(page.lastIndexOf("Утро") until page.indexOf(" После"),mark.locate(page))
        assertNull(SvetSelection.from("Утро",0,4)!!.locate(page))
        assertNull(SvetSelection.from(raw,2,2))
        assertNull(SvetSelection.from(raw,99,1))
        assertNull(SvetSelection.from(raw,-1,1))
    }

    @Test fun emptyRangeStaysEmptyWhenBrowsing() {
        val q = SvetQuote(first.body)
        q.select(0,0)
        assertTrue(q.extend(PAGE,second.body))
        assertEquals("",q.selected)
        q.placeCursor(q.text.indexOf("Нужные"))
        q.move(LATER_WORD)
        assertEquals("Нужные",q.selected)
        q.placeCursor(0)
        q.move(LATER_WORD)
        assertEquals("Нужные слова.",q.selected)
    }

    @Test fun waitForCounterAndTextThenRepeat() = runBlocking {
        var current = first
        val frames = mutableListOf<SvetPage?>()
        val pager = SvetPager(first,{current},{ if (frames.isNotEmpty()) current = frames.removeAt(0) ?: first },{})
        val q = SvetQuote(first.body)
        q.select(q.text.length,8)
        val turns = mutableListOf<Int>()
        val turn: suspend (SvetPage,Boolean) -> Boolean = { old,back ->
            assertFalse(back)
            val target = if (old == first) second else third
            turns += target.number
            frames.addAll(listOf(old.copy(number=target.number),old.copy(number=target.number),target,target))
            true
        }
        repeat(2) { assertTrue(pager.append(false,turn) { q.extend(PAGE,it) }) }
        assertEquals(listOf(186,187),turns)
        assertEquals("Нужные слова.\n\nЕщё фраза.\n\nКонец.",q.selected)
    }

    @Test fun lateResultAndFailedMergeDoNotSkipAPage() = runBlocking {
        var current = first
        var turns = 0
        val pager = SvetPager(first,{current},{},{})
        val turn: suspend (SvetPage,Boolean) -> Boolean = { _,_ -> turns++; true }
        assertFalse(pager.append(false,turn) { fail(); false })
        current = second
        assertFalse(pager.append(false,turn) { false })
        assertTrue(pager.append(false,turn) { it == second.body })
        assertEquals(1,turns)
    }

    @Test fun wrongBookWindowCounterOrTextCannotBeAppended() = runBlocking {
        for (bad in listOf(second.copy(window=9),second.copy(title="Другая"),second.copy(total=290),
                third,second.copy(body=first.body))) {
            var current = first
            val pager = SvetPager(first,{current},{},{})
            assertFalse(pager.append(false,{ _,_ -> current=bad; true }) { fail(); false })
        }
    }

    @Test fun goBackForBeginningThenCrossKnownPageOnce() = runBlocking {
        val prev = first.copy(number=184,body="До. Первая часть")
        var current = first
        val turns = mutableListOf<Int>()
        val pager = SvetPager(first,{current},{},{})
        val q = SvetQuote(first.body)
        val turn: suspend (SvetPage,Boolean) -> Boolean = { old,back ->
            current = if (back) prev else if (old == prev) first else second
            turns += current.number
            true
        }
        assertTrue(pager.append(true,turn) { q.extend(EARLIER_SENTENCE,it) })
        assertTrue(pager.append(false,turn) { q.extend(PAGE,it) })
        assertEquals(listOf(184,185,186),turns)
        assertEquals("Первая часть Начало. Нужные слова.\n\nЕщё фраза.",q.selected)
    }
}
