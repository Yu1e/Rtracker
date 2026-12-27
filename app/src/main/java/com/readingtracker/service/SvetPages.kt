package com.readingtracker.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo as Node
import android.view.accessibility.AccessibilityWindowInfo as Window
import com.readingtracker.Prefs
import com.readingtracker.diag.ScoutLog
import kotlinx.coroutines.delay

internal class SvetPages(private val pager: SvetPager,
                         private val turn: suspend (SvetPage, Boolean, View) -> Boolean) {
    fun canMove(left: Boolean) = pager.canMove(left)
    suspend fun append(left: Boolean, holder: View, accept: (String) -> Boolean) =
        pager.append(left, { page, back -> holder.isAttachedToWindow && turn(page,back,holder) },
            { holder.isAttachedToWindow && accept(it) })
}

internal data class SvetCapture(val page: SvetPage, val range: IntRange?)

/** Доступ только к окну книги «Света» на основном экране. */
internal class SvetReader(private val service: AccessibilityService, private val pkg: String) {
    private var initialPage: SvetPage? = null
    private data class Frame(val capture: SvetCapture, val area: Rect, val selected: Node?)

    private fun frame(hint: SvetSelection? = null): Frame? {
        if (!Prefs.quotes(service) || QuoteCatcher.names[pkg] != "Свет") return null
        // Панель выделения бывает отдельным окном без корня. Чужое активное приложение
        // не перекрываем и не листаем, даже если ниже ещё видна книга.
        for (window in service.windows) {
            if (window.type != Window.TYPE_APPLICATION) continue
            val root = window.root ?: continue
            if (root.packageName?.toString() != pkg) {
                if (window.isActive || window.isFocused) return null
                continue
            }
            inspect(root,window.id,hint)?.let { return it }
        }
        val root = service.rootInActiveWindow ?: return null
        return if (root.packageName?.toString() == pkg) inspect(root,root.windowId,hint) else null
    }

    private fun inspect(root: Node, window: Int, hint: SvetSelection?): Frame? {
        val dm = service.resources.displayMetrics
        var current = 0
        var total = 0
        var title = ""
        val webs = mutableListOf<Pair<Node,Rect>>()
        var visited = 0
        fun find(node: Node, depth: Int) {
            if (depth > 32 || ++visited > 500) return
            if (node.className?.toString() == "android.webkit.WebView") {
                val area = Rect().also { node.getBoundsInScreen(it) }
                if (area.intersect(0,0,dm.widthPixels,dm.heightPixels) && area.width() >= dm.widthPixels * .5f)
                    webs += node to area
                return
            }
            when (node.viewIdResourceName?.substringAfter(":id/")) {
                "current_page_text" -> current = node.text?.toString()?.trim()?.toIntOrNull() ?: current
                "total_pages_text" -> total = node.text?.toString()?.trim()?.toIntOrNull() ?: total
                "navigation_textView" -> title = node.text?.toString()?.trim().orEmpty()
            }
            for (i in 0 until node.childCount) find(node.getChild(i) ?: continue,depth+1)
        }
        find(root,0)
        // Readium держит в дереве несколько глав, в том числе пустые соседние WebView.
        val frames = webs.mapNotNull { (web, area) ->
            val header = web.text?.toString()?.trim().orEmpty()
            val marks = mutableListOf<Pair<Node,SvetSelection>>()
            val paras = QuoteCatcher.visibleText(service,pkg,listOf(web),area) { node, mark -> marks += node to mark }
            val body = QuoteText.cleanPage(QuoteText.withoutHeader(paras,header),false)
            if (body.isBlank()) return@mapNotNull null
            val mark = marks.singleOrNull()
            val range = hint?.locate(body) ?: mark?.second?.locate(body)
            val page = SvetPage(window,header.ifBlank { title },current,total,body)
            Frame(SvetCapture(page,range),area,mark?.first)
        }
        return frames.maxWithOrNull(compareBy<Frame> { it.capture.page == initialPage }
            .thenBy { it.capture.range != null }
            .thenBy { it.selected != null }.thenBy { it.area.width() * it.area.height() })
    }

    fun capture(hint: SvetSelection? = null) = runCatching { frame(hint)?.capture }
        .onFailure { log("чтение страницы: ${it.javaClass.simpleName}") }.getOrNull()
    fun read() = capture()?.page
    fun session(page: SvetPage): SvetPages? {
        if (page.number !in 1..page.total) return null
        // Когда меню исчезнет, не переключаемся на соседний WebView под тем же номером.
        initialPage = page
        return SvetPages(SvetPager(page,::read,{ delay(160) },::log),::turn)
    }

    private suspend fun turn(old: SvetPage, left: Boolean, holder: View): Boolean {
        val current = frame()?.takeIf { it.capture.page == old } ?: return false
        if (holder.context !== service || !holder.isAttachedToWindow) return false
        val wm = service.getSystemService(WindowManager::class.java)
        val params = holder.layoutParams as? WindowManager.LayoutParams ?: return false
        if (params.type != WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY) return false
        current.selected?.let { node ->
            if (node.actionList.any { it.id == Node.ACTION_SET_SELECTION }) {
                val end = node.textSelectionEnd
                node.performAction(Node.ACTION_SET_SELECTION,android.os.Bundle().apply {
                    putInt(Node.ACTION_ARGUMENT_SELECTION_START_INT,end)
                    putInt(Node.ACTION_ARGUMENT_SELECTION_END_INT,end)
                })
            }
        }
        val ownWindow = holder.createAccessibilityNodeInfo().windowId
        val flags = params.flags
        try {
            // Один горизонтальный жест. Scroll Forward у родителя WebView может сменить
            // целую главу или подтвердить прокрутку, не перевернув страницу.
            params.flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            wm.updateViewLayout(holder,params)
            delay(120)
            if (!holder.isAttachedToWindow) return false
            val area = frame()?.takeIf { it.capture.page == old }?.area ?: return false
            if (area.height() < service.resources.displayMetrics.heightPixels * .3f) return false
            val dx = area.width() * (if (left) -.27f else .27f)
            val windows = service.windows
            if (windows.none { it.id == old.window && it.type == Window.TYPE_APPLICATION }) return false
            val obstacles = windows.takeWhile { it.id != old.window }.filterNot {
                it.type == Window.TYPE_ACCESSIBILITY_OVERLAY && (it.id == ownWindow ||
                    it.root?.packageName?.toString() == service.packageName)
            }.map { w -> Rect().also { w.getBoundsInScreen(it) } }
            // Выбираем свободную полосу в обход панели выделения и клавиатуры.
            val y = listOf(.5f,.7f,.3f,.6f,.4f).map { area.top + area.height()*it }.firstOrNull { y ->
                val band = Rect((area.exactCenterX()-kotlin.math.abs(dx)).toInt(),y.toInt()-2,
                    (area.exactCenterX()+kotlin.math.abs(dx)).toInt(),y.toInt()+3)
                obstacles.none { Rect.intersects(band,it) }
            } ?: run {
                log("путь жеста перекрыт, окон выше книги: ${obstacles.size}")
                return false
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
