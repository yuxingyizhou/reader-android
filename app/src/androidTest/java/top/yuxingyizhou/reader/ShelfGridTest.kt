package top.yuxingyizhou.reader

import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.*
import androidx.compose.ui.unit.dp
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import androidx.activity.compose.setContent
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.*
import java.io.File
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class ShelfGridTest {
    @Test fun delayedCoverKeepsTitleInPlace() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(inst)
        val image = Bitmap.createBitmap(350,100,Bitmap.Config.ARGB_8888)
        val cover = mutableStateOf<Bitmap?>(null)
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            activity.onActivity { host ->
                host.setContent {
                    MaterialTheme {
                        Column(Modifier.systemBarsPadding().width(100.dp)) {
                            GridCoverImage(cover.value,"占位","book.epub",133.dp)
                            Text("位置检查")
                        }
                    }
                }
            }
            fun position() = requireNotNull(device.wait(Until.findObject(By.text("位置检查")),5000)).visibleBounds.top
            val before = position()
            val badgeTop = device.findObject(By.text("EPUB")).visibleBounds.top
            assertTrue(device.hasObject(By.text("占位")))
            activity.onActivity { cover.value=image }
            assertTrue(device.wait(Until.gone(By.text("占位")),5000))
            assertEquals(before,position())
            assertEquals(badgeTop, device.findObject(By.text("EPUB")).visibleBounds.top)
        }
    }

    @Test fun shelf() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val device = UiDevice.getInstance(inst)
        val owner = "test-grid"
        val folder = File(context.noBackupFilesDir, "reader-epub/" +
            MessageDigest.getInstance("SHA-256").digest(owner.toByteArray()).joinToString("") { "%02x".format(it) })
        folder.mkdirs()
        val titles = listOf("另一个国度","TinyML：基于微控制器的机器学习","发明日本","远方的山","时间简史","日暮时分","海与星辰","山林笔记","宇宙的诞生")
        val books = List(100) { index ->
            val id = index.toString()
            val title = titles.getOrNull(index) ?: "图书 "+index
            val hash = id.padStart(64,'0')
            if(index<9 && index!=5) {
                val h = listOf(420,390,450,160,710,420,435,414,390)[index]
                val image = Bitmap.createBitmap(300,h,Bitmap.Config.ARGB_8888)
                Canvas(image).apply {
                    drawColor(listOf(0xff285cad,0xfffdfdfc,0xffd3cebe,0xff7e9a89,0xffac4335,0xff939684,0xff26435c,0xffc2d1ba,0xff41436c)[index].toInt())
                    drawText(title.take(5),22f,98f,Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        textSize=41f
                        color=if(index in listOf(1,2,7)) android.graphics.Color.BLACK else android.graphics.Color.WHITE
                    })
                }
                File(folder,hash+".jpg").outputStream().use { image.compress(Bitmap.CompressFormat.JPEG,95,it) }
                image.recycle()
            }
            val book = OfflineBook(owner,id,null,null,hash,"sample.epub",title,
                if(index==1) "" else "作者 "+index,true,null,null,null,null,false)
            HomeBook(DisplayBook(null,listOf(book)),null,if(index==2) .4 else null,null,100L-index)
        }
        lateinit var grid: androidx.compose.foundation.lazy.grid.LazyGridState
        var opened=""
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            activity.onActivity { host ->
                val api=ReaderApi()
                val store=ReaderStore(context)
                host.setContent {
                    val scope=rememberCoroutineScope()
                    val favorites=remember { RssController(api,scope) {} }
                    var downloaded by remember { mutableStateOf(false) }
                    var order by remember { mutableStateOf(BookOrder.ADDED) }
                    MaterialTheme(lightColorScheme(surface=Color(0xfff7f4ea),primary=Color(0xff425e50),
                        secondaryContainer=Color(0xffdce6d8),onSurfaceVariant=Color(0xff525e56))) {
                        Surface(Modifier.systemBarsPadding()) {
                            grid=rememberLazyGridState()
                            Bookshelf(ShelfSection.BOOKS,{},books,downloaded,{downloaded=it},order,{order=it},
                                grid,rememberLazyListState(),RssState(),favorites,false,store,api,{},{},{}) {opened=it.title}
                        }
                    }
                }
            }
            fun find(name:String)=requireNotNull(device.wait(Until.findObject(By.text(name)),5000)) { name }
            find(titles[0])
            device.waitForIdle()
            Thread.sleep(600)
            inst.runOnMainSync {
                val first = grid.layoutInfo.visibleItemsInfo.filter { it.row==0 }
                val expected = InstrumentationRegistry.getArguments().getString("columns")?.toInt()
                if (expected!=null) assertEquals(expected,first.size)
                assertEquals(1,first.map { it.offset.y }.distinct().size)
                assertTrue(first.zipWithNext().all { (a,b) -> a.offset.x+a.size.width < b.offset.x })
            }
            device.takeScreenshot(File(context.getExternalFilesDir(null),"shelf.png"))
            find(titles[0]).click()
            inst.waitForIdleSync()
            assertEquals(titles[0],opened)
            find("离线下载").click()
            find("本机图书")
            find("最近添加 ▾").click()
            find("书名").click()
            find("书名 ▾")
            device.swipe(device.displayWidth/2,device.displayHeight*4/5,device.displayWidth/2,device.displayHeight/3,20)
            device.waitForIdle()
            assertTrue(device.wait(Until.hasObject(By.desc("更多书架操作")),5000))
            inst.runOnMainSync { assertTrue(grid.firstVisibleItemIndex>0 || grid.firstVisibleItemScrollOffset>0) }
        }
    }
}
