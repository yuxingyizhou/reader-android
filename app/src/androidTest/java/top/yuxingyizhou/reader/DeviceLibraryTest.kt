package top.yuxingyizhou.reader

import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.*
import androidx.test.core.app.ActivityScenario
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class DeviceLibraryTest {
    private val test = InstrumentationRegistry.getInstrumentation()
    private val ctx = test.targetContext
    private val owner = UUID.randomUUID().toString()
    private fun transport(handle: (Request)->String) = OkHttpClient.Builder().addInterceptor { chain ->
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("OK").code(200)
            .body(handle(chain.request()).toResponseBody()).build()
    }
    @Test fun localEntryWithoutServer() {
        val prefs = ctx.getSharedPreferences("reader-site",0)
        val ui=UiDevice.getInstance(test)
        fun tap(s: String) { checkNotNull(ui.wait(Until.findObject(By.text(s)),8000)) { s }.click() }
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                tap("仅在本机使用 · 无需登录")
                tap("专栏")
                tap("OpenList")
                tap("关闭")
                tap("订阅")
                tap("管理")
                tap("返回")
                it.recreate()
                assertTrue(ui.wait(Until.hasObject(By.text("专栏")),8000))
            }
        } finally { prefs.edit().remove("device").commit() }
    }
    @Test fun feedsAndStarsSurviveRestart() {
        if (InstrumentationRegistry.getArguments().getString("samples")=="1") {
            val tmp=LocalLibrary(ctx,owner+"samples")
            val sample=tmp.rss.parse(java.io.File(ctx.cacheDir,"test080.xml").readText(),"https://simonwillison.net/atom/everything/")
            val result=tmp.rss.opml(java.io.File(ctx.cacheDir,"test080.opml").readText(),true,true)
            assertTrue(sample.articles.count { it.body!=null }>=2)
            assertTrue(result.valid>0)
            android.util.Log.i("ReaderSample","articles="+sample.articles.size+" bodies="+sample.articles.count { it.body!=null }+" sources="+result.valid+" skipped="+result.skipped+" invalid="+result.invalid+" groups="+result.groups)
        }
        val url="https://news.example.org/feed"
        val db=LocalLibrary(ctx,owner)
        val rss=LocalRss(db,transport {
            assertEquals(url,it.url.toString())
            assertNull(it.header("Cookie"))
            """<rss><channel><title>示例</title><item><title>第一篇</title><guid>11</guid>
                <description><![CDATA[<p>正文</p>]]></description></item></channel></rss>"""
        })
        val text="""<opml><body><outline text="科技"><outline text="来源" xmlUrl="$url"/><outline text="重复" xmlUrl="$url"/></outline></body></opml>"""
        val preview=rss.opml(text,true,true)
        assertEquals(1,preview.valid)
        assertEquals(1,preview.skipped)
        assertEquals("科技",rss.sources().single().group)
        assertEquals(1,rss.opml(rss.export(),true,false).skipped)
        val page=rss.feed(url,true,null)
        assertEquals("正文",page.articles.single().summary)
        val ref=RssEntry(rss.sources().single().id,"来源",page.articles.single())
        rss.change(ref,true,true)
        db.close()
        LocalLibrary(ctx,owner).use {
            assertEquals(ref.key,it.rss.saved(1).first.single().key)
            assertTrue(it.rss.mark(ref).read)
            assertTrue(it.rss.detail(ref).article.body!!.value.contains("正文"))
            assertEquals(ref.article.id,it.rss.feed(url,false,null).articles.single().id)
            it.rss.change(ref,false,false)
            assertTrue(it.rss.saved(1).first.isEmpty())
        }
        assertTrue(LocalLibrary(ctx,owner+"b").rss.sources().isEmpty())
        val atom=rss.parse("""<feed><title>Atom</title><entry><id>22</id><title>新文章</title><link href="/post"/><content>内容</content></entry></feed>""",url)
        assertEquals("https://news.example.org/post",atom.articles.single().url)
    }
    @Test fun directCatalogAndMediaProgress() {
        val db=LocalLibrary(ctx,owner)
        val client=SeriesDirect(ctx,owner)
        val series=LocalSeries(db,client,transport { request ->
            assertEquals("PROPFIND",request.method)
            assertEquals("1",request.header("Depth"))
            assertTrue(request.header("Authorization")!!.startsWith("Basic "))
            assertEquals("/dav/lesson/",request.url.encodedPath)
            "<D:multistatus xmlns:D='DAV:'>" + listOf("006.pdf","006.mp3","007.pdf","007a.pdf","007b.mp3").joinToString("") {
                "<D:response><D:href>/dav/lesson/$it</D:href><D:propstat><D:prop><D:getcontentlength>21</D:getcontentlength><D:getetag>&quot;x&quot;</D:getetag></D:prop></D:propstat></D:response>"
            } + "</D:multistatus>"
        })
        val pasted=series.root("https://example.org/dav/%E4%B8%87+A%20B/","/")
        assertEquals("/万+A B",series.folder(pasted))
        assertEquals(pasted,series.root("example.org","/万+A B"))
        assertTrue(runCatching { series.root("https://example.org/dav/%2e%2e/","/") }.isFailure)
        series.scan(series.root("example.org","/lesson"),"person","sample")
        val id=series.list(false).items.single().id
        val chapters=series.detail(id).chapters
        assertEquals(4,chapters.size)
        val chapter=chapters.first()
        assertTrue(client.hasCredential(chapter.pdf!!.direct!!))
        series.save(chapter.pdf!!,SeriesProgress(1.0,false,0,.7))
        series.save(chapter.audio!!,SeriesProgress(54.0,false,0))
        series.scan(series.root("mirror.example.org","/lesson"),"person","sample",id)
        assertEquals(1,series.catalogs().size)
        assertEquals("mirror.example.org",series.detail(id).chapters.first().pdf!!.direct!!.url.host)
        assertEquals("https://example.org/dav/lesson/",series.catalogs().single().getString("base"))
        val restored=LocalSeries(LocalLibrary(ctx,owner),client).detail(id).chapters.first()
        assertEquals(.7,restored.pdf!!.progress.pageOffset)
        assertEquals(54.0,restored.audio!!.progress.position,0.0)
    }
    @Test fun syncOnlySendsProgressAndHandlesConflict() {
        val db=LocalLibrary(ctx,owner)
        val key="audio:"+digest("lesson")
        db.put("catalog:local",JSONObject().put("url","private.example"))
        db.save(key,JSONObject().put("position",14).put("complete",false))
        val api=ReaderApi(transport=transport {
            assertEquals("/api/local/progress",it.url.encodedPath)
            val data=Buffer().also { buffer -> it.body!!.writeTo(buffer) }.readUtf8()
            assertFalse(data.contains("private.example"))
            val change=JSONObject(data).getJSONArray("updates").getJSONObject(0)
            assertEquals(key,change.getString("key"))
            """{"cursor":1,"more":false,"results":[{"key":"$key","rev":1,"value":{"position":35,"complete":false},"accepted":false}],"changes":[]}"""
        })
        db.exchange(api)
        assertEquals(1,db.conflicts.value)
        assertEquals(14,db.get(key)!!.getInt("position"))
    }
}
