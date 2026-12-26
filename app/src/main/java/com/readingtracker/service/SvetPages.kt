package com.readingtracker.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo as Node
import android.view.accessibility.AccessibilityWindowInfo as Window
import com.readingtracker.Prefs
import com.readingtracker.diag.ScoutLog
import kotlinx.coroutines.delay

internal data class SvetPage(val window: Int, val title: String, val number: Int, val total: Int, val body: String)

/** Один экземпляр на открытое окно. Не хранит библиотеку или историю чтения. */
internal class SvetPages(private val first: SvetPage, private val read: () -> SvetPage?,
                         private val turn: suspend (SvetPage, Boolean, View) -> Boolean) {
    private val seen = mutableMapOf(first.number to first.body)
    private var low = first.number
    private var high = first.number
    private var pending: Int? = null

    fun canMove(left: Boolean) = if (left) low > 1 else high < first.total
    private fun sameBook(p: SvetPage) = p.window == first.window && p.total == first.total && p.title == first.title

    // Номер и содержимое WebView меняются не одновременно. Ждём двух одинаковых чтений.
    private suspend fun awaitPage(number: Int, previous: String): SvetPage? {
        var last: SvetPage? = null
        repeat(10) {
            delay(180)
            val now = read()
            if (now != null && !sameBook(now)) return null
            if (now != null && now.number == number && now.body != previous && now == last) return now
            last = now
        }
        return null
    }

    suspend fun fetch(left: Boolean, holder: View): String? {
        if (!canMove(left)) return null
        val target = if (left) low - 1 else high + 1
        var here = read() ?: return null
        if (!sameBook(here)) return null
        if (here.number == target && pending == target) {
            here = awaitPage(target,seen.getValue(if (left) low else high)) ?: return null
        } else {
            // После расширения начала читалка может быть на предыдущей странице.
            // Проходим только уже известные страницы, не добавляя их повторно.
            if (seen[here.number] != here.body) return null
            while (here.number != target) {
                val next = here.number + if (left) -1 else 1
                if (!holder.isAttachedToWindow || !turn(here,left,holder)) return null
                pending = next
                here = awaitPage(next,here.body) ?: return null
                if (next != target && seen[next] != here.body) return null
            }
        }
        seen[target] = here.body
        pending = null
        if (left) low = target else high = target
        return here.body
    }
}

/** Доступ только к окну книги «Света» на основном экране. */
internal class SvetReader(private val service: AccessibilityService, private val pkg: String) {
    private data class Frame(val page: SvetPage, val web: Node)
    private fun frame(): Frame? {
        if (!Prefs.quotes(service) || QuoteCatcher.names[pkg] != "Свет") return null
        // Системная панель выделения нередко открывается отдельным окном того же приложения.
        for (window in service.windows) {
            if (window.type != Window.TYPE_APPLICATION) continue
            val root = window.root ?: return null
            if (root.packageName?.toString() != pkg) return null
            var current = 0
            var total = 0
            var book: Node? = null
            var visited = 0
            fun find(node: Node, depth: Int) {
                if (depth > 32 || ++visited > 500) return
                if (node.className?.toString() == "android.webkit.WebView") {
                    if (node.isVisibleToUser && book == null) book = node
                    return
                }
                when (node.viewIdResourceName) {
                    "$pkg:id/current_page_text" -> current = node.text?.toString()?.trim()?.toIntOrNull() ?: 0
                    "$pkg:id/total_pages_text" -> total = node.text?.toString()?.trim()?.toIntOrNull() ?: 0
                }
                for (i in 0 until node.childCount) find(node.getChild(i) ?: continue,depth+1)
            }
            find(root,0)
            val web = book ?: continue
            val title = web.text?.toString()?.trim().orEmpty()
            val paras = QuoteCatcher.visibleText(service,pkg,listOf(web))
            val text = QuoteText.cleanPage(QuoteText.withoutHeader(paras,title),false)
            if (text.isBlank()) return null
            return Frame(SvetPage(window.id,title,current,total,text),web)
        }
        return null
    }

