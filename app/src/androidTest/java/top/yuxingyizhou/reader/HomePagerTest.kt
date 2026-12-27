package top.yuxingyizhou.reader

import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class HomePagerTest {
    @Test fun settledSelectionAndStableControls() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(inst)
        val store = ReaderStore(inst.targetContext)
        val owner = UUID.randomUUID().toString()
        val calls = AtomicInteger()
        val opened = AtomicInteger(-1)
        val api = ReaderApi(transport = OkHttpClient.Builder().addInterceptor { chain ->
            calls.incrementAndGet()
            Thread.sleep(300)
            val image = Bitmap.createBitmap(250,350,Bitmap.Config.ARGB_8888)
            image.eraseColor(if (chain.request().url.encodedPath.endsWith("1")) 0xFF225077.toInt() else 0xFFAD6048.toInt())
            val bytes = ByteArrayOutputStream()
            image.compress(Bitmap.CompressFormat.PNG,100,bytes)
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200)
                .message("OK").body(bytes.toByteArray().toResponseBody()).build()
        })
        val books = listOf("短篇","这是一本很长很长的书名用于验证换行不会改变按钮位置以及滚动高度","另一册").mapIndexed { i, title ->
            val shelf = ShelfBook(owner,"$i","$i",title,if(i==1) "很长的作者名字".repeat(8) else "",
                null,"/api/test/$i",null,"")
            HomeBook(DisplayBook(shelf, emptyList()), null, .25, 1, 1)
        }
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            activity.onActivity { host ->
                host.setContent {
                    MaterialTheme {
                        Surface(Modifier.systemBarsPadding()) {
                            ReaderHome(books, api, store, 3, 0, false, false,
                                loadActivity = { Thread.sleep(500); emptyMap() }, settings = {}, showShelf = {},
                                open = { book, resume -> if (resume) opened.set(books.indexOf(book)) })
                        }
                    }
                }
            }
            fun button() = requireNotNull(device.wait(Until.findObject(By.text("继续阅读")),5000)).visibleBounds
            val before = button()
            fun cover(title: String) = requireNotNull(device.wait(Until.findObject(By.desc(title)),5000)).visibleBounds
            val first = cover("短篇")
            cover(books[1].display.title)
            assertEquals(2, calls.get())
            assertEquals(before, button())
            fun settled(index: Int) {
                val deadline = android.os.SystemClock.uptimeMillis() + 4000
                val title = books[index].display.title
                while (android.os.SystemClock.uptimeMillis() < deadline) {
                    if (device.hasObject(By.text(title)) &&
                        kotlin.math.abs(device.displayWidth/2 - cover(title).centerX()) <= 2) return
                    android.os.SystemClock.sleep(60)
                }
                fail("Did not settle on $index")
            }
            val x = device.displayWidth / 2
            val y = first.centerY()
            // One swipe travels 82% of a page even when the carousel is capped on tablets.
            val drag = first.width() * 41 / 100
            device.swipe(x + drag, y, x - drag, y, 65)
            settled(1)
            device.takeScreenshot(java.io.File(inst.targetContext.filesDir,"home.png"))
            assertTrue("x=$x first=$first second=${cover(books[1].display.title)}", kotlin.math.abs(x - cover(books[1].display.title).centerX()) <= 2)
            assertEquals(before, button())
            device.click(before.centerX(), before.centerY())
            device.waitForIdle()
            assertEquals(1, opened.get())
            device.swipe(x - drag, y, x + drag, y, 10)
            settled(0)
            assertTrue("reverse x=$x actual=${cover("短篇")}", kotlin.math.abs(x - cover("短篇").centerX()) <= 2)
            assertEquals(before, button())
            // Drag beyond a single cover, then reverse back.
            val wide = minOf(x - 8, first.width() * 86 / 100)
            device.swipe(x+wide,y,x-wide,y,65)
            settled(2)
            device.swipe(x-wide,y,x+wide,y,65)
            settled(0)
            repeat(3) {
                device.swipe(x+drag,y,x-drag,y,10)
                settled(1)
                device.swipe(x-drag,y,x+drag,y,10)
                settled(0)
            }
            assertEquals(before, button())
            assertEquals(3, calls.get())
        }
    }
}
