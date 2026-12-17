package com.readingtracker.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.readingtracker.Constants
import com.readingtracker.diag.ScoutLog
import java.util.concurrent.ConcurrentHashMap

/**
 * Служба специальных возможностей.
 * 1) Отмечает активность в читалках (перелистывания, касания) — для паузы через 3 минуты.
 * 2) Разведка: записывает в журнал текст экранов и нажатий в читалках,
 *    чтобы потом научиться брать автора и название автоматически.
 */
class ReaderAccessibilityService : AccessibilityService() {

    companion object {
        fun isEnabled(context: Context): Boolean {
            val enabled = Settings.Secure.getString(
                context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val me = ComponentName(context, ReaderAccessibilityService::class.java)
            return enabled.split(':').any {
                ComponentName.unflattenFromString(it) == me
            }
        }

        @Volatile private var instance: ReaderAccessibilityService? = null

        /** Ручной таймер: слушать все приложения (true) или только читалки (false). */
        fun widen(all: Boolean) {
            val s = instance ?: return
            s.wide = all
            s.applyPackages()
        }

        /** Чтение «В интернете»: слушать ещё и браузер (адрес, перелистывания, «Копировать»); null — перестать. */
        fun watchWeb(pkg: String?) {
            webPkg = pkg
            instance?.applyPackages()
        }

        @Volatile var webPkg: String? = null
            private set

        /** «Свет» открыт трекером: дойти до книги (название) или до «Моих книг» (null). */
        fun svetOpen(title: String?) {
            svetTitle = title; svetAt = System.currentTimeMillis(); svetTabPressed = false
        }
        @Volatile private var svetTitle: String? = null
        @Volatile private var svetAt = 0L
        @Volatile private var svetTabPressed = false

        /** Счётчики событий по типам — для экрана проверки. */
        val eventTypeCounts = ConcurrentHashMap<String, Int>()
    }

    private var tracked: Map<String, String> = emptyMap()
    private var wide = false

    private fun applyPackages() {
        try {
            serviceInfo = serviceInfo.apply {
                packageNames = if (wide || tracked.isEmpty()) null
                    else (tracked.keys + listOfNotNull(webPkg)).toTypedArray()
            }
        } catch (_: Exception) {}
    }
    private val ACTIVE_TYPES = setOf(
        AccessibilityEvent.TYPE_VIEW_SCROLLED, AccessibilityEvent.TYPE_VIEW_CLICKED,
        AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, AccessibilityEvent.TYPE_VIEW_SELECTED
    )
    private val lastDumpAt = HashMap<String, Long>()
    private val lastDumpHash = HashMap<String, Int>()

    override fun onServiceConnected() {
        instance = this
        tracked = Constants.detectTrackedApps(this)
        serviceInfo = serviceInfo.apply {
            if (tracked.isNotEmpty() && !ActivitySignal.manual) packageNames = (tracked.keys + listOfNotNull(webPkg)).toTypedArray()
            eventTypes = AccessibilityEvent.TYPES_ALL_MASK
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            notificationTimeout = 150
        }
        ActivitySignal.accessibilityConnected = true
        QuoteCatcher.names = tracked
        ScoutLog.append(this, "=== служба подключена, читалки: ${tracked.values.joinToString()}")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val pkg = event.packageName?.toString() ?: return
        if (pkg == webPkg && pkg !in tracked) {
            // Браузер во время чтения «В интернете»: перелистывания, адрес, «Копировать»; содержимое в журнал не пишем
            when (event.eventType) {
                AccessibilityEvent.TYPE_VIEW_SCROLLED, AccessibilityEvent.TYPE_VIEW_CLICKED,
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
                AccessibilityEvent.TYPE_VIEW_SELECTED -> ActivitySignal.touch(pkg)
            }
            try { browser(pkg, event) } catch (_: Exception) {}
            try { QuoteCatcher.onEvent(this, pkg, event) } catch (_: Exception) {}
            return
        }
        if (pkg !in tracked) {
            // Ручной таймер: перелистывания в любой другой читалке, кроме самого трекера и системной шторки
            if (ActivitySignal.manual && pkg != packageName && pkg != "com.android.systemui" &&
                event.eventType in ACTIVE_TYPES) ActivitySignal.touchAny()
            return
        }
        val type = AccessibilityEvent.eventTypeToString(event.eventType)
        val key = "${tracked[pkg]}: $type"
        eventTypeCounts[key] = (eventTypeCounts[key] ?: 0) + 1

        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_SCROLLED,
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED,
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_SELECTED,
            AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED -> ActivitySignal.touch(pkg)
        }

        try {
            scout(pkg, event)
        } catch (_: Exception) {}
        // Цитаты: «Копировать» в читалке → пузырёк
        try { QuoteCatcher.onEvent(this, pkg, event) } catch (_: Exception) {}
        when (tracked[pkg]) {
            "ЛитРес" -> try { litres(pkg, event) } catch (_: Exception) {}
            "AlReader" -> try { alreader(pkg, event) } catch (_: Exception) {}
            "Свет" -> try { svet(pkg, event) } catch (_: Exception) {}
            "Яндекс Книги" -> try { yandex(pkg, event) } catch (_: Exception) {}
        }
    }

