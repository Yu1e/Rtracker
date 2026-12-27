package com.readingtracker.service

internal data class SvetPage(val window: Int, val title: String, val number: Int, val total: Int, val body: String)

/** У окна цитаты свой диапазон уже добавленных страниц. Номер и текст меняются не одновременно. */
internal class SvetPager(private val first: SvetPage, private val read: () -> SvetPage?,
                         private val pause: suspend () -> Unit, private val log: (String) -> Unit) {
    private val seen = mutableMapOf(first.number to first.body)
    private var low = first.number
    private var high = first.number
    private var pending: Int? = null

    fun canMove(left: Boolean) = if (left) low > 1 else high < first.total
    private fun sameBook(p: SvetPage) = p.window == first.window && p.total == first.total && p.title == first.title

    private suspend fun awaitPage(number: Int, previous: String): SvetPage? {
        var last: SvetPage? = null
        repeat(14) {
            pause()
            val now = read()
            if (now != null && !sameBook(now)) return null
            if (now != null && now.number == number && now.body != previous && now == last) return now
            last = now
        }
        log("ожидалась $number, получена ${last?.number}, текст изменился — ${last?.body != null && last?.body != previous}")
        return null
    }

    suspend fun append(left: Boolean, turn: suspend (SvetPage, Boolean) -> Boolean,
                       accept: (String) -> Boolean): Boolean {
        if (!canMove(left)) return false
        val target = if (left) low - 1 else high + 1
        var here = read()
        repeat(4) {
            if (here == null) { pause(); here = read() }
        }
        var page = here ?: run { log("окно книги не найдено"); return false }
        if (!sameBook(page)) { log("изменилась книга или окно"); return false }
        // Запоздалый результат предыдущего нажатия. Не посылаем следующий жест.
        if (page.number == target && pending == target) {
            page = awaitPage(target,seen.getValue(if (left) low else high)) ?: return false
        } else {
            if (seen[page.number] != page.body) {
                log("страница ${page.number} не совпала с текстом в окне")
                return false
            }
            while (page.number != target) {
                val next = page.number + if (left) -1 else 1
                if (!turn(page,left)) { log("жест со страницы ${page.number} не отправлен"); return false }
                pending = next
                page = awaitPage(next,page.body) ?: return false
                if (next != target && seen[next] != page.body) return false
            }
        }
        // При пустой склейке граница не сдвигается, иначе повтор пропустил бы страницу.
        if (!accept(page.body)) return false
        seen[target] = page.body
        pending = null
        if (left) low = target else high = target
        log("добавлена страница $target, ${page.body.length} знаков")
        return true
    }
}
