package com.readingtracker.service

import android.accessibilityservice.AccessibilityService
import android.content.ClipboardManager
import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.readingtracker.Prefs
import com.readingtracker.diag.Diag
import com.readingtracker.diag.ScoutLog
import com.readingtracker.overlay.QuoteOverlay

/**
 * Ловит цитаты: в читалке открыто меню с пунктом «Копировать» (меню выделения ЛитРес,
 * «Действия» AlReader, системная панель выделения в «Свете», Яндекс Книгах и Хроме),
 * затем нажатие — трекер на миг открывает невидимое окошко и читает буфер обмена
 * (на Android 10+ буфер читает только приложение в фокусе). Если в буфере свежий текст —
 * пузырёк «цитата» поверх читалки.
 *
 * Два повода прочитать буфер:
 * 1) нажатие в меню («Копировать» или пункт без подписи — у ЛитРес нажатия без текста);
 * 2) меню закрылось, а нажатия не было (журнал 8 ноября: в ЛитРес нажатие «Копировать» до службы
 *    не доходит вовсе). Ждём 2 с и смотрим ещё раз: пока двигают границы выделения, меню
 *    прячется и возвращается — тогда буфер не трогаем.
 * Если нажали не «Копировать», буфер не новый и пузырька нет.
 *
 * Всё, что происходит, пишется в журнал разведки строками «[цитата] …».
 */
object QuoteCatcher {

    private val handler = Handler(Looper.getMainLooper())

    /** Названия читалок для журнала (пакет → «ЛитРес»). */
    @Volatile var names: Map<String, String> = emptyMap()

    /** Служба — чтобы окно цитаты могло взять текст страницы (длинная цитата). */
    private var serviceRef: java.lang.ref.WeakReference<AccessibilityService>? = null

    /** Меню с «Копировать» сейчас на экране (в этой читалке). */
    private var menuPkg: String? = null
    private var menuOpenedAt = 0L
    private var menuSeenAt = 0L
    private var scanAt = 0L

    /** Форсированный режим: в этом меню «Копировать» уже нажато — до его закрытия больше не жмём. */
    private var forcedDone = false
    private var scanPkg: String? = null
    private var overflowCheck: Runnable? = null
    private var overflowAt = 0L

    /** Последний текст, о котором уже спрашивали, — второй раз не спрашиваем. */
    private var lastText: String? = null
    private var lastTextAt = 0L
    private var probing = false
    private var probeAt = 0L

    /** Абзацы страницы на экране в минуту, когда открылось меню, — для границ цитаты и «вся страница». */
    private var pageParas: List<String> = emptyList()

    private fun log(ctx: Context, pkg: String, msg: String) =
        try { ScoutLog.append(ctx, "[цитата] ${names[pkg] ?: if (pkg == ReaderAccessibilityService.webPkg) "браузер" else pkg}: $msg") } catch (_: Exception) {}

    /** Абзацы, которые сейчас видны в читалке (для окна цитаты: «↓ в конец», «↑ в начало»). */
    fun pageParagraphs(pkg: String): List<String> {
        val svc = serviceRef?.get() ?: return emptyList()
        return try { visibleText(svc, pkg) } catch (_: Exception) { emptyList() }
    }

