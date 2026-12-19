package com.readingtracker.ui.home

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Shader
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.view.View
import com.readingtracker.R
import com.readingtracker.ui.Fonts
import com.readingtracker.ui.RtColors
import kotlin.random.Random

/**
 * Книги «сейчас читаю» стопкой (до трёх). Сверху — та, что читалась последней:
 * на ней автор, название и манжетка со временем, числом дней и процентом.
 * У каждой книги своё цветное ляссе; раскладка стопки и изгибы лент меняются при каждом открытии.
 * Всё рисуется в dp; одна книга — обложка 150×225 в точке (OX, OY).
 */
class BookCoverView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    data class Item(
        val id: Long,
        val author: String,
        val title: String,
        val palette: RibbonPalette,
        val pattern: RibbonPattern
    )

    private class Placed(
        val item: Item, val x: Float, val y: Float, val rot: Float, val s: Float,
        val coverRes: Int, val route: RibbonRoute
    )

    private val d = resources.displayMetrics.density

    private var items: List<Item> = emptyList()   // сверху стопки — первая
    private var emptyText: String = ""
    private var timeText: String = ""
    private var activeDays = 0
    /** Доля прочитанных страниц (0..1) или null, если страниц трекер не знает. */
    private var progress: Float? = null
    private var shuffleSeed: Long = System.nanoTime()
    private var placed: List<Placed> = emptyList()  // снизу вверх
    private var titleLayout: StaticLayout? = null
    private var authorLayout: StaticLayout? = null

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val authorPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 12f; typeface = Fonts.regular(context) }
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 19f; typeface = Fonts.semibold(context) }
    private val timePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 20f; typeface = Fonts.semibold(context) }

    private fun col(id: Int) = RtColors.c(context, id)

    fun setBooks(items: List<Item>, timeText: String, activeDays: Int, progress: Float? = null) {
        this.items = items.take(3)
        this.timeText = timeText
        this.activeDays = activeDays
        this.progress = progress?.coerceIn(0f, 1f)
        titleLayout = null
        authorLayout = null
        arrange()
        val top = this.items.firstOrNull()
        contentDescription = buildString {
            if (top != null) append(listOf(top.author, top.title, timeText).filter { it.isNotBlank() }.joinToString(", "))
            append(", дней чтения: $activeDays")
            this@BookCoverView.progress?.let { append(", прочитано: ${(it * 100).toInt()} %") }
            if (this@BookCoverView.items.size > 1) append(". Ещё читается: ${this@BookCoverView.items.size - 1}")
        }
        invalidate()
    }

    fun setEmpty(text: String) {
        items = emptyList()
        emptyText = text
        timeText = ""
        activeDays = 0
        progress = null
        titleLayout = null
        authorLayout = null
        placed = emptyList()
        contentDescription = text
        invalidate()
    }

    /** Новая раскладка стопки и новые изгибы лент. */
    fun reshuffle() {
        shuffleSeed = System.nanoTime()
        arrange()
        invalidate()
    }

    // ── Раскладка ─────────────────────────────────────────────────────────────

    private class Slot(val x: Float, val y: Float, val rot: Float, val s: Float, val kinds: List<TailKind>)
    private class Template(val under: List<Slot>, val top: Slot)

    private val templates = listOf(
        // Уступом: нижние выглядывают сверху справа и снизу слева
        Template(
            listOf(Slot(30f, 0f, 4f, 0.84f, listOf(TailKind.UP)), Slot(0f, 40f, -3f, 0.80f, listOf(TailKind.DOWN))),
            Slot(14f, 22f, 0f, 0.82f, listOf(TailKind.DOWN, TailKind.UP, TailKind.SIDE))
        ),
        // Башня: поворот в разные стороны открывает уголки сверху и снизу
        Template(
            listOf(Slot(-1f, 19f, -7.5f, 0.89f, listOf(TailKind.UP)), Slot(25f, 7f, 6.8f, 0.87f, listOf(TailKind.UP, TailKind.SIDE))),
            Slot(12f, 20f, 0f, 0.82f, listOf(TailKind.DOWN, TailKind.SIDE))
        ),
        // Развал: нижние разъехались в стороны
        Template(
            listOf(Slot(40f, 26f, 8f, 0.80f, listOf(TailKind.DOWN)), Slot(-4f, 10f, -5f, 0.84f, listOf(TailKind.UP))),
            Slot(12f, 18f, 1f, 0.82f, listOf(TailKind.DOWN, TailKind.UP))
        )
    )

    private val underCovers = listOf(R.color.rt_cover2, R.color.rt_cover3, R.color.rt_cover4)

    private fun arrange() {
        val rnd = Random(shuffleSeed)
        val n = items.size
        if (n == 0) { placed = emptyList(); return }
        if (n == 1) {
            placed = listOf(Placed(items[0], 0f, 0f, 0f, 1f, R.color.rt_cover, RibbonRoute.random(rnd, TailKind.DOWN)))
            return
        }
        val t = templates[rnd.nextInt(templates.size)]
        val under = if (n == 3) t.under else listOf(t.under[rnd.nextInt(t.under.size)])
        val slots = under + t.top
        fun j(a: Float) = (rnd.nextFloat() * 2 - 1) * a
        // Хвосты: у каждой книги свой вид из доступных; все одинаковые — только если иначе нельзя
        val kinds = slots.map { it.kinds[rnd.nextInt(it.kinds.size)] }.toMutableList()
        if (kinds.distinct().size == 1) {
            val i = slots.indexOfFirst { s -> s.kinds.any { it != kinds[0] } }
            if (i >= 0) kinds[i] = slots[i].kinds.first { it != kinds[0] }
        }
        val covers = underCovers.shuffled(rnd)
        // items: первая — сверху; slots: снизу вверх
        val order = items.reversed()
        placed = slots.mapIndexed { i, s ->
            val isTop = i == slots.size - 1
            // Оставляем место для выступающих уголков даже при крайнем смещении.
            var x = (s.x + j(3f)).coerceIn(-2f, 38f)
            var y = s.y + j(3f)
            val rot = s.rot + (if (isTop) j(0.8f) else j(1.5f))
            val route = RibbonRoute.random(rnd, kinds[i])
            // Если бахрома заходит на соседний вид, сдвигаем книгу вместе с лентой.
            val tip = route.tail.last()
            val end = floatArrayOf(tip.x, tip.y)
            Matrix(projection).apply {
                preTranslate(x, y)
                preRotate(rot)
                preScale(s.s, s.s)
                mapPoints(end)
            }
            val margin = 10f
            x -= (OX + end[0] + margin - W).coerceAtLeast(0f)
            y += (margin - OY - end[1]).coerceAtLeast(0f)
            Placed(order[i], x, y, rot, s.s,
                if (isTop) R.color.rt_cover else covers[i % covers.size], route)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(resolveSize((W * d).toInt(), widthMeasureSpec), resolveSize((H * d).toInt(), heightMeasureSpec))
    }

    /** Переносим текст в пределах обложки. Сначала пробуем обычный кегль,
     * уменьшаем только при нехватке места. Не заходим под манжетку. */
    private fun fitText(text: String, paint: TextPaint, size: Int, minimum: Int,
                        available: Int, spacing: Float): StaticLayout {
        val width = 118
        val words = text.split(Regex("\\s+"))
        fun layout(lines: Int) = StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, spacing)
            .setIncludePad(false)
            .setMaxLines(lines)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()
        for (pt in size downTo minimum) {
            paint.textSize = pt.toFloat()
            if (pt > minimum && words.any { paint.measureText(it) > width }) continue
            val result = layout(12)
            if (result.height <= available) return result
            if (pt == minimum) {
                val count = (1..result.lineCount).lastOrNull { result.getLineBottom(it - 1) <= available }
                return layout(count ?: 1)
            }
        }
        error("Нет подходящего кегля")
    }

    private fun buildTitle(text: String, hasBook: Boolean, available: Int): StaticLayout {
        titlePaint.color = col(if (hasBook) R.color.rt_ink else R.color.rt_ink2)
        titlePaint.typeface = if (hasBook) Fonts.semibold(context) else Fonts.regular(context)
        return fitText(text, titlePaint, 19, 12, available, 1.10f)
    }

    // Одинаковая перспектива для всей стопки, включая ляссе и манжетку.
    private val projection = Matrix().apply {
        setPolyToPoly(
            floatArrayOf(0f, 0f, 160f, 0f, 160f, 235f, 0f, 235f), 0,
            floatArrayOf(-2f, 3f, 162f, 0f, 156f, 233f, 3f, 236f), 0, 4
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.save()
        canvas.scale(d, d)
        canvas.translate(OX, OY)
        canvas.concat(projection)
        if (placed.isEmpty()) {
            drawBook(canvas, null, R.color.rt_cover, null, true)
        } else {
            for ((i, p) in placed.withIndex()) {
                canvas.save()
                canvas.translate(p.x, p.y)
                canvas.rotate(p.rot)
                canvas.scale(p.s, p.s)
                drawBook(canvas, p.item, p.coverRes, p.route, i == placed.size - 1)
                canvas.restore()
            }
        }
        canvas.restore()
    }

    // Верхний обрез в плане. Один контур соединяет крышки внутренними краями
    // с дугой корешка. Тёмный просвет отделяет отстав от бумажного блока.
    private val well = Path().apply {
        moveTo(0f, -1.45f)
        cubicTo(-3.3f, -2.05f, -3.3f, -8.95f, 0f, -9.55f)
        lineTo(5f, -9.55f)
        lineTo(5f, -1.45f)
        close()
    }
    private val pageBlock = Path().apply {
        moveTo(1.35f, -1.55f)
        cubicTo(-0.95f, -2.4f, -0.95f, -8.6f, 1.35f, -9.45f)
        lineTo(146.1f, -9.45f)
        lineTo(146.1f, -1.55f)
        close()
    }
    private val binding = Path().apply {
        moveTo(147f, 0f)
        lineTo(0.5f, 0f)
        quadTo(0f, 0f, 0f, -0.5f)
        lineTo(0f, -1.05f)
        cubicTo(-3.9f, -1.6f, -3.9f, -9.4f, 0f, -9.95f)
        lineTo(0f, -10.5f)
        quadTo(0f, -11f, 0.5f, -11f)
        lineTo(146.5f, -11f)
        quadTo(148.5f, -11f, 148.5f, -9.55f)
        lineTo(0.95f, -9.55f)
        lineTo(0.95f, -8.92f)
        cubicTo(-2.68f, -8.65f, -2.68f, -2.35f, 0.95f, -2.08f)
        lineTo(0.95f, -1.45f)
        lineTo(148.5f, -1.45f)
        quadTo(148.5f, 0f, 147f, 0f)
        close()
    }
    private val frontCover = Path().apply {
        addRoundRect(RectF(0.75f, 0.75f, 149.25f, 224.25f),
            floatArrayOf(1.15f, 1.15f, 3f, 3f, 3f, 3f, 1.15f, 1.15f), Path.Direction.CW)
    }
    private val joint = Path().apply {
        moveTo(0.25f, -0.92f)
        lineTo(2.5f, -0.45f)
        lineTo(2.5f, 4f)
        lineTo(0.25f, 4f)
        close()
    }
    private val spineShade = LinearGradient(
        1f, 0f, 10f, 0f, intArrayOf(0x220C092E, 0x06FFFFFF, 0x100C092E),
        null, Shader.TileMode.CLAMP
    )
    private val pageSide = Path().apply {
        moveTo(PAGE_RIGHT, INSET)
        lineTo(PAGE_RIGHT + DEPTH_X, INSET - DEPTH_Y)
        lineTo(PAGE_RIGHT + DEPTH_X, PAGE_BOTTOM - DEPTH_Y)
        lineTo(PAGE_RIGHT, PAGE_BOTTOM)
        close()
    }

    private fun drawHead(canvas: Canvas, board: Int) {
        val ink = col(R.color.rt_cover_stroke)
        val paper = col(R.color.rt_pages)
        fun shape(path: Path, color: Int, width: Float) {
            fill.color = color
            canvas.drawPath(path, fill)
            stroke.strokeWidth = width
            stroke.color = ink
            stroke.strokeJoin = Paint.Join.ROUND
            canvas.drawPath(path, stroke)
        }
        fill.color = RtColors.mix(ink, paper, 0.22f)
        canvas.drawPath(well, fill)
        shape(pageBlock, paper, 0.48f)
        stroke.color = col(R.color.rt_page_line)
        stroke.strokeWidth = 0.42f
        for (i in 1..4) {
            val t = i / 5f
            val y = -1.55f - 7.9f * t
            canvas.drawLine(0.05f + 3.8f * (t - 0.5f) * (t - 0.5f), y, 146.1f, y, stroke)
        }
        shape(binding, RtColors.mix(board, ink, 0.12f), 0.47f)
    }

    private fun drawBook(canvas: Canvas, item: Item?, coverRes: Int, route: RibbonRoute?, isTop: Boolean) {
        val edge = col(R.color.rt_cover_stroke)
        val paper = col(R.color.rt_pages)
        val board = col(coverRes)
        fill.color = RtColors.mix(board, edge, 0.12f)
        stroke.color = edge
        stroke.strokeWidth = 1f
        canvas.drawRoundRect(8.7f, -6.8f, 157.5f, 216.75f, 3f, 3f, fill)
        canvas.drawRoundRect(8.7f, -6.8f, 157.5f, 216.75f, 3f, 3f, stroke)

        // Крышки выступают за прямоугольный обрез страниц.
        fill.color = RtColors.mix(paper, edge, 0.10f)
        canvas.drawPath(pageSide, fill)
        stroke.strokeWidth = 0.85f
        canvas.drawPath(pageSide, stroke)
        stroke.color = col(R.color.rt_page_line)
        stroke.strokeWidth = 0.43f
        for (i in 1..4) {
            val x = PAGE_RIGHT + i * DEPTH_X / 5f
            val dy = i * DEPTH_Y / 5f
            canvas.drawLine(x, INSET - dy, x, PAGE_BOTTOM - dy, stroke)
        }
        fill.color = edge
        canvas.drawPath(joint, fill)
        canvas.save()
        canvas.translate(0.75f, 0.75f)
        canvas.skew(-DEPTH_X / DEPTH_Y, 0f)
        canvas.scale(1f, DEPTH_Y / 11f)
        drawHead(canvas, board)
        canvas.restore()

        // Ляссе: под обложкой сверху, между страницами снизу, сверху или сбоку
        if (item != null && route != null) RibbonPainter(item.palette, item.pattern).draw(canvas, route)

        // Обложка
        val coverColor = RtColors.withAlpha(board, 1f)
        fill.color = coverColor; canvas.drawPath(frontCover, fill)
        stroke.color = col(R.color.rt_cover_stroke); stroke.strokeWidth = 1.5f
        canvas.drawPath(frontCover, stroke)
        fill.color = if (coverRes == R.color.rt_cover) col(R.color.rt_cover_hinge)
            else RtColors.withAlpha(if (RtColors.luminance(coverColor) < 0.25) Color.WHITE else Color.BLACK, 0.16f)
        canvas.drawRect(10f, 1.5f, 11f, 223.5f, fill)
        fill.shader = spineShade
        canvas.drawRect(1.5f, 1.5f, 10f, 223.5f, fill)
        fill.shader = null

        if (!isTop) return

        // Автор и название
        var y = 14f
        val author = item?.author ?: ""
        if (author.isNotBlank()) {
            authorPaint.color = col(R.color.rt_ink2)
            val lines = authorLayout ?: fitText(author, authorPaint, 12, 10, 48, 1f)
                .also { authorLayout = it }
            canvas.save(); canvas.translate(20f, y); lines.draw(canvas); canvas.restore()
            y += lines.height + 5f
        }
        val tl = titleLayout ?: buildTitle(item?.title ?: emptyText, item != null, (135f - y).toInt()).also { titleLayout = it }
        canvas.save(); canvas.translate(20f, y)
        val scale = minOf(1f, (135f - y) / tl.height.coerceAtLeast(1))
        canvas.scale(scale, scale)
        tl.draw(canvas); canvas.restore()

        if (item != null) drawBand(canvas)
    }

    /** Манжетка: узкая бумажная полоса, края загнуты под обложку, слева чуть отстаёт. */
    private fun drawBand(canvas: Canvas) {
        val top = 138f; val bottom = 202f
        fill.color = col(R.color.rt_band_shadow)
        canvas.drawRect(-2.5f, bottom, 150.5f, bottom + 1.5f, fill)
        fill.color = col(R.color.rt_band)
        canvas.drawRect(-2.5f, top, 150.5f, bottom, fill)
        stroke.color = col(R.color.rt_band_stroke); stroke.strokeWidth = 1f; stroke.strokeJoin = Paint.Join.MITER
        canvas.drawRect(-2f, top + 0.5f, 150.5f, bottom - 0.5f, stroke)
        // Загиб справа
        val fold = Path().apply {
            moveTo(150.5f, top); lineTo(152.4f, top - 1.7f); lineTo(152.4f, bottom - 1.7f); lineTo(150.5f, bottom); close()
        }
        fill.color = col(R.color.rt_band_fold); canvas.drawPath(fold, fill)
        stroke.strokeWidth = 0.8f; canvas.drawPath(fold, stroke)

        // Линейки, время, шкала дней
        val left = 20f; val right = 140f
        fill.color = col(R.color.rt_band_rule)
        canvas.drawRect(left, top + 7.5f, right, top + 8.5f, fill)
        canvas.drawRect(left, bottom - 8.5f, right, bottom - 7.5f, fill)
        timePaint.color = col(R.color.rt_band_text)
        val line = Paint(timePaint).apply { textAlign = Paint.Align.CENTER }
        fun centered(t: String, y: Float, size: Float) {
            line.textSize = size
            line.textSize *= minOf(1f, (right - left) / line.measureText(t).coerceAtLeast(1f))
            canvas.drawText(t, (left + right) / 2f, y, line)
        }
        centered(timeText, top + 29f, 19f)
        val days = when {
            activeDays % 100 in 11..14 -> "дней"
            activeDays % 10 == 1 -> "день"
            activeDays % 10 in 2..4 -> "дня"
            else -> "дней"
        }
        centered("$activeDays $days" + (progress?.let { "  ·  ${(it * 100).toInt()} %" } ?: ""), top + 49f, 14f)
    }

    companion object {
        private const val DEPTH_X = 8.2f
        private const val DEPTH_Y = 7.6f
        private const val INSET = 2.7f
        private const val PAGE_RIGHT = 150f - INSET
        private const val PAGE_BOTTOM = 225f - INSET

        /** Сдвиг стопки внутри вида: слева запас под торец корешка, сверху — под арки и хвосты ляссе. */
        const val OX = 6f
        const val OY = 30f
        const val W = 176f
        const val H = 292f
    }
}