    private fun AccessibilityNodeInfo.str() = text?.toString()?.replace('\n', ' ')?.trim()?.takeIf { it.isNotEmpty() }
    private fun AccessibilityNodeInfo.desc() = contentDescription?.toString()?.replace('\n', ' ')?.trim()?.takeIf { it.isNotEmpty() }

    private fun ids(pkg: String, node: AccessibilityNodeInfo, name: String): List<AccessibilityNodeInfo> =
        try { node.findAccessibilityNodeInfosByViewId("$pkg:id/$name") ?: emptyList() } catch (_: Exception) { emptyList() }

    /** Текст события нажатия: подписи и описание. */
    private fun clickText(event: AccessibilityEvent): String {
        val src = try { event.source } catch (_: Exception) { null }
        return listOfNotNull(
            event.text?.joinToString(" ") { it?.toString() ?: "" },
            event.contentDescription?.toString(),
            src?.str(), src?.desc()
        ).joinToString(" ").trim()
    }

    /** Книга, выбранная в библиотеке или карточке, — пока не нажали «Читать». */
    private var chosenTitle: String? = null
    private var chosenAuthor: String? = null
    private var chosenPkg: String? = null
    private var chosenAt = 0L

    private fun choose(pkg: String, title: String, author: String?) {
        chosenTitle = title; chosenAuthor = author; chosenPkg = pkg; chosenAt = System.currentTimeMillis()
        if (author != null) ReaderScreen.rememberAuthor(this, title, author)
    }

    /** Нажали «Читать» — выбранная книга считается открытой на экране. */
    private fun readPressed(pkg: String) {
        val t = chosenTitle ?: return
        if (chosenPkg != pkg || System.currentTimeMillis() - chosenAt > 10 * 60_000) return
        ReaderScreen.seeTitle(pkg, t)
        chosenTitle = null
    }

    private var screenAt = HashMap<String, Long>()

    /** Содержимое экрана читаем не чаще раза в 1,2 с на читалку. */
    private fun throttled(pkg: String): Boolean {
        val now = System.currentTimeMillis()
        if (now - (screenAt[pkg] ?: 0L) < 1200) return true
        screenAt[pkg] = now
        return false
    }

    // ── AlReader (журнал разведки 1–4 ноября 2026) ───────────────────────────
    // Экран чтения рисуется сам, текста на нём нет. Книга видна в библиотеке
    // (textFileList0 desc — название прописными, textFileList3 — автор) и в «Свойствах»
    // (textView1 desc — название, textView2 desc — автор), оттуда «Читать» (propertymenu_read).
    // Страницы — в окне «Проценты/Страницы»: edittext2 — страница, text2 — «страница из 680».