    // Снимаем только реальное выделение. Глобальный «Назад» может закрыть книгу.
    private fun collapse(pkg: String) {
        if (names[pkg] != "AlReader") return
        val svc = serviceRef?.get() ?: return
        fun visit(node: AccessibilityNodeInfo, level: Int): Boolean {
            if (level > 35) return false
            val start = node.textSelectionStart
            val end = node.textSelectionEnd
            if (node.isVisibleToUser && !node.isEditable && start >= 0 && end > start &&
                node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_SELECTION }) {
                val args = android.os.Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, end)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end)
                }
                if (node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args)) return true
            }
            return (0 until node.childCount).any { node.getChild(it)?.let { child -> visit(child,level+1) } == true }
        }
        runCatching { roots(svc,pkg).any { visit(it,0) } }
    }

    /** Яндекс Книги: только явно отмеченный фрагмент или текст в окне цитаты. */
    private fun selectedQuote(pkg: String): String? {
        if (names[pkg] != "Яндекс Книги") return null
        val svc = serviceRef?.get() ?: return null
        val selected = mutableSetOf<String>()
        val excerpts = mutableSetOf<String>()
        var quoteScreen = false
        var visited = 0
        fun visit(node: AccessibilityNodeInfo, level: Int) {
            if (++visited > 400 || level > 32) return
            val text = node.text?.toString().orEmpty()
            if (node.isVisibleToUser && !node.isEditable && !node.isPassword) {
                val a = node.textSelectionStart
                val b = node.textSelectionEnd
                if (a >= 0 && b > a && b <= text.length) selected += text.substring(a,b)
                val label = text.ifBlank { node.contentDescription?.toString().orEmpty() }
                if (label.trim().lowercase() in setOf("цитата","поделиться цитатой","создать цитату")) quoteScreen = true
                val key = node.viewIdResourceName.orEmpty().substringAfterLast('/').lowercase().replace("_","")
                if (key in setOf("quotetext","citationtext","selectedtext") && text.isNotBlank()) excerpts += text
            }
            for (i in 0 until node.childCount) visit(node.getChild(i) ?: continue,level+1)
        }
        roots(svc,pkg).forEach { visit(it,0) }
        return selected.singleOrNull() ?: excerpts.singleOrNull()?.takeIf { quoteScreen }
    }

    private var exact: String? = null
    private var svetPending = false
    private var pendingSelection: SvetSelection? = null
    private var svetOpened = 0L

    private fun svetEvent(service: AccessibilityService, pkg: String, event: AccessibilityEvent) {
        val type = event.eventType
        val now = android.os.SystemClock.uptimeMillis()
        val manual = type == AccessibilityEvent.TYPE_VIEW_CLICKED &&
            (event.text + listOfNotNull(event.contentDescription)).any {
                it.toString().trim().let { word -> word.equals("Копировать",true) || word.equals("Copy",true) }
            }
        if (!manual && !Prefs.forcedQuotes(service)) return
        if ((type == AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED ||
                type == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED) && event.source?.isEditable == true) return
        val explicit = type == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED ||
            (type == AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED &&
                event.fromIndex >= 0 && event.toIndex >= 0 && event.fromIndex != event.toIndex)
        if (!explicit && !manual && type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOWS_CHANGED && type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) return
        val mark = if (type == AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED && explicit) {
            val node = event.source
            if (node?.isPassword == true) return
            val text = event.text.singleOrNull()?.toString()
            SvetSelection.from(text,event.fromIndex,event.toIndex) ?:
                SvetSelection.from(node?.text?.toString(),event.fromIndex,event.toIndex)
        } else null
        // Долгое нажатие, меню и фактические границы приходят разными событиями.
        if (svetPending) {
            if (mark != null) pendingSelection = mark
            return
        }
        if (svetOpened != 0L && now - svetOpened < 900) return
        if (!manual && !explicit) {
            if (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && now - scanAt < 150) return
            scanAt = now
            val menu = scanMenu(service,pkg)
            if (menu.copy == null && menu.overflow == null) { forcedDone = false; return }
            if (forcedDone) return
        }
        // Не нажимаем «Ещё» и «Копировать» во время выделения в WebView.
        val reader = SvetReader(service,pkg)
        svetPending = true
        pendingSelection = mark
        // Панель выделения может перекрыть дерево книги к моменту отложенного чтения.
        val beforeMenu = if (explicit) reader.capture(mark) else null
        var attempts = 0
        fun show(capture: SvetCapture?, copy: String?) {
            forcedDone = true
            svetOpened = android.os.SystemClock.uptimeMillis()
            val page = capture?.page
            val buffer = page?.body ?: copy ?: run {
                reader.log("нет страницы и свежего фрагмента")
                return
            }
            val range = capture?.range ?: copy?.let { SvetSelection.from(it,0,it.length)?.locate(buffer) }
            reader.log("страница ${page?.number}/${page?.total}, ${buffer.length} знаков, выделено ${range?.count() ?: 0}")
            QuoteOverlay.show(service,pkg,buffer,emptyList(),page?.let(reader::session),range)
        }
        val open = object : Runnable {
            override fun run() {
                svetPending = false
                val hint = pendingSelection
                pendingSelection = null
                if (scanPkg != pkg || !Prefs.quotes(service) || QuoteOverlay.isOpen ||
                    (!manual && !Prefs.forcedQuotes(service))) return
                val live = reader.capture(hint)
                val capture = live ?: beforeMenu?.takeIf {
                    service.rootInActiveWindow?.packageName?.toString() == pkg &&
                        service.windows.any { w -> w.id == it.page.window }
                }?.let { it.copy(range = hint?.locate(it.page.body) ?: it.range) }
                if ((capture == null || capture.page.number !in 1..capture.page.total) && ++attempts < 5) {
                    pendingSelection = hint
                    svetPending = true
                    handler.postDelayed(this,160)
                } else if (manual && capture?.range == null) {
                    probeAt = System.currentTimeMillis()
                    probe(service,pkg,svetCopy = { show(capture,it) })
                } else if (capture != null) {
                    show(capture,null)
                } else if (!forcedDone) {
                    reader.log("нет видимого текста книги после $attempts попыток")
                    if (service.rootInActiveWindow?.packageName?.toString() == pkg) {
                        if (hint != null) show(null,hint.fragment)
                        else if (explicit) android.widget.Toast.makeText(service,
                            "Не вижу текст книги. Выдели фрагмент ещё раз",android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        handler.postDelayed(open, if (manual) 350L else 200L)
    }

    fun onEvent(service: AccessibilityService, pkg: String, event: AccessibilityEvent) {
        // Цитаты выключены в настройках
        if (!Prefs.quotes(service)) return
        if (QuoteOverlay.isOpen && !QuoteOverlay.isCollecting) return
        if (QuoteOverlay.isCollecting && !QuoteOverlay.collectingFor(pkg)) return
        if (scanPkg != pkg) {
            scanPkg = pkg
            exact = null
            menuPkg = null
            pageParas = emptyList()
            forcedDone = false
            overflowAt = 0L
            scanAt = 0L
        }
        serviceRef = java.lang.ref.WeakReference(service)
        if (names[pkg] == "Свет") return svetEvent(service,pkg,event)
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED,
            AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED,
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                val now = System.currentTimeMillis()
                // Изменения содержимого идут потоком: смотрим не чаще раза в 0,4 с
                if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
                    now - scanAt < 400 && now - overflowAt > 1200) return
                scanAt = now
                val menu = scanMenu(service, pkg)
                val open = menu.copy != null

                // Форсированный режим: меню выделения появилось — «Копировать» жмёт трекер.
                // Пока открыто окно цитаты (не свёрнутое), не трогаем ничего.
                if (Prefs.forcedQuotes(service)) {
                    if (menu.copy == null && menu.overflow == null) {
                        forcedDone = false
                    } else if (!forcedDone) {
                        if (menu.copy != null && forceCopy(service, pkg, menu.copy)) return
                        val ov = menu.overflow
                        if (ov != null && now - overflowAt > 1500) {
                            overflowAt = now
                            pageParas = pageParagraphs(pkg)
                            log(service, pkg, "форсированно: открываю «Ещё»")
                            if (click(ov)) checkOverflow(service, pkg)
                            return
                        }
                    } else return
                }

                if (open) {
                    if (menuPkg != pkg) {
                        menuOpenedAt = now
                        exact = runCatching { selectedQuote(pkg) }.getOrNull()
                        // Страница под меню — пока меню открыто, она ещё на экране
                        pageParas = try { visibleText(service, pkg) } catch (_: Exception) { emptyList() }
                        log(service, pkg, "меню с «Копировать» открыто")
                    }
                    menuPkg = pkg; menuSeenAt = now
                } else if (menuPkg == pkg) {
                    // Меню закрылось. Нажатие, если было, уже прочитало буфер.
                    menuPkg = null
                    if (now - probeAt > 3000 && now - menuOpenedAt < 120_000) {
                        val closedAt = now
                        handler.postDelayed({
                            if (scanPkg != pkg || menuPkg == pkg) return@postDelayed            // меню вернулось — двигали выделение
                            if (probeAt > closedAt) return@postDelayed       // за это время уже прочитали
                            log(service, pkg, "меню закрылось без нажатия, читаю буфер")
                            probeAt = System.currentTimeMillis()
                            probe(service.applicationContext, pkg)
                        }, 2000)
                    }
                }
            }
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                if (System.currentTimeMillis() - probeAt < 1500) return      // это нажал сам трекер
                val text = clickText(event)
                val copyWord = text.split(' ', '\n').any { it.equals("Копировать", true) || it.equals("Copy", true) }
                val menuOpen = menuPkg == pkg && System.currentTimeMillis() - menuSeenAt < 60_000
                if (!copyWord && !menuOpen) return
                // Нажали в меню что-то другое с подписью («Поделиться», «Заметка») — не копирование
                if (!copyWord && text.isNotBlank() && text.length < 40) return
                menuPkg = null
                if (!menuOpen) exact = runCatching { selectedQuote(pkg) }.getOrNull()
                if (pageParas.isEmpty()) pageParas = try { visibleText(service, pkg) } catch (_: Exception) { emptyList() }
                log(service, pkg, if (copyWord) "нажали «Копировать», читаю буфер" else "нажатие в меню, читаю буфер")
                probeAt = System.currentTimeMillis()
                // Читалке нужно мгновение, чтобы положить текст в буфер
                handler.postDelayed({ probe(service.applicationContext, pkg) }, 350)
            }
        }
    }

    // После «Ещё» Android иногда не присылает ещё одного события окна.
    private fun checkOverflow(service: AccessibilityService, pkg: String) {
        overflowCheck?.let { handler.removeCallbacks(it) }
        val opened = overflowAt
        val check = object : Runnable {
            var attempts = 0
            override fun run() {
                if (scanPkg != pkg || opened != overflowAt || forcedDone || probeAt >= opened ||
                    !Prefs.quotes(service) || !Prefs.forcedQuotes(service) ||
                    (QuoteOverlay.isOpen && !QuoteOverlay.isCollecting)) return
                val copy = runCatching { scanMenu(service, pkg).copy }.getOrNull()
                if (copy != null) forceCopy(service, pkg, copy)
                else if (++attempts < 3) handler.postDelayed(this, 250)
            }
        }
        overflowCheck = check
        handler.postDelayed(check, 220)
    }

    private fun forceCopy(service: AccessibilityService, pkg: String, copy: AccessibilityNodeInfo): Boolean {
        val now = System.currentTimeMillis()
        if (now - probeAt < 1200) return true
        if (now - overflowAt > 1500 || pageParas.isEmpty()) pageParas = pageParagraphs(pkg)
        exact = runCatching { selectedQuote(pkg) }.getOrNull()
        if (!runCatching { click(copy) }.getOrDefault(false)) return false
        forcedDone = true
        menuPkg = null
        probeAt = now
        log(service, pkg, "форсированно: нажимаю «Копировать»")
        handler.postDelayed({
            if (scanPkg != pkg || probeAt != now || !Prefs.quotes(service) ||
                (QuoteOverlay.isOpen && !QuoteOverlay.isCollecting)) return@postDelayed
            probe(service.applicationContext, pkg)
        }, 450)
        // Открытое окно цитаты может скрыть событие закрытия меню.
        handler.postDelayed({
            if (scanPkg == pkg && probeAt == now) forcedDone = false
        }, 1500)
        return true
    }

    private fun clickText(event: AccessibilityEvent): String {
        val src = try { event.source } catch (_: Exception) { null }
        return listOfNotNull(
            event.text?.joinToString(" ") { it?.toString() ?: "" },
            event.contentDescription?.toString(),
            src?.text?.toString(), src?.contentDescription?.toString()
        ).joinToString(" ").trim()
    }

    /** Нажать узел или ближайшего нажимаемого родителя. */
    private fun click(node: AccessibilityNodeInfo): Boolean {
        var n: AccessibilityNodeInfo? = node
        var depth = 0
        while (n != null && depth < 5) {
            if (n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            n = n.parent; depth++
        }
        return try { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Exception) { false }
    }

    /** Окна этой читалки (панель выделения и всплывающие меню — отдельные окна). */
    private fun roots(service: AccessibilityService, pkg: String): List<AccessibilityNodeInfo> {
        val roots = mutableListOf<AccessibilityNodeInfo>()
        try {
            for (w in service.windows) {
                if (w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD || w.type == AccessibilityWindowInfo.TYPE_SYSTEM) continue
                val r = w.root ?: continue
                if (r.packageName?.toString() == pkg) roots += r
            }
        } catch (_: Exception) {}
        if (roots.isEmpty()) service.rootInActiveWindow?.let { if (it.packageName?.toString() == pkg) roots += it }
        return roots
    }

    private class Menu(val copy: AccessibilityNodeInfo?, val overflow: AccessibilityNodeInfo?)

    /**
     * Меню выделения: пункт «Копировать»; если его не видно — кнопка «Ещё» системной панели
     * выделения (id …:id/overflow, в «Свете» «Копировать» спрятан за ней).
     */
    private fun scanMenu(service: AccessibilityService, pkg: String): Menu {
        var overflow: AccessibilityNodeInfo? = null
        for (r in roots(service, pkg)) {
            val found = try { r.findAccessibilityNodeInfosByText("Копировать") } catch (_: Exception) { null }
            found?.firstOrNull { n ->
                n.isVisibleToUser && (n.text?.toString()?.trim().equals("Копировать", true) ||
                    n.contentDescription?.toString()?.trim().equals("Копировать", true))
            }?.let { return Menu(it, null) }
            if (overflow == null) {
                val ov = try { r.findAccessibilityNodeInfosByViewId("android:id/overflow") } catch (_: Exception) { null }
                overflow = ov?.firstOrNull { it.isVisibleToUser }
                if (overflow == null) overflow = findOverflow(r, 0)
            }
        }
        return Menu(null, overflow)
    }

    private fun findOverflow(n: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
        if (depth > 12) return null
        val id = n.viewIdResourceName
        if (id != null && id.endsWith(":id/overflow") && n.isVisibleToUser) {
            val d = n.contentDescription?.toString()?.trim() ?: ""
            if (d.equals("Ещё", true) || d.equals("Еще", true) || d.equals("Больше", true) || d.contains("More", true) ||
                d.contains("дополнительное меню", true)) return n
        }
        for (k in 0 until n.childCount) findOverflow(n.getChild(k) ?: continue, depth + 1)?.let { return it }
        return null
    }

    private val FOOTNOTE = Regex("^\\[?\\d{1,3}\\]?$")

    /**
     * Текст, который сейчас виден на странице, абзацами. Куски одного абзаца («Свет» режет абзац
     * на сносках и курсиве) склеиваются: следующий кусок со знака препинания или строчной буквы,
     * или предыдущий не кончается точкой — тот же абзац. Номера сносок выбрасываются.
     * Подписи кнопок читалки (узлы с id приложения) не берутся, если это не длинный текст (у ЛитРес
     * страница целиком лежит в описании одного узла).
     */
    internal fun visibleText(service: AccessibilityService, pkg: String, source: List<AccessibilityNodeInfo> = roots(service,pkg),
                             bounds: android.graphics.Rect? = null,
                             onSelected: ((AccessibilityNodeInfo,SvetSelection) -> Unit)? = null): List<String> {
        val dm = service.resources.displayMetrics
        val screen = bounds ?: android.graphics.Rect(0, 0, dm.widthPixels, dm.heightPixels)
        val frags = mutableListOf<String>()
        val svet = names[pkg] == "Свет"
        val headers = mutableSetOf<String>()
        val box = android.graphics.Rect()
        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            if (frags.size >= 500 || depth > 40) return
            if (n.isVisibleToUser) {
                n.getBoundsInScreen(box)
                if (box.height() > 0 && android.graphics.Rect.intersects(box, screen)) {
                    val native = n.viewIdResourceName?.contains(":id/") == true
                    val t = n.text?.toString()
                    val d = n.contentDescription?.toString()
                    if (svet && n.className?.toString() == "android.webkit.WebView") {
                        t?.trim()?.let { headers += it }
                    }
                    when {
                        // В «Свете» сам WebView содержит название книги, текст лежит в дочерних узлах.
                        svet && (native || n.className?.toString() == "android.webkit.WebView" ||
                            n.isClickable && t?.trim() in setOf("Выделить", "Копировать", "Заметка", "Ещё")) -> Unit
                        t != null && t.isNotBlank() && (!native || t.length >= 40) -> {
                            frags += t
                            if (onSelected != null && !n.isEditable && !n.isPassword)
                                SvetSelection.from(t,n.textSelectionStart,n.textSelectionEnd)?.let { onSelected(n,it) }
                        }
                        !svet && t.isNullOrBlank() && d != null && d.length >= 40 -> frags += d
                    }
                }
            }
            for (k in 0 until n.childCount) walk(n.getChild(k) ?: continue, depth + 1)
        }
        for (r in source) walk(r, 0)

        val paras = mutableListOf<StringBuilder>()
        for (raw in frags) {
            val f = raw.replace('\n', ' ').trim()
            if (f.isEmpty() || FOOTNOTE.matches(f) || (svet && (f == "/" || f in headers))) continue
            val prev = paras.lastOrNull()
            val joinTight = f.first() in ".,;:!?)»…"
            val joinSpace = f.first().isLowerCase() || f.first() == '—' || f.first() == '–' ||
                (prev != null && prev.isNotEmpty() && prev.last() !in ".!?…»\"”" )
            when {
                prev == null -> paras += StringBuilder(f)
                joinTight || (prev.isNotEmpty() && prev.last() in "(«„") -> prev.append(f)
                joinSpace -> prev.append(' ').append(f)
                else -> paras += StringBuilder(f)
            }
        }
        return paras.map { it.toString() }
    }

    /** Невидимое окошко на миг забирает фокус: только так можно прочитать буфер обмена. */
    private fun retry(ctx: Context, pkg: String, request: Long, attempt: Int) {
        if (request != probeAt || scanPkg != pkg || !Prefs.quotes(ctx)) return
        val service = serviceRef?.get() ?: return
        if (service.rootInActiveWindow?.packageName?.toString() != pkg) return
        runCatching { scanMenu(service, pkg).copy?.let { click(it) } }
        handler.postDelayed({ if (request == probeAt) probe(ctx, pkg, attempt) }, 400)
    }

    private fun warn(ctx: Context, pkg: String, request: Long) {
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val retry = android.widget.Button(ctx).apply {
            text = "Нет свежего текста · Повторить"
            isAllCaps = false
        }
        fun dismiss() { runCatching { wm.removeView(retry) } }
        retry.setOnClickListener {
            dismiss()
            if (probeAt == request) QuoteCatcher.retry(ctx,pkg,request,0)
        }
        val params = WindowManager.LayoutParams(-2,-2,WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,PixelFormat.TRANSLUCENT).apply {
            gravity = android.view.Gravity.BOTTOM
        }
        runCatching { wm.addView(retry,params) }
        handler.postDelayed({ dismiss() },8000)
    }

    private fun probe(ctx: Context, pkg: String, attempt: Int = 0, svetCopy: ((String?) -> Unit)? = null) {
        if (probing || scanPkg != pkg || !Prefs.quotes(ctx) ||
            (QuoteOverlay.isOpen && !QuoteOverlay.isCollecting)) return
        val requestedAt = probeAt
        if (svetCopy == null && !Settings.canDrawOverlays(ctx)) {
            Diag.set(ctx, Diag.ERROR, "${Diag.time()} цитата: нет разрешения на окна поверх")
            log(ctx, pkg, "нет разрешения на окна поверх других приложений")
            return
        }
        probing = true
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val view = View(ctx)
        val params = WindowManager.LayoutParams(1, 1,
            if (svetCopy != null) WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            else WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT)
        var done = false
        fun finish(focused: Boolean) {
            if (done) return
            done = true
            val canRead = focused || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
            val (text, why) = if (canRead) readClip(ctx) else null to "фокус не пришёл, буфер не прочитан"
            try { wm.removeView(view) } catch (_: Exception) {}
            probing = false
            if (scanPkg != pkg || requestedAt != probeAt || !Prefs.quotes(ctx) ||
                (QuoteOverlay.isOpen && !QuoteOverlay.isCollecting)) return
            if (svetCopy != null) {
                svetCopy(text?.trim()?.takeIf { it.isNotEmpty() })
                return
            }
            val t = exact?.trim()?.takeIf { names[pkg] == "Яндекс Книги" && it.length > 1 } ?: text?.trim()
            exact = null
            if ((t == null || t.length < 2 || (t == lastText && System.currentTimeMillis() - lastTextAt < 5000)) &&
                names[pkg] in setOf("Яндекс Книги","AlReader") && requestedAt > 0) {
                log(ctx,pkg,why)
                if (attempt == 0) handler.postDelayed({ retry(ctx,pkg,requestedAt,1) }, 300)
                else warn(ctx,pkg,requestedAt)
                return
            }
            if (t != null && t.length >= 2) collapse(pkg)
            when {
                t == null -> log(ctx, pkg, why)
                t.length < 2 -> log(ctx, pkg, "в буфере меньше двух знаков")
                t == lastText && System.currentTimeMillis() - lastTextAt < 5000 -> log(ctx, pkg, "тот же текст, что в прошлый раз, — пузырька нет")
                QuoteOverlay.isCollecting -> {
                    lastText = t
                    lastTextAt = System.currentTimeMillis()
                    log(ctx, pkg, "длинная цитата: дописываю ${t.length} знаков")
                    QuoteOverlay.onCopied(pkg, t)
                }
                else -> {
                    lastText = t
                    lastTextAt = System.currentTimeMillis()
                    log(ctx, pkg, "пузырёк, ${t.length} знаков, страница ${pageParas.sumOf { it.length }} знаков")
                    QuoteOverlay.show(ctx, pkg, t, pageParas)
                }
            }
            pageParas = emptyList()
        }
        view.viewTreeObserver.addOnWindowFocusChangeListener { has -> if (has) handler.post { finish(true) } }
        try { wm.addView(view, params) } catch (e: Exception) {
            probing = false
            Diag.set(ctx, Diag.ERROR, "${Diag.time()} цитата: $e")
            log(ctx, pkg, "окошко не открылось: $e")
            svetCopy?.invoke(null)
            return
        }
        // Фокус не пришёл за 1,2 с — пробуем как есть (на старых Android можно и без фокуса)
        handler.postDelayed({ finish(view.hasWindowFocus()) }, 1200)
    }

    /** Текст из буфера, если он положен только что (не старше 20 с); иначе null и причина. */
    private fun readClip(ctx: Context): Pair<String?, String> = try {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val desc = cm.primaryClipDescription
        if (desc == null) null to "буфер пуст или недоступен"
        else {
            // Отметка времени в разных версиях Android — то от включения телефона, то обычное время: годится любое
            val ts = desc.timestamp
            val fresh = ts == 0L || kotlin.math.abs(System.currentTimeMillis() - ts) < 20_000 ||
                kotlin.math.abs(android.os.SystemClock.elapsedRealtime() - ts) < 20_000
            val age = minOf(kotlin.math.abs(System.currentTimeMillis() - ts),
                kotlin.math.abs(android.os.SystemClock.elapsedRealtime() - ts))
            val recent = System.currentTimeMillis() - probeAt + 2600
            if (!fresh || (ts != 0L && age > recent)) null to "в буфере старый текст"
            else {
                val s = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString()
                s to "в буфере не текст"
            }
        }
    } catch (e: Exception) {
        Diag.set(ctx, Diag.ERROR, "${Diag.time()} буфер: $e")
        null to "буфер: $e"
    }
}
