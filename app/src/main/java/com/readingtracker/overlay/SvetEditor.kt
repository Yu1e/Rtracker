package com.readingtracker.overlay

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.widget.doOnTextChanged
import androidx.core.view.doOnPreDraw
import com.readingtracker.diag.ScoutLog
import com.readingtracker.service.SvetPages
import com.readingtracker.service.SvetQuote
import com.readingtracker.service.SvetQuote.Step
import kotlinx.coroutines.*

/** Поле хранит контекст. Сохраняется только подсвеченный отрезок. */
internal class SvetEditor(private val ctx: Context, initial: String, private val pages: SvetPages?,
                          ink: Int, private val muted: Int, private val accent: Int, private val line: Int, range: IntRange? = null) {
    private val d = ctx.resources.displayMetrics.density
    private fun px(n: Int) = (d*n).toInt()
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var model = SvetQuote(initial).apply {
        if (range == null) select(0,0) else select(range.first,range.last+1)
    }
    val selected get() = model.selected
    var busy = false
        private set
    private var internalChange = true
    private val shade = BackgroundColorSpan((accent and 0xffffff) or 0x38000000)
    private val buttons = mutableMapOf<Step,TextView>()
    private val status = TextView(ctx).apply { textSize = 12f; setTextColor(muted) }
    val controls = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private fun outline() = GradientDrawable().apply { cornerRadius = 10*d; setStroke(px(1),line) }

    val field: EditText = object : EditText(ctx) {
        override fun onSelectionChanged(a: Int, b: Int) {
            super.onSelectionChanged(a,b)
            if (!internalChange && !busy && a >= 0 && b >= 0 && length() == model.text.length) {
                if (a == b) model.placeCursor(a) else model.select(a,b)
                paintRange()
            }
        }
    }.apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        gravity = Gravity.TOP or Gravity.START
        setTextColor(ink)
        textSize = 15f
        setPadding(px(10),px(8),px(10),px(8))
        background = outline()
        isVerticalScrollBarEnabled = true
        setHeight((resources.displayMetrics.heightPixels * .34f).toInt().coerceAtLeast(px(116)))
        setText(initial)
        setSelection(model.start)
        doOnTextChanged { value, at, before, added ->
            if (!internalChange) {
                model.edit(value.toString(),at,before,added)
                paintRange()
            }
        }
        setOnTouchListener { v,event ->
            v.parent.requestDisallowInterceptTouchEvent(event.actionMasked != MotionEvent.ACTION_UP &&
                event.actionMasked != MotionEvent.ACTION_CANCEL && (v.canScrollVertically(-1) || v.canScrollVertically(1)))
            false
        }
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) { scope.cancel() }
        })
    }

    private fun chip(title: String, text: String, op: Step) = TextView(ctx).apply {
        this.text = text
        contentDescription = listOf(title,text).filter { it.isNotBlank() }.joinToString(", ")
        gravity = Gravity.CENTER
        textSize = 13f
        setTextColor(accent)
        minHeight = px(40)
        setPadding(px(2),px(4),px(2),px(4))
        background = outline()
        isFocusable = true
        setOnClickListener { if (isEnabled) step(op) }
        buttons[op] = this
    }

    init {
        fun row(title: String, vararg ops: Pair<String,Step>) {
            val r = LinearLayout(ctx).apply { gravity = Gravity.CENTER_VERTICAL }
            r.addView(TextView(ctx).apply {
                text = title
                textSize = 12f
                setTextColor(muted)
                minWidth = kotlin.math.ceil(paint.measureText("начало")).toInt()
            })
            for ((label,op) in ops) r.addView(chip(title,label,op),
                LinearLayout.LayoutParams(0,-2,1f).apply { marginStart = px(4) })
            controls.addView(r,LinearLayout.LayoutParams(-1,-2).apply { topMargin = px(6) })
        }
        row("начало", "+ фраза" to Step.EARLIER_SENTENCE, "+ слово" to Step.EARLIER_WORD,
            "− слово" to Step.DROP_FIRST_WORD, "− фраза" to Step.DROP_FIRST_SENTENCE)
        row("конец", "− фраза" to Step.DROP_LAST_SENTENCE, "− слово" to Step.DROP_LAST_WORD,
            "+ слово" to Step.LATER_WORD, "+ фраза" to Step.LATER_SENTENCE)
        val bottom = LinearLayout(ctx).apply { gravity = Gravity.CENTER_VERTICAL }
        bottom.addView(status,LinearLayout.LayoutParams(0,-2,1f).apply { marginEnd = px(6) })
        bottom.addView(chip("","+ страница",Step.PAGE),LinearLayout.LayoutParams(px(112),-2))
        controls.addView(bottom,LinearLayout.LayoutParams(-1,-2).apply { topMargin = px(6); bottomMargin = px(6) })
        internalChange = false
        paintRange()
        if (model.start > 0) reveal(model.start)
    }

    private fun paintRange(message: String? = null) {
        val t = field.text
        t.removeSpan(shade)
        if (model.start < model.end) t.setSpan(shade,model.start,model.end,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        status.text = message ?: when {
            busy -> "Листаю…"
            selected.isEmpty() -> "Выдели текст цитаты"
            else -> "Выделено знаков — " + selected.length
        }
        buttons.forEach { (op,v) ->
            v.isEnabled = !busy && model.available(op) && (!model.needsPage(op) || pages?.canMove(op.left) == true)
            v.alpha = if (v.isEnabled) 1f else .36f
        }
    }

    fun mark() {
        val a = minOf(field.selectionStart,field.selectionEnd)
        val b = maxOf(field.selectionStart,field.selectionEnd)
        if (a < 0 || a == b) {
            com.readingtracker.ui.quotes.QuoteTools.mark(field)
            return
        }
        // При вставке первой пары знаков Android сдвигает ручное выделение вправо.
        internalChange = true
        try { com.readingtracker.ui.quotes.QuoteTools.mark(field) }
        finally { internalChange = false }
        model = SvetQuote(field.text.toString())
        model.select(a,b+4)
        paintRange()
    }

    fun replace(text: String, cursor: Int) {
        model = SvetQuote(text)
        render(cursor)
    }

    private fun render(offset: Int) {
        internalChange = true
        if (model.text != field.text.toString()) field.setText(model.text)
        field.setSelection(offset)
        internalChange = false
        paintRange()
        reveal(offset)
    }

    private fun reveal(offset: Int) {
        field.doOnPreDraw {
            val layout = field.layout ?: return@doOnPreDraw
            if (!field.isAttachedToWindow || field.selectionEnd != offset) return@doOnPreDraw
            val h = field.height - field.compoundPaddingTop - field.compoundPaddingBottom
            val top = layout.getLineTop(layout.getLineForOffset(offset))
            val y = (top - h/2).coerceIn(0,(layout.height-h).coerceAtLeast(0))
            field.scrollTo(0,y)
            val lineTop = top + field.compoundPaddingTop
            field.requestRectangleOnScreen(android.graphics.Rect(0,lineTop,field.width,lineTop+field.lineHeight),true)
        }
    }

    private fun step(op: Step) {
        if (busy) return
        fun log(message: String) {
            runCatching { ScoutLog.append(ctx,"[цитата] Свет: $op, $message, границы ${model.start}–${model.end} из ${model.text.length}") }
        }
        ctx.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(field.windowToken,0)
        if (!model.needsPage(op)) {
            model.move(op)
            log("изменено")
            render(if (op.left) model.start else model.end)
            return
        }
        val source = pages ?: return
        busy = true
        field.isEnabled = false
        paintRange()
        scope.launch {
            val ok = try { source.append(op.left,field.rootView) { model.extend(op,it) } }
                catch (ex: CancellationException) { throw ex }
                catch (ex: Exception) { log(ex.javaClass.simpleName); false }
            busy = false
            field.isEnabled = true
            log(if (ok) "добавлено" else "не добавлено")
            if (ok) render(when {
                op == Step.PAGE -> model.text.length
                op.left -> model.start
                else -> model.end
            })
            else paintRange("Не удалось добавить страницу. Повтори попытку")
        }
    }
}
