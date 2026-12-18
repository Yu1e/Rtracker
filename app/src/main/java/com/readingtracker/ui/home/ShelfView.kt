package com.readingtracker.ui.home

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Path
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.readingtracker.R
import com.readingtracker.ui.RtColors
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Полка «книг за месяц». Готовые книги встают от правой стенки и добавляются слева.
 * Читаемые книги — призрачные, слева от готовых. Каждый раз по-новому: все стоят,
 * прислонившись друг к другу домино (первая — к книгам или к стенке), все лежат стопкой,
 * или часть стоит, часть лежит.
 * Рисуется в поле 96×64 dp, прижато к правому краю.
 */
class ShelfView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private val d = resources.displayMetrics.density
    private var bookIds: List<Long> = emptyList()
    private var ghosts = 0
    private var seed = System.nanoTime()

    private enum class Mode { LEAN, LIE, MIX }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val ghostPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.95f
        val tone = col(R.color.rt_ghost)
        color = if (com.readingtracker.ui.RtTheme.isGlass(context))
            RtColors.withAlpha(tone, if (RtColors.isNight(context)) 0.52f else 0.39f)
        else RtColors.withAlpha(tone, 0.84f)
    }
    private val ghostBand = Paint(ghostPaint).apply {
        alpha = (alpha * 0.73f).toInt()
        strokeWidth = 0.72f
    }

    /** ids готовых книг по порядку дочитывания (первая встанет у стенки); ghosts — сколько читается. */
    fun set(finishedIds: List<Long>, ghosts: Int) {
        this.bookIds = finishedIds
        this.ghosts = ghosts.coerceAtLeast(0)
        contentDescription = "книг за месяц: ${finishedIds.size}" + if (ghosts > 0) ", открыто: $ghosts" else ""
        invalidate()
    }

    /** Призраки встают по-новому. */
    fun reshuffle() { seed = System.nanoTime(); invalidate() }

    private fun mode(): Mode {
        val r = Random(seed)
        return if (ghosts >= 2) Mode.values()[r.nextInt(3)] else if (r.nextBoolean()) Mode.LEAN else Mode.LIE
    }

    // Домино — не больше трёх: четвёртый лёг бы почти плашмя, он ложится в стопку
    private fun leaning(): Int = when (mode()) {
        Mode.LEAN -> minOf(ghosts, 3)
        Mode.LIE -> 0
        Mode.MIX -> minOf(1 + Random(seed + 1).nextInt(ghosts - 1), 3)
    }

    /** Замер и отрисовка используют одни углы, размеры и случайные сдвиги. */
    private fun ghostSpace(small: Boolean): Float =
        if (ghosts == 0) 0f else -placeGhosts(null, 0f, 0f, small)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(resolveSize((96 * d).toInt(), widthMeasureSpec), resolveSize((64 * d).toInt(), heightMeasureSpec))
    }

    private fun col(id: Int) = RtColors.c(context, id)

    private enum class Pat { BANDS, FRAME, SLANT, DIAMOND, LABEL, ENDS }
    private val motif = Path()
    private val ornament = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private data class Spine(val w: Float, val h: Float, val tone: Int, val pat: Pat)

    /** У каждой книги свой корешок: толщина, высота, тон и рисунок выводятся из её номера. */
    private fun spineFor(id: Long, small: Boolean): Spine {
        val r = Random(id * 31 + 7)
        val w = if (small) 4.5f + 0.4f * r.nextInt(4) else 7.6f + 0.65f * r.nextInt(4)
        val h = if (small) 23f + r.nextInt(5) else 40f + r.nextInt(11)
        val tone = when (r.nextInt(5)) { 0, 1 -> R.color.rt_book_d; 2, 3 -> R.color.rt_book_m; else -> R.color.rt_book_l }
        return Spine(w, h, tone, Pat.entries[Math.floorMod(id, Pat.entries.size.toLong()).toInt()])
    }

    private fun drawSpine(canvas: Canvas, x: Float, base: Float, s: Spine, canvasScale: Float) {
        val y = base - s.h
        val tone = col(s.tone)
        val ink = col(R.color.rt_ink)
        val k = s.h / 46f
        val radius = s.w * 0.16f
        val bounds = RectF(x, y, x + s.w, base)
        fill.color = RtColors.mix(tone, col(R.color.rt_tile), 0.12f)
        canvas.drawRoundRect(bounds, radius, radius, fill)
        line.color = RtColors.mix(tone, ink, 0.50f)
        line.strokeWidth = 0.65f * k.coerceAtLeast(0.75f)
        canvas.drawRoundRect(bounds, radius, radius, line)
        // Узор задаём в долях высоты и ширины, чтобы сохранить пропорции на двух полках.
        val cx = x + s.w / 2f
        val mark = if (RtColors.luminance(tone) < 0.20) Color.WHITE else Color.BLACK
        fill.color = RtColors.mix(tone, mark, if (mark == Color.WHITE) 0.62f else 0.42f)
        ornament.color = fill.color
        ornament.strokeWidth = (0.90f * k).coerceAtLeast(0.65f)
        val half = s.w * 0.35f
        fun band(fraction: Float, weight: Float = 1f) {
            val yy = y + s.h * fraction
            val dh = ornament.strokeWidth * weight / 2f
            canvas.drawRect(cx - half, yy - dh, cx + half, yy + dh, fill)
        }
        fun pair(at: Float) { band(at - 0.033f); band(at + 0.033f) }
        fun diamond(at: Float) {
            val cy = y + s.h * at
            val r = s.w * 0.30f
            val ry = if (at == 0.5f) r * 1.15f else r * 0.63f
            motif.rewind()
            motif.moveTo(cx, cy - ry)
            motif.lineTo(cx + r, cy)
            motif.lineTo(cx, cy + ry)
            motif.lineTo(cx - r, cy)
            motif.close()
            canvas.drawPath(motif, fill)
        }
        val scaledWidth = s.w * canvasScale
        if (scaledWidth < 3.5f) {
            band(0.16f, 1.5f)
            band(0.84f, 1.5f)
            return
        }
        when (s.pat) {
            Pat.BANDS -> { pair(0.16f); pair(0.84f) }
            Pat.DIAMOND -> { band(0.15f); diamond(0.50f); band(0.85f) }
            Pat.FRAME -> {
                band(0.13f); band(0.87f)
                val w = s.w * 0.26f
                canvas.drawRoundRect(cx - w, y + s.h * 0.24f, cx + w, y + s.h * 0.76f,
                    w, w, ornament)
            }
            Pat.SLANT -> {
                band(0.16f); band(0.84f)
                val r = s.w * 0.23f
                for (i in -1..1) {
                    val yy = y + s.h * (0.5f + i * 0.14f)
                    canvas.drawLine(cx - r, yy - r, cx + r, yy + r, ornament)
                }
            }
            Pat.ENDS -> {
                diamond(0.13f); band(0.24f); band(0.76f); diamond(0.87f)
            }
            Pat.LABEL -> { band(0.13f); band(0.26f, 3f); pair(0.83f) }
        }
    }

    private fun drawGhost(canvas: Canvas, xr: Float, base: Float, w: Float, h: Float, angle: Float = 12f) {
        canvas.save()
        canvas.rotate(angle, xr, base)
        canvas.drawRoundRect(RectF(xr - w + 0.55f, base - h + 0.55f, xr - 0.55f, base - 0.55f), 1f, 1f, ghostPaint)
        canvas.drawLine(xr - w + 1.2f, base - h + h * 0.12f, xr - 1.2f, base - h + h * 0.12f, ghostBand)
        canvas.drawLine(xr - w + 1.2f, base - h * 0.2f, xr - 1.2f, base - h * 0.2f, ghostBand)
        canvas.restore()
    }

    /** Призрак, лежащий плашмя: правый край — xr, низ — base. */
    private fun drawLyingGhost(canvas: Canvas, xr: Float, base: Float, len: Float, th: Float) {
        canvas.drawRoundRect(RectF(xr - len + 0.55f, base - th + 0.55f, xr - 0.55f, base - 0.55f), 1f, 1f, ghostPaint)
        canvas.drawLine(xr - len + len * 0.12f, base - th + 1.2f, xr - len + len * 0.12f, base - 1.2f, ghostBand)
        canvas.drawLine(xr - len * 0.2f, base - th + 1.2f, xr - len * 0.2f, base - 1.2f, ghostBand)
    }

    /** Ставит призраков слева от x (край книг или стенка); возвращает новый левый край. */
    private fun placeGhosts(canvas: Canvas?, edge: Float, base: Float, small: Boolean): Float {
        val r = Random(seed + 7)
        val k = if (small) 0.6f else 1f
        if (ghosts > 4) return placeLongRow(ghosts, edge, k, r) { xr, w, h, angle ->
            if (canvas != null) drawGhost(canvas, xr, base, w, h, angle)
        }
        val lean = leaning()
        var left = edge
        // Стоят домино: первый прислоняется к книгам, следующий — к предыдущему
        val angles = floatArrayOf(12f, 25f, 38f)
        val heights = floatArrayOf(42f, 39f, 36f)
        val w = (if (small) 6.3f else 10.5f)
        var prev: Triple<Float, Float, Float>? = null  // ширина, правый нижний угол, наклон
        for (i in 0 until lean) {
            val h = heights[i] * (if (small) 0.58f else 1f)
            val a = angles[i]
            val xr = if (prev == null) {
                edge - 0.6f - h * sin(Math.toRadians(a.toDouble())).toFloat()
            } else {
                val (pw, ppx, pa) = prev
                val r1 = Math.toRadians(pa.toDouble()); val r2 = Math.toRadians(a.toDouble())
                val t = (h * cos(r2) - pw * sin(r1)) / cos(r1)
                (ppx - pw * cos(r1) + t * sin(r1) - h * sin(r2)).toFloat()
            }
            if (canvas != null) drawGhost(canvas, xr, base, w, h, a)
            left = xr - w * cos(Math.toRadians(a.toDouble())).toFloat()
            prev = Triple(w, xr, a)
        }
        // Лежат стопкой
        val lie = ghosts - lean
        if (lie > 0) {
            val right = (if (lean > 0) left - 1.5f else edge - 0.8f)
            var y = base
            var minLeft = right
            for (i in 0 until lie) {
                val len = (34f + r.nextFloat() * 6f) * k
                val th = (8.5f + r.nextFloat() * 1.5f) * k
                val xr = right - r.nextFloat() * 3f * k
                if (canvas != null) drawLyingGhost(canvas, xr, y, len, th)
                minLeft = minOf(minLeft, xr - len)
                y -= th + 0.4f
            }
            left = minLeft
        }
        return left
    }

    /** Ставит ряд книг от стенки влево; возвращает левый край ряда. */
    private fun row(canvas: Canvas, wall: Float, base: Float, ids: List<Long>, small: Boolean, withGhost: Boolean, canvasScale: Float = 1f): Float {
        var right = wall - 1.3f
        for (id in ids) {
            val s = spineFor(id, small)
            val x = right - s.w
            drawSpine(canvas, x, base, s, canvasScale)
            right = x - 1.2f
        }
        var left = right + 1.2f
        if (withGhost && ghosts > 0) {
            val edge = if (ids.isNotEmpty()) left else wall
            // Уменьшаем группу только если она одна шире полки.
            val space = ghostSpace(small)
            val limit = if (small) 62f else 86f
            if (space > limit) {
                val k = limit / space
                canvas.save()
                canvas.scale(k, if (ghosts > 4) kotlin.math.sqrt(k) else k, edge, base)
                placeGhosts(canvas, edge, base, small)
                canvas.restore()
                left = edge - limit
            } else {
                left = placeGhosts(canvas, edge, base, small)
            }
        }
        return left
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.save()
        val scale = minOf(d, width / 96f, height / 64f)
        canvas.translate(width - 96f * scale, height - 64f * scale)
        canvas.scale(scale, scale)
        val shelfColor = col(R.color.rt_shelf)
        val wall = 94f

        // Сколько влезает в один ряд
        fun rowWidth(ids: List<Long>, small: Boolean): Float =
            ids.sumOf { (spineFor(it, small).w + 1.2f).toDouble() }.toFloat() + ghostSpace(small)

        val oneRowFits = bookIds.isEmpty() || rowWidth(bookIds, false) <= 86f
        if (oneRowFits) {
            val left = row(canvas, wall, 61f, bookIds, false, true)
            line.color = shelfColor; line.strokeWidth = 2.5f; line.strokeCap = Paint.Cap.BUTT
            canvas.drawLine(minOf(left - 5f, 58f).coerceAtLeast(0f), 62f, 95.3f, 62f, line)
            line.strokeCap = Paint.Cap.ROUND
            canvas.drawLine(94.6f, 62f, 94.6f, 16f, line)
        } else {
            // Две полки: сначала заполняется верхняя, потом нижняя; призрачные — на верхней
            val top = mutableListOf<Long>()
            val topSpace = 62f - ghostSpace(true)
            var acc = 0f
            var i = 0
            while (i < bookIds.size) {
                val w = spineFor(bookIds[i], true).w + 1.2f
                if (acc + w > topSpace) break
                acc += w; top += bookIds[i]; i++
            }
            // При переходе на мелкий размер все книги могут поместиться сверху.
            // Не оставляем нижнюю полку пустой.
            if (top.size == bookIds.size && top.isNotEmpty()) top.removeAt(top.lastIndex)
            val bottom = bookIds.drop(top.size)
            row(canvas, wall, 29f, top, true, true)
            val widthNeeded = bottom.sumOf { (spineFor(it, true).w + 1.2f).toDouble() }.toFloat()
            val fit = 70f / widthNeeded.coerceAtLeast(70f)
            canvas.save()
            canvas.scale(fit, kotlin.math.sqrt(fit), wall, 61f)
            val bottomLeft = wall + (row(canvas, wall, 61f, bottom, true, false, fit) - wall) * fit
            canvas.restore()
            line.color = shelfColor; line.strokeWidth = 2.2f; line.strokeCap = Paint.Cap.BUTT
            canvas.drawLine(28f, 30f, 95.3f, 30f, line)
            canvas.drawLine(minOf(bottomLeft - 4f, 28f).coerceAtLeast(0f), 62f, 95.3f, 62f, line)
            line.strokeWidth = 2.5f; line.strokeCap = Paint.Cap.ROUND
            canvas.drawLine(94.6f, 62.5f, 94.6f, 1.5f, line)
        }
        canvas.restore()
    }
}


/** В длинном ряду крайняя книга опирается на соседнюю. Возвращает левый край ряда. */
internal inline fun placeLongRow(
    count: Int, edge: Float, k: Float, random: Random,
    draw: (right: Float, width: Float, height: Float, angle: Float) -> Unit
): Float {
    var right = edge - 1.1f * k
    for (i in 0 until count) {
        val w = (9f + 2.5f * random.nextFloat()) * k
        val h = (36f + 8f * random.nextFloat()) * k
        val angle = if (i == count - 1) 11f else 0f
        val xr = right - h * sin(Math.toRadians(angle.toDouble())).toFloat()
        draw(xr, w, h, angle)
        right = xr - w - 1.2f * k
    }
    return right + 1.2f * k
}
