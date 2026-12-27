package com.readingtracker
import android.app.Application
import android.app.Activity
import android.os.Looper
import android.widget.*
import androidx.room.Room
import com.readingtracker.service.*
import com.readingtracker.overlay.SvetEditor
import com.readingtracker.data.*
import com.readingtracker.ui.quotes.QuoteTools
import com.readingtracker.export.Exporter
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.Config
import org.robolectric.Shadows.shadowOf
import kotlinx.coroutines.runBlocking

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[31],application=Application::class,manifest=Config.NONE)
class SvetEditorTest {
    private val first="Лишнее. Нужные слова."
    private val ctx by lazy {Robolectric.buildActivity(Activity::class.java).setup().get()}
    private fun tap(e:SvetEditor,row:Int,col:Int) {
        val b=(e.controls.getChildAt(row) as LinearLayout).getChildAt(col)
        assertTrue(b.isEnabled)
        assertTrue(b.performClick())
        shadowOf(Looper.getMainLooper()).idle()
    }
    private fun editor(content:String=first,range:IntRange?=null,pages:SvetPages?=null): SvetEditor {
        val e=SvetEditor(ctx,content,pages,0,0,0,0,range)
        val root=LinearLayout(ctx).apply {orientation=LinearLayout.VERTICAL; addView(e.field); addView(e.controls)}
        ctx.setContentView(root)
        shadowOf(Looper.getMainLooper()).idle()
        return e
    }
    @Test fun startFromReaderThenUseButtons() {
        val e=editor(range=8..13)
        assertEquals("Нужные",e.selected)
        tap(e,1,3)
        assertEquals("Нужные слова.",e.selected)
        tap(e,0,1)
        assertEquals(first,e.selected)
        tap(e,0,4)
        assertEquals("Нужные слова.",e.selected)
        tap(e,1,2)
        assertEquals("Нужные",e.selected)
    }
    @Test fun turnTwiceAndLookAtEitherEnd() {
        var current=SvetPage(5,"Книга",185,289,first)
        val pager=SvetPager(current,{current},{},{})
        val pages=SvetPages(pager) { page,_,_ ->
            current=page.copy(number=page.number+1,body=("Строка "+page.number+". ").repeat(50)+"Хвост.")
            true
        }
        val e=editor(range=8 until first.length,pages=pages)
        tap(e,2,1)
        tap(e,2,1)
        assertTrue(e.selected.startsWith("Нужные слова."))
        assertEquals(187,current.number)
        assertTrue(e.selected.contains("Строка 186."))
        e.field.viewTreeObserver.dispatchOnPreDraw()
        assertTrue("scroll ${e.field.scrollY}",e.field.scrollY>0)
        tap(e,0,3)
        e.field.viewTreeObserver.dispatchOnPreDraw()
        assertEquals(0,e.field.scrollY)
        assertTrue(e.selected.startsWith("слова."))
    }
    @Test fun storeOnlyReverseSelectionWithMetadata() {
        val e=editor()
        e.field.setSelection(first.length,8)
        val chosen=e.selected
        val db=Room.inMemoryDatabaseBuilder(ctx,AppDatabase::class.java).allowMainThreadQueries().build()
        runBlocking {
            val book=Book(title="Книга", author="Автор",appName="Свет",appPackage="ru.rsl.svetApp")
            val id=db.bookDao().insertBook(book)
            assertTrue(QuoteTools.store(db,Quote(bookId=id,text=chosen,tags="звери|чтение",createdAt=1234),null))
            val saved=db.quoteDao().forBook(id).single()
            assertEquals("Нужные слова.",saved.text)
            assertEquals(1234L,saved.createdAt)
            assertEquals("Нужные слова.\n#звери #чтение\n",Exporter.quotesText(listOf(saved)))
        }
        db.close()
    }
}