    private fun alreader(pkg: String, event: AccessibilityEvent) {
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            val src = event.source
            val id = src?.viewIdResourceName?.substringAfter(":id/")
            if (id == "propertymenu_read" || clickText(event).split(' ').any { it == "Читать" }) readPressed(pkg)
            // Книга открыта прямо из списка файлов: «Автор • Название | zip …» — сразу открыта
            event.text?.map { it?.toString() ?: "" }?.firstOrNull { it.contains(" • ") }?.let { line ->
                val author = line.substringBefore(" • ").trim()
                val title = line.substringAfter(" • ").trim()
                if (title.isNotEmpty()) { choose(pkg, title, author.ifEmpty { null }); readPressed(pkg) }
            }
            return
        }
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_VIEW_SCROLLED) return
        if (throttled(pkg)) return
        val root = rootInActiveWindow ?: return

        // «Свойства» книги: название и автор в обычном написании
        val title = ids(pkg, root, "textView1").firstNotNullOfOrNull { it.desc() ?: it.str() }
        if (title != null && ids(pkg, root, "propertymenu_read").isNotEmpty()) {
            val author = ids(pkg, root, "textView2").firstNotNullOfOrNull { it.desc() ?: it.str() }
            choose(pkg, title, author)
            ids(pkg, root, "textView3").firstNotNullOfOrNull { it.desc() ?: it.str() }
                ?.let { ReaderScreen.rememberGenres(this, title, it) }
        }

        // Оглавление (AlReader3TreeContent): первая строка — название открытой книги
        if (ids(pkg, root, "contentmenu_expand").isNotEmpty()) {
            ids(pkg, root, "textFileList0").firstNotNullOfOrNull { it.desc() ?: it.str() }
                ?.let { ReaderScreen.seeTitle(pkg, it) }
        }

        // Список файлов: «Автор • Название» в textFileList3
        for (n in ids(pkg, root, "textFileList3").take(40)) {
            val line = n.str() ?: continue
            if (!line.contains(" • ")) continue
            ReaderScreen.rememberAuthor(this, line.substringAfter(" • ").trim(), line.substringBefore(" • ").trim())
        }

        // Библиотека: пары «название — автор» в одной строке списка
        for (n in ids(pkg, root, "textFileList0").take(40)) {
            val t = n.desc() ?: n.str() ?: continue
            if (t == "..") continue
            val parent = n.parent ?: continue
            val author = ids(pkg, parent, "textFileList3").firstNotNullOfOrNull { it.str() } ?: continue
            // В списке файлов здесь «Автор • Название», а в textFileList0 — имя файла: эта пара не годится
            if (author.contains(" • ")) continue
            ReaderScreen.rememberAuthor(this, t, author)
            ids(pkg, parent, "textFileList4").firstNotNullOfOrNull { it.str() }
                ?.let { ReaderScreen.rememberGenres(this, t, it) }
        }

        // Окно «Проценты/Страницы»
        val page = ids(pkg, root, "edittext2").firstNotNullOfOrNull { it.str() }
        val of = ids(pkg, root, "text2").firstNotNullOfOrNull { it.str() }
        if (page != null && of != null && of.contains("из")) ReaderScreen.seePages(pkg, "$page ${of.substringAfter("страница").trim()}")
    }

    // ── «Свет» (журнал разведки 3–4 ноября 2026) ─────────────────────────────
    // Почти без id, всё в описаниях. Карточка книги: «16+», автор, название,
    // «Примерная длительность чтения: …», «Читать». В читалке: navigation_textView — название
    // (в оглавлении), current_page_text и total_pages_text — страницы.

    private fun svet(pkg: String, event: AccessibilityEvent) {
        if (svetAt > 0) try {
            if (event.className?.toString()?.endsWith("ReaderActivity") == true) svetAt = 0
            else if (event.eventType != AccessibilityEvent.TYPE_VIEW_CLICKED) svetAuto(pkg)
        } catch (_: Exception) {}
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            if (clickText(event).split(' ').any { it == "Читать" }) readPressed(pkg)
            return
        }
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_VIEW_SCROLLED) return
        if (throttled(pkg)) return
        val root = rootInActiveWindow ?: return

        // Читалка: название из оглавления, страницы внизу
        ids(pkg, root, "navigation_textView").firstNotNullOfOrNull { it.str() }?.let { ReaderScreen.seeTitle(pkg, it) }
        val cur = ids(pkg, root, "current_page_text").firstNotNullOfOrNull { it.str() }
        val total = ids(pkg, root, "total_pages_text").firstNotNullOfOrNull { it.str() }
        if (cur != null && total != null) ReaderScreen.seePages(pkg, "$cur из $total")

        // Карточка книги: два описания перед «Примерная длительность чтения»
        val descs = mutableListOf<String>()
        collectDescs(root, descs, 0)
        val i = descs.indexOfFirst { it.startsWith("Примерная длительность") }
        if (i >= 2) {
            val t = descs[i - 1]; val a = descs[i - 2]
            if (t.length in 1..200 && a.length in 2..80) choose(pkg, t, a)
        }
    }

    // После перехода в «Мои книги» ищем заголовок среди видимых карточек.
    // Если нужной книги нет, оставляем открытым список.
    private var svetAutoAt = 0L

    private fun svetAuto(pkg: String) {
        val now = System.currentTimeMillis()
        if (now - svetAt > 25_000) { svetAt = 0; return }
        if (now - svetAutoAt < 400) return
        svetAutoAt = now
        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() != pkg) return
        val nodes = mutableListOf<Pair<AccessibilityNodeInfo, String>>()
        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            if (nodes.size >= 200 || depth > 30) return
            if (n.isVisibleToUser) (n.desc() ?: n.str())?.let {
                nodes += n to it.replace(' ', ' ').replace(' ', ' ')
            }
            for (k in 0 until n.childCount) walk(n.getChild(k) ?: continue, depth + 1)
        }
        walk(root, 0)
        val onMyBooks = nodes.any { it.second == "Мои книги" || it.second == "На устройстве" ||
            it.second.startsWith("Последняя активность") }
        if (onMyBooks) {
            val t = svetTitle?.let { ReaderScreen.normalize(it) }
            if (t.isNullOrEmpty()) { svetAt = 0; return }
            val matches = nodes.filter { (_, label) ->
                val key = ReaderScreen.normalize(label)
                key == t || key.endsWith(" $t") || (t.length >= 12 && key.contains(t))
            }
            val hit = matches.firstOrNull { it.second.startsWith("Последняя активность") }
                ?: matches.singleOrNull()
            if (hit != null && clickNode(hit.first)) svetAt = 0
            return
        }
        if (!svetTabPressed) {
            val tab = nodes.firstOrNull { it.second.startsWith("Мои книги Вкладка") } ?: return
            if (clickNode(tab.first)) {
                svetTabPressed = true
                // Список иногда загружается до следующего разрешённого опроса.
                val launch = svetAt
                for (delay in listOf(500L, 1200L, 2400L)) {
                    android.os.Handler(mainLooper).postDelayed({
                        if (svetAt == launch && svetTabPressed && instance === this) runCatching { svetAuto(pkg) }
                    }, delay)
                }
            }
        }
    }

    /** Нажать узел (или ближайшего нажимаемого родителя). */
    private fun clickNode(node: AccessibilityNodeInfo): Boolean {
        var n: AccessibilityNodeInfo? = node
        var depth = 0
        while (n != null && depth < 6) {
            if (n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            n = n.parent; depth++
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun collectDescs(node: AccessibilityNodeInfo, out: MutableList<String>, depth: Int) {
        if (out.size >= 120 || depth > 25) return
        (node.desc() ?: node.str())?.let { out += it }
        for (k in 0 until node.childCount) collectDescs(node.getChild(k) ?: continue, out, depth + 1)
    }

    // ── Яндекс Книги (журнал разведки 6 ноября 2026) ─────────────────────────
    // Читалка (Reader2Activity): вверху «Закрыть читалку» (описание), за ним два текста без id —
    // название и автор; видны при открытии книги и в меню. Страниц нет, только «12% от всей книги».
    // Библиотека и «Мои книги»: описание обложки «Имя розы. Автор Умберто Эко. Обложка[. Прогресс: …]».

    private val YANDEX_COVER = Regex("^(.+?)\\. Автор (.+?)\\. Обложка")

    private fun yandex(pkg: String, event: AccessibilityEvent) {
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            // Окно конца книги иногда видно только в нажатии (журнал 8 ноября)
            val src = event.source ?: return
            val n = mutableListOf<Pair<Boolean, String>>()
            collectYandex(src, n, 0)
            yandexFinished(pkg, n)
            return
        }
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_VIEW_SCROLLED) return
        if (throttled(pkg)) return
        val root = rootInActiveWindow ?: return
        val nodes = mutableListOf<Pair<Boolean, String>>()   // (описание?, значение)
        collectYandex(root, nodes, 0)

        // Читалка: два текста сразу за «Закрыть читалку»
        val close = nodes.indexOfFirst { it.first && it.second == "Закрыть читалку" }
        if (close >= 0) {
            val texts = nodes.drop(close + 1).takeWhile { !(it.first && it.second == "Ещё") }.filter { !it.first }.map { it.second }
            val title = texts.getOrNull(0)?.takeIf { it.length in 1..200 }
            val author = texts.getOrNull(1)?.takeIf { it.length in 2..80 && !it.first().isDigit() }
            if (title != null) {
                if (author != null) ReaderScreen.rememberAuthor(this, title, author)
                ReaderScreen.seeTitle(pkg, title)
            }
        }

        // Конец книги (журнал 8 ноября): end_of_book_title «Поздравляем! Вы прочитали еще одну книгу»,
        // следом обложка прочитанной книги «Название. Автор …. Обложка. Прогресс: 98 процентов», ниже — советы
        yandexFinished(pkg, nodes)

        // Карточка книги (журнал 8 ноября): bookHeaderTitle — название, bookHeaderAuthors — автор
        val headTitle = ids(pkg, root, "bookHeaderTitle").firstNotNullOfOrNull { it.str() }
        val headAuthor = ids(pkg, root, "bookHeaderAuthors").firstNotNullOfOrNull { it.str() }
        if (headTitle != null && headAuthor != null) ReaderScreen.rememberAuthor(this, headTitle, headAuthor)

        // Обложки в библиотеке: название и автор
        for ((isDesc, v) in nodes) {
            if (!isDesc) continue
            val m = YANDEX_COVER.find(v) ?: continue
            ReaderScreen.rememberAuthor(this, m.groupValues[1].trim(), m.groupValues[2].trim())
        }
    }

    private fun yandexFinished(pkg: String, nodes: List<Pair<Boolean, String>>) {
        val head = nodes.indexOfFirst { !it.first && it.second.startsWith("Поздравляем! Вы прочитали") }
        if (head < 0) return
        nodes.drop(head).firstNotNullOfOrNull { (isDesc, v) -> if (isDesc) YANDEX_COVER.find(v) else null }
            ?.let { ReaderScreen.seeFinished(pkg, it.groupValues[1].trim()) }
    }

    private fun collectYandex(node: AccessibilityNodeInfo, out: MutableList<Pair<Boolean, String>>, depth: Int) {
        if (out.size >= 200 || depth > 25) return
        node.str()?.let { out += false to it }
        node.desc()?.let { if (it != node.str()) out += true to it }
        for (k in 0 until node.childCount) collectYandex(node.getChild(k) ?: continue, out, depth + 1)
    }

    // ── Браузер: адресная строка ─────────────────────────────────────────────
    // Хром: com.android.chrome:id/url_bar; у других браузеров похожие id. Пока строку правят (в фокусе) — не читаем.

    private var lastUrl: String? = null

    private fun browser(pkg: String, event: AccessibilityEvent) {
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) return
        if (throttled(pkg)) return
        val root = rootInActiveWindow ?: return
        val bar = (ids(pkg, root, "url_bar") + ids(pkg, root, "location_bar_edit_text") +
            ids(pkg, root, "mozac_browser_toolbar_url_view") + ids(pkg, root, "url_field")).firstOrNull() ?: return
        if (bar.isFocused) return
        val url = bar.str() ?: return
        if (url.contains(' ') || !url.contains('.')) return
        ReaderScreen.seeUrl(url)
        if (url != lastUrl) { lastUrl = url; ScoutLog.append(this, "[браузер] адрес: ${url.take(200)}") }
    }

    // ── ЛитРес: название, страницы, автор ─────────────────────────────────────

    private var litresAt = 0L

    private fun litres(pkg: String, event: AccessibilityEvent) {
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_VIEW_SCROLLED) return
        val now = System.currentTimeMillis()
        if (now - litresAt < 1200) return
        litresAt = now
        val root = rootInActiveWindow ?: return

        // Экран чтения и меню читалки
        (ids(pkg, root, "book_name") + ids(pkg, root, "book_name_title")).firstNotNullOfOrNull { it.str() }
            ?.let { ReaderScreen.seeTitle(pkg, it) }
        ids(pkg, root, "progress_text_progress").firstNotNullOfOrNull { it.str() }
            ?.let { ReaderScreen.seePages(pkg, it) }

        // Библиотека и магазин: название и автор в одной карточке
        for (n in ids(pkg, root, "textViewBookName").take(40)) {
            val t = n.str() ?: continue
            val parent = n.parent ?: continue
            var author = ids(pkg, parent, "textViewAuthor").firstNotNullOfOrNull { it.str() }
            if (author == null) {
                // Карточка может быть на уровень выше; но не весь список, где книг много
                val grand = parent.parent
                if (grand != null && ids(pkg, grand, "textViewBookName").size == 1)
                    author = ids(pkg, grand, "textViewAuthor").firstNotNullOfOrNull { it.str() }
            }
            if (author != null) ReaderScreen.rememberAuthor(this, t, author)
        }
        // Магазин: название и автор в карточке на главной вкладке
        for (n in ids(pkg, root, "tv_book_title_resizable_view_main_tab").take(40)) {
            val t = n.str() ?: continue
            val parent = n.parent ?: continue
            val author = ids(pkg, parent, "tv_author_name_resizable_book_main_tab").firstNotNullOfOrNull { it.str() } ?: continue
            ReaderScreen.rememberAuthor(this, t, author)
        }
    }

    // ── Разведка ──────────────────────────────────────────────────────────────

    private fun scout(pkg: String, event: AccessibilityEvent) {
        val app = tracked[pkg] ?: pkg
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                val parts = mutableListOf<String>()
                event.text?.forEach { t -> t?.toString()?.takeIf { it.isNotBlank() }?.let { parts += it } }
                event.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { parts += "desc=$it" }
                event.source?.let { collect(it, parts, 0, 25) }
                // Нажатие на абзац книги: хватит начала абзаца
                val short = parts.filter { !isFootnote(it) }.map { if (it.length > 80) it.take(80) + "…" else it }
                ScoutLog.append(this, "[$app] КЛИК ${event.className}: ${short.distinct().joinToString(" | ").take(800)}")
            }
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                // ЛитРес уже разобран и пишет на каждой странице — его изменения не забивают журнал,
                // иначе записи других читалок вытесняются (журнал ограничен по размеру)
                if (app == "ЛитРес" && event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) return
                val now = System.currentTimeMillis()
                if (now - (lastDumpAt[pkg] ?: 0) < 4000) return
                val root = rootInActiveWindow ?: return
                // Сверху наше окно (пузырёк цитаты, форма книги) — это не экран читалки
                if (root.packageName?.toString() == packageName) return
                val all = mutableListOf<String>()
                collect(root, all, 0, 300)
                // Текст книги («Свет», Яндекс Книги отдают его абзацами) в журнал не пишем: он вытеснял всё остальное.
                // Остаются подписи, меню, названия.
                val book = all.count { isBookNoise(it) }
                var kept = all.filter { !isBookNoise(it) }
                // Страница книги на экране: строки без id (обрывки абзацев между сносками) тоже текст книги —
                // оставляем первые шесть (название, глава) и всё с id или описанием
                if (book >= 4) kept = kept.filterIndexed { i, s -> i < 6 || s.startsWith("desc: ") || WITH_ID.containsMatchIn(s) }
                val parts = kept.take(80).toMutableList()
                if (parts.isEmpty() && book > 0) return
                // Число пропущенных строк меняется от страницы к странице — в сравнение с прошлой записью не входит
                val hash = parts.hashCode()
                if (book > 0) parts += "(строк текста книги пропущено: $book)"
                if (hash == lastDumpHash[pkg]) return
                lastDumpAt[pkg] = now
                lastDumpHash[pkg] = hash
                val kind = if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) "ЭКРАН" else "изменение"
                ScoutLog.append(this, "[$app] $kind ${event.className}:\n    " +
                        parts.joinToString("\n    ").take(4000))
            }
        }
    }

    private val YANDEX_PARA = Regex("^e-[A-Za-z0-9]{4}: ")
    private val WITH_ID = Regex("^[A-Za-z_][A-Za-z0-9_]*( desc)?: ")
    private val FOOTNOTE = Regex("^(endnote\\d+-\\d+(-backlink)? ?(desc)?:|(desc: )?\\[?\\d{1,3}\\]?$)")

    /** Строка разведки — текст книги: длинный абзац, абзац Яндекс Книг (id e-XXXX), сноска «Света». */
    private fun isBookNoise(part: String): Boolean {
        val value = part.substringAfter(": ", part)
        return value.length > 100 || isFootnote(part)
    }

    private fun isFootnote(part: String) = YANDEX_PARA.containsMatchIn(part) || FOOTNOTE.containsMatchIn(part.trim())

    /** Собирает тексты и подписи узлов: «id: текст». */
    private fun collect(node: AccessibilityNodeInfo, out: MutableList<String>, depth: Int, limit: Int) {
        if (out.size >= limit || depth > 25) return
        val id = node.viewIdResourceName?.substringAfter(":id/")
        val text = node.text?.toString()?.trim()?.replace('\n', ' ')
        val desc = node.contentDescription?.toString()?.trim()?.replace('\n', ' ')
        if (!text.isNullOrEmpty()) out += (if (id != null) "$id: " else "") + text.take(120)
        if (!desc.isNullOrEmpty() && desc != text) out += (if (id != null) "$id " else "") + "desc: " + desc.take(120)
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collect(child, out, depth + 1, limit)
            if (out.size >= limit) return
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        ActivitySignal.accessibilityConnected = false
        super.onDestroy()
    }
}