    fun read() = runCatching { frame()?.page }.getOrNull()
    fun session(page: SvetPage) = if (page.number in 1..page.total) SvetPages(page,::read,::turn) else null

    // WebView может принять команду прокрутки, но не перевернуть страницу.
    // При повторном нажатии с той же позиции пробуем жест.
    private var lastAction: Pair<SvetPage,Boolean>? = null

    private suspend fun turn(old: SvetPage, left: Boolean, holder: View): Boolean {
        val current = frame()?.takeIf { it.page == old } ?: return false
        var node: Node? = current.web
        val actions = mutableListOf<Int>()
        if (Build.VERSION.SDK_INT >= 29) actions += if (left) Node.AccessibilityAction.ACTION_PAGE_LEFT.id
            else Node.AccessibilityAction.ACTION_PAGE_RIGHT.id
        actions += if (left) Node.AccessibilityAction.ACTION_SCROLL_LEFT.id else Node.AccessibilityAction.ACTION_SCROLL_RIGHT.id
        actions += if (left) Node.ACTION_SCROLL_BACKWARD else Node.ACTION_SCROLL_FORWARD
        // Предпочитаем команды страниц на контейнере книги обычной прокрутке.
        val chain = mutableListOf<Node>()
        while (node != null && chain.size < 10) {
            chain += node
            node = node.parent
        }
        if (lastAction != (old to left)) for (id in actions) for (item in chain) {
            if (item.actionList.any { it.id == id } && item.performAction(id)) {
                lastAction = old to left
                log("команда страницы $id")
                return true
            }
        }
        lastAction = null
        if (holder.context !== service || !holder.isAttachedToWindow) return false
        val wm = service.getSystemService(WindowManager::class.java)
        val params = holder.layoutParams as? WindowManager.LayoutParams ?: return false
        if (params.type != WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY) return false
        val flags = params.flags
        try {
            // Один жест сквозь своё окно. Окно остаётся видимым, поля не пересоздаются.
            params.flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            wm.updateViewLayout(holder,params)
            delay(65)
            if (!holder.isAttachedToWindow) return false
            val web = frame()?.takeIf { it.page == old }?.web ?: return false
            val area = Rect().also { web.getBoundsInScreen(it) }
            val dm = service.resources.displayMetrics
            if (!area.intersect(0,0,dm.widthPixels,dm.heightPixels) ||
                area.width() < dm.widthPixels * .5f || area.height() < dm.heightPixels * .3f) return false
            val y = area.exactCenterY()
            val dx = area.width() * (if (left) -.27f else .27f)
            // Не посылаем жест в клавиатуру, панель выделения или системный диалог.
            val pathArea = Rect((area.exactCenterX()-kotlin.math.abs(dx)).toInt(),y.toInt(),
                (area.exactCenterX()+kotlin.math.abs(dx)).toInt(),y.toInt()+1)
            val windows = service.windows
            if (windows.none { it.id == old.window }) return false
            for (w in windows.takeWhile { it.id != old.window }) {
                if (w.type == Window.TYPE_ACCESSIBILITY_OVERLAY && w.root?.packageName?.toString() == service.packageName) continue
                if (Rect.intersects(pathArea,Rect().also { w.getBoundsInScreen(it) })) return false
            }
            val path = Path().apply { moveTo(area.exactCenterX()+dx,y); lineTo(area.exactCenterX()-dx,y) }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path,0,180)).build()
            if (!service.dispatchGesture(gesture,null,null)) return false
            log(if (left) "жест назад" else "жест вперёд")
            delay(235)
            return true
        } finally {
            params.flags = flags
            if (holder.isAttachedToWindow) wm.updateViewLayout(holder,params)
        }
    }

    fun log(message: String) { runCatching { ScoutLog.append(service,"[цитата] Свет: $message") } }
}
