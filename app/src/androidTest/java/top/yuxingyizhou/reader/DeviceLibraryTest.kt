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
    @Test fun compressedHistoryAndSafeEviction() {
        val db=LocalLibrary(ctx,owner)
        val text="<p>夜读 · 文章与标点 😀</p>".repeat(3000)
        val article=JSONObject().put("title","测试").put("content",JSONObject().put("format","html").put("value",text))
        fun key(i:Int)="entry:feed:$i"
        val sql=db.writableDatabase
        for(i in 1..6) {
            val row=JSONObject(packArticle(key(i),article)).put("_cachedAt",1)
            sql.execSQL("INSERT INTO records(k,v,rev,dirty,remote) VALUES (?,?,?,?,?)",
                arrayOf(key(i),row.toString(),i,if(i==2)1 else 0,if(i==3)"{}" else null))
        }
        db.put("rss:"+digest("feed:4"),JSONObject().put("starred",true))
        db.put("star:feed:4",JSONObject().put("article",article))
        db.save("rss:"+digest("feed:5"),JSONObject().put("starred",false))
        sql.execSQL("UPDATE records SET v=? WHERE k=?",arrayOf(article.toString(),key(6)))
        assertEquals(1,db.maintainCache())
        assertNull(db.get(key(1)))
        for(i in 2..6)assertEquals(text,db.get(key(i))!!.getJSONObject("content").getString("value"))
        assertEquals(1,db.maintainCache(true))
        assertEquals(4,db.cacheStats().total)
        assertEquals(2,db.cacheStats().pending)
        assertEquals(text,db.get("star:feed:4")!!.getJSONObject("article").getJSONObject("content").getString("value"))
        db.shutdown()
        db.close()
    }

    @Test fun cleanedArticleStaysHiddenOnLocalRefresh() {
        val db=LocalLibrary(ctx,owner)
        val url="https://news.example.org/feed"
        val id=digest(url)
        val source="source:$id"
        db.put(source,JSONObject().put("id",id).put("title","Feed").put("url",url))
        val rss=LocalRss(db,transport {
            "<rss><channel><title>Feed</title><item><title>Old</title><guid>11</guid></item></channel></rss>"
        })
        val key="entry:$id:"+rss.feed(url,true,null).articles.single().id
        db.writableDatabase.execSQL("UPDATE records SET dirty=0,rev=1 WHERE k=?", arrayOf(key))
        val api=ReaderApi(transport=transport { req ->
            val input=JSONObject(Buffer().apply { req.body!!.writeTo(this) }.readUtf8())
            if(input.has("directory")) return@transport JSONObject().put("members",JSONArray().put(JSONObject().put("key",source))).toString()
            assertTrue(input.getBoolean("rssCleanup"))
            val change=JSONObject().put("key",key).put("rev",2).put("value",JSONObject().put("deleted",true))
            JSONObject().put("results",JSONArray()).put("changes",JSONArray().put(change)).put("blocked",JSONArray())
                .put("more",false).put("cursor",2).put("archive",0).put("subscriptions","test").toString()
        })
        db.syncLibrary(api)
        assertNull(db.get(key))
        assertTrue(rss.feed(url,true,null).articles.isEmpty())
        db.shutdown()
        db.close()
    }

    @Test fun syncFullBodyAfterConflictAndRestore() {
        val db=LocalLibrary(ctx,owner)
        val url="https://feed.example.org/rss"
        val id=digest(url)
        val source="source:$id"
        val key="entry:$id:"+digest("item")
        val full="中文正文".repeat(5000)
        val article=JSONObject().put("title","测试").put("url",url).put("content",JSONObject().put("value",full))
        db.put(source,JSONObject().put("id",id).put("title","测试").put("url",url))
        db.save(key,article)
        var rev=1
        val api=ReaderApi(transport=transport { req ->
            val input=JSONObject(Buffer().apply { req.body!!.writeTo(this) }.readUtf8())
            if(input.has("directory")) return@transport JSONObject().put("members",JSONArray().put(JSONObject().put("key",source))).toString()
            val updates=input.getJSONArray("updates")
            val results=JSONArray()
            val changes=JSONArray()
            val entry=JSONObject().put("key",key)
            if(updates.length()>0){
                val edit=updates.getJSONObject(0)
                assertFalse(edit.toString().contains("_gzip"))
                assertEquals(full,edit.getJSONObject("value").getJSONObject("content").getString("value"))
                val accepted=edit.getInt("rev")==rev
                if(accepted)rev++
                results.put(entry.put("rev",rev).put("accepted",accepted).put("value",if(accepted)article else JSONObject().put("title","摘要")))
            } else if(input.getLong("cursor")==0L)changes.put(entry.put("rev",rev).put("value",article))
            JSONObject().put("results",results).put("changes",changes).put("blocked",JSONArray()).put("more",false)
                .put("cursor",rev).put("archive",0).put("subscriptions","test").toString()
        })
        assertEquals(0,db.syncLibrary(api))
        assertEquals(2,rev)
        assertEquals(1,db.maintainCache(true))
        db.put("_restoreArticles",JSONObject().put("id","restore"))
        db.syncLibrary(api)
        assertEquals(full,db.get(key)!!.getJSONObject("content").getString("value"))
        db.shutdown()
        db.close()
    }

    @Test fun sampleStorage() {
        val file=java.io.File(ctx.cacheDir,"rss-size.xml")
        if(!file.exists())return
        val db=LocalLibrary(ctx,owner)
        val items=db.rss.parse(file.readText(),"https://simonwillison.net/atom/everything/").articles
        var raw=0
        var packed=0
        items.forEach {
            val row=it.json()
            raw+=row.toString().toByteArray().size
            val stored=packArticle("entry:test",row)
            packed+=stored.toByteArray().size
            assertEquals(it,decodeArticle(unpackArticle(JSONObject(stored))))
        }
        android.util.Log.i("ReaderRssSize","articles=${items.size} raw=$raw packed=$packed")
        db.shutdown()
        db.close()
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
