package com.readingtracker
import android.app.Application
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo as Node
import android.view.accessibility.AccessibilityWindowInfo as Win
import android.widget.*
import android.os.Looper
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import java.time.Duration
import com.readingtracker.service.*
import com.readingtracker.overlay.SvetEditor
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.Config
import org.robolectric.Shadows.shadowOf
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[31],application=Application::class,manifest=Config.NONE)
class SvetUiTest {
    private val pkg="ru.rsl.svetApp"
    private val text="Начало. Нужные слова. Конец."
    private val svc by lazy {Robolectric.buildService(ReaderAccessibilityService::class.java).create().get()}
    private fun node(t:String="", id:String?=null, web:Boolean=false, left:Int=0)=Node.obtain().apply {
        packageName=pkg
        className=if (web) "android.webkit.WebView" else "android.view.View"
        text=t
        isVisibleToUser=true
        if(id!=null) viewIdResourceName="$pkg:id/$id"
        setBoundsInScreen(Rect(left,0,left+320,400))
    }
    private fun book(vararg webs:Node, number:Int=185):SvetPage? {
        QuoteCatcher.names=mapOf(pkg to "Свет")
        val root=node()
        for (c in webs.toList()+listOf(node(number.toString(),"current_page_text"),node("289","total_pages_text"))) shadowOf(root).addChild(c)
        val win=Win.obtain()
        shadowOf(win).apply {setType(Win.TYPE_APPLICATION);setId(8);setRoot(root);setActive(true)}
        shadowOf(svc).setWindows(listOf(win))
        return SvetReader(svc,pkg).read()
    }
    private fun active()=node("Название",web=true).also {shadowOf(it).addChild(node(text))}
    @Test fun oneWeb(){assertEquals(text,book(active())?.body)}
    @Test fun emptyFirstWeb(){assertEquals(text,book(node("Название",web=true),active())?.body)}
    @Test fun sliverOfPreviousWeb(){
        val prev=node("Название",web=true,left=-318)
        shadowOf(prev).addChild(node("Посторонний абзац.",left=-318))
        assertEquals(text,book(prev,active())?.body)
    }
    private fun editor()=SvetEditor(svc,text,null,0,0,0,0)
    @Test fun untouchedContextIsNotAQuote(){assertEquals("",editor().selected)}
    @Test fun reverseThenButtons(){
        val e=editor()
        e.field.setSelection(text.indexOf(" Конец"),8)
        assertEquals("Нужные слова.",e.selected)
        ((e.controls.getChildAt(0) as LinearLayout).getChildAt(3) as TextView).performClick()
        assertEquals("слова.",e.selected)
        ((e.controls.getChildAt(1) as LinearLayout).getChildAt(4) as TextView).performClick()
        assertEquals("слова. Конец.",e.selected)
    }

    @Test fun selectionIdentifiesChapterWhenBothAreOnScreen() {
        val prev=node("Название",web=true)
        shadowOf(prev).addChild(node("Посторонний абзац."))
        book(prev,active())
        val reader=SvetReader(svc,pkg)
        val frame=reader.capture(SvetSelection.from(text,text.indexOf(" Конец"),8))!!
        assertEquals(text,frame.page.body)
        assertEquals("Нужные слова.",frame.page.body.substring(frame.range!!))
        reader.session(frame.page)
        assertEquals(frame.page,reader.read())
    }

    @Test fun toolbarWithoutRootDoesNotHideTheBook() {
        book(active())
        val toolbar=Win.obtain()
        shadowOf(toolbar).apply { setType(Win.TYPE_APPLICATION); setId(10) }
        shadowOf(svc).setWindows(listOf(toolbar)+svc.windows)
        assertEquals(text,SvetReader(svc,pkg).read()?.body)
    }

    @Test fun foreignActiveWindowBlocksReading() {
        book(active())
        val other=Win.obtain()
        val root=node().apply { packageName="launcher" }
        shadowOf(other).apply { setType(Win.TYPE_APPLICATION); setId(10); setRoot(root); setActive(true) }
        shadowOf(svc).setWindows(listOf(other)+svc.windows)
        assertNull(SvetReader(svc,pkg).read())
    }

    @Test fun otherReadersKeepTheirTextSources() {
        val longText="Видимый текст достаточно длинного абзаца в читалке."
        for (reader in listOf("ЛитРес","Яндекс Книги","AlReader","браузер")) {
            QuoteCatcher.names=mapOf("other" to reader)
            val root=if (reader=="ЛитРес") node(id="text1").apply { contentDescription=longText }
                else node(longText)
            assertEquals(listOf(longText),QuoteCatcher.visibleText(svc,"other",listOf(root)))
        }
    }

    @Test fun dispatchOneSwipeAndKeepWindowTouchable() {
        val page=book(active())!!
        val reader=SvetReader(svc,pkg)
        shadowOf(svc).setCanDispatchGestures(true)
        val e=SvetEditor(svc,text,reader.session(page),0,0,0,0,8 until text.length)
        val wm=svc.getSystemService(WindowManager::class.java)
        val holder=LinearLayout(svc).apply {
            orientation=LinearLayout.VERTICAL
            addView(e.field)
            addView(e.controls)
        }
        val params=LayoutParams(-1,-2,LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            LayoutParams.FLAG_NOT_TOUCH_MODAL,android.graphics.PixelFormat.TRANSLUCENT)
        wm.addView(holder,params)
        try {
            val main=shadowOf(Looper.getMainLooper())
            main.idle()
            val button=(e.controls.getChildAt(2) as LinearLayout).getChildAt(1)
            button.performClick()
            button.performClick()
            main.idleFor(Duration.ofMillis(240))
            assertEquals(1,shadowOf(svc).gesturesDispatched.size)
            val next=node("Название",web=true)
            shadowOf(next).addChild(node("Продолжение."))
            book(next,number=186)
            main.idleFor(Duration.ofSeconds(1))
            assertFalse(e.busy)
            assertEquals("Нужные слова. Конец.\n\nПродолжение.",e.selected)
            assertEquals(0,(holder.layoutParams as LayoutParams).flags and LayoutParams.FLAG_NOT_TOUCHABLE)
        } finally {
            wm.removeViewImmediate(holder)
        }
    }
}
