package top.yuxingyizhou.reader

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.net.Uri
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.*
import androidx.lifecycle.ViewModelProvider
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import org.junit.Assert.*
import org.junit.Test
import java.io.*
import java.nio.ByteBuffer
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

class BookFormatsTest {
    private val inst=InstrumentationRegistry.getInstrumentation()
    private val context=inst.targetContext
    private val device=UiDevice.getInstance(inst)
    private fun mobi(file:File,comic:Boolean){
        val body=if(comic)"<html><body><img recindex='2'><img recindex='1'></body></html>"
            else "<html><body><p>云岭来信</p>"+"<p>这是一册本机阅读测试。</p>".repeat(25)+"</body></html>"
        val raw=body.toByteArray()
        val payload=if(comic)raw else raw.toList().chunked(8).flatMap{listOf(it.size.toByte())+it}.toByteArray()
        val zero=ByteBuffer.allocate(272)
        zero.putShort(0,if(comic)1 else 2).putInt(4,raw.size).putShort(8,1).putShort(10,4096)
        zero.position(16);zero.put("MOBI".toByteArray())
        zero.putInt(20,232).putInt(28,65001).putInt(36,6).putInt(108,2)
        val items=mutableListOf(zero.array(),payload)
        if(comic)for(color in listOf(Color.BLUE,Color.GREEN)){
            val img=Bitmap.createBitmap(320,600,Bitmap.Config.ARGB_8888)
            img.eraseColor(color)
            items.add(ByteArrayOutputStream().apply{img.compress(Bitmap.CompressFormat.PNG,100,this)}.toByteArray())
        }
        val header=ByteBuffer.allocate(80+8*items.size)
        header.position(60);header.put("BOOKMOBI".toByteArray())
        header.putShort(76,items.size.toShort())
        var offset=header.capacity()
        items.forEachIndexed{i,bytes->header.putInt(78+i*8,offset);offset+=bytes.size}
        file.outputStream().use{out->out.write(header.array());items.forEach{out.write(it)}}
    }
    @Test fun importAndRead() {
        val folder=context.getExternalFilesDir(null)!!
        val pdf=File(folder,"山林笔记.pdf")
        val doc=PdfDocument()
        try {
            repeat(3){n->
                val page=doc.startPage(PdfDocument.PageInfo.Builder(350,600,n+1).create())
                page.canvas.drawText("Reader PDF "+(n+1),30f,75f,android.graphics.Paint().apply{textSize=26f})
                doc.finishPage(page)
            }
            pdf.outputStream().use{doc.writeTo(it)}
        } finally { doc.close() }
        val comic=File(folder,"海街日记.mobi")
        val text=File(folder,"云岭来信.mobi")
        mobi(comic,true);mobi(text,false)
        val epub=File(folder,"原生样书.epub")
        fixture(epub,"原生样书")
        val parsed=readMobi(comic)
        assertEquals(listOf(3,2),parsed.parts.map{it.image})
        assertEquals(Color.GREEN,parsed.bitmap(comic,3,400)!!.getPixel(1,1))
        assertEquals("云岭来信",readMobi(text).parts.first().text)
        assertTrue(validIsbn("978-0-306-40615-7"))
        assertFalse(validIsbn("9780306406158"))
        fun find(s:String)=requireNotNull(device.wait(Until.findObject(By.text(s)),15000)){s}
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            lateinit var model:ReaderViewModel
            activity.onActivity {model=ViewModelProvider(it)[ReaderViewModel::class.java]}
            runBlocking {withTimeout(10000){model.restoring.first{!it}}}
            activity.onActivity {model.device()}
            device.waitForIdle()
            val files=listOf(pdf,comic,text,epub)
            activity.onActivity {model.prepareBooks(files.map{Uri.fromFile(it)})}
            find("确认添加 4 本")
            device.takeScreenshot(File(folder,"import.png"))
            device.findObjects(By.text("补全资料")).first().click()
            find("采用并返回").click()
            find("确认添加 4 本").click()
            runBlocking {withTimeout(20000){model.drafts.first{it.isEmpty()}}}
            val records=runBlocking{model.store.shelf.files(DEVICE).first()}
            for((name,label) in listOf("山林笔记.pdf" to "第 1 页","海街日记.mobi" to "第 1 页","云岭来信.mobi" to "云岭来信")){
                val book=records.first{it.filename==name}.fileRecord()
                assertTrue(model.store.valid(book))
                runBlocking {model.store.shelf.savePosition(ReadingPosition(book.owner,book.id,book.hash,"{}",0.0,0L))}
                fun show(version:Int) = activity.onActivity { host->
                    val account=checkNotNull(model.session.value)
                    host.setContent { MaterialTheme { androidx.compose.runtime.key(book.hash,version) {
                        DocumentReader(model,account,ReadingSelection(book)){}
                    } } }
                }
                show(1)
                find(book.title)
                if(name==text.name)find("这是一册本机阅读测试。")
                else assertTrue(name,device.wait(Until.hasObject(By.desc(label)),10000))
                device.waitForIdle()
                Thread.sleep(400)
                device.takeScreenshot(File(folder,name+".png"))
                device.swipe(180,690,180,120,14)
                device.waitForIdle()
                runBlocking {withTimeout(5000){
                    while((model.store.shelf.position(book.owner,book.id,book.hash)?.progression?:0.0)<=0.0)kotlinx.coroutines.delay(100)
                }}
                val saved=runBlocking{model.store.shelf.position(book.owner,book.id,book.hash)!!}
                val index=org.json.JSONObject(saved.locator).getInt("index")
                show(2)
                device.waitForIdle()
                Thread.sleep(700)
                val item=if(name==text.name)"段" else "页"
                val total=when(name){pdf.name->3;comic.name->2;else->26}
                find((index+1).toString()+" / $total $item")
                assertTrue(runBlocking{model.store.shelf.position(book.owner,book.id,book.hash)!!.progression!!>0})
            }
            activity.onActivity {model.signOut()}
        }
    }
}
