package top.yuxingyizhou.reader

import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class ServerTest {
    @Test fun isolatedDockerLogin() {
        val args = androidx.test.platform.app.InstrumentationRegistry.getArguments()
        val password = args.getString("fixturePassword")
        org.junit.Assume.assumeTrue(password != null)
        val server = discover("http://10.0.2.2:17849")
        val api = ReaderApi(server = server)
        api.signIn("admin@outlook.com", checkNotNull(password))
        val account = checkNotNull(api.session())
        assertEquals("admin@outlook.com", account.email)
        assertTrue(api.cookies().isNotEmpty())
        assertTrue(api.shelf(account.id, 1).items.isEmpty())
        assertTrue(api.recentReading().isEmpty())
        api.readingDays()
        assertEquals(0, (api.json("/api/series") as org.json.JSONObject).getJSONArray("items").length())
        val ctx=androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val first=LocalLibrary(ctx,java.util.UUID.randomUUID().toString())
        val second=LocalLibrary(ctx,java.util.UUID.randomUUID().toString())
        val key="pdf:"+digest("sample")
        first.save(key,org.json.JSONObject().put("position",2).put("complete",false).put("pageOffset",.65))
        first.exchange(api)
        second.exchange(api)
        assertEquals(.65,checkNotNull(second.get(key)).getDouble("pageOffset"),.001)
        first.save(key,org.json.JSONObject().put("position",3).put("complete",false))
        second.save(key,org.json.JSONObject().put("position",4).put("complete",false))
        first.exchange(api)
        second.exchange(api)
        assertEquals(1,second.conflicts.value)
        assertEquals(4,checkNotNull(second.get(key)).getInt("position"))
        val url="https://example.org/rss.xml"
        val source=RssSource(digest(url),"Sample",url,"Reading",true)
        first.rss.store(source)
        val article=first.rss.parse("<rss><channel><item><title>Test</title><guid>42</guid><link>https://example.org/42</link><description>Text</description></item></channel></rss>",url).articles.single()
        val entry=RssEntry(source.id,source.title,article)
        first.save("entry:"+entry.key,article.json())
        first.rss.change(entry,true,true)
        first.syncLibrary(api)
        val old="source:"+digest("legacy")
        second.put(old,org.json.JSONObject().put("title","Legacy"))
        second.put("source:"+source.id,org.json.JSONObject().put("title","Wrong"))
        second.syncLibrary(api)
        assertTrue(second.get(old)==null && second.get("_held:"+old)!=null)
        assertEquals("Sample",second.rss.sources().single().title)
        assertEquals("Reading",second.rss.sources().single().group)
        val webSource=RssApi(api).sources().single()
        val fromWeb=api.json("/api/library/rss/sources/"+webSource.id,query=mapOf("article" to "42")) as org.json.JSONObject
        assertEquals("Text",fromWeb.getJSONObject("article").getJSONObject("content").getString("value"))
        assertEquals("Text",second.rss.detail(entry).article.body?.value)
        assertTrue(second.rss.mark(entry).starred)
        second.rss.change(entry,false,false)
        second.syncLibrary(api)
        first.syncLibrary(api)
        assertFalse(first.rss.mark(entry).starred)
        val testFile=java.io.File(ctx.cacheDir,"sync-test.epub")
        fixture(testFile)
        val store=ReaderStore(ctx)
        val imported=kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
            store.import(account,android.net.Uri.fromFile(testFile),testFile.name,api)
        }
        assertEquals(imported.id,api.importEpub(imported,testFile).getString("uploadId"))
        assertEquals(1,api.shelf(account.id,1).items.size)
        assertTrue(runCatching {api.importEpub(imported.copy(hash="a".repeat(64)),testFile)}.isFailure)
        assertEquals(1,api.shelf(account.id,1).items.size)
        val bid=checkNotNull(imported.bookId)
        val hash=imported.hash
        val scope=bid+":"+hash
        val uuid=java.util.UUID.randomUUID().toString()
        val point=org.json.JSONObject().put("bookId",bid).put("hash",hash).put("sectionHref","chapter.xhtml")
        first.syncLibrary(api)
        first.save("epub:"+digest(scope),org.json.JSONObject(point.toString()).put("progress",0.35).put("index",0))
        first.save("bookmark:"+digest(scope+":"+uuid),point.put("id",uuid).put("cfi","epubcfi(/6/2!/4/2:0)").put("excerpt","Hello").put("sectionLabel","Title"))
        val noteId=java.util.UUID.randomUUID().toString()
        first.save("annotation:"+digest(scope+":"+noteId),org.json.JSONObject().put("bookId",bid).put("hash",hash).put("id",noteId)
            .put("sectionHref","chapter.xhtml").put("sectionIndex",0).put("cfi","epubcfi(/6/2!/4/2:0)")
            .put("quote","Test").put("prefix","").put("suffix","").put("mark","none").put("color","yellow").put("note","My note"))
        val keyBook="book:"+checkNotNull(imported.entryId)
        first.save(keyBook,org.json.JSONObject().put("title","Updated").put("author","Reader").put("intro","Notes").put("category","Test").put("tags",org.json.JSONArray().put("Sample")))
        first.syncLibrary(api)
        second.syncLibrary(api)
        assertEquals("Updated",second.get(keyBook)?.getString("title"))
        assertEquals("Test",second.get(keyBook)?.getString("category"))
        assertEquals("My note",second.list("annotation:").single().getString("note"))
        assertEquals("Hello",second.list("bookmark:").single().getString("excerpt"))
        assertEquals(.35,api.recentReading().single().progress,.001)
        val book=api.shelf(account.id,1).items.single()
        assertEquals("Updated",book.title)
        val version=api.versions(bid,1).items.single()
        assertEquals(hash,version.hash)
        val downloaded=java.io.File(ctx.cacheDir,"sync-downloaded.epub")
        assertEquals(hash,kotlinx.coroutines.runBlocking {api.download(version,downloaded){}})
        assertTrue(downloaded.readBytes().contentEquals(testFile.readBytes()))
        api.signOut()
        assertNull(api.session())
    }

    @Test fun strictOriginsAndSeparateInstances() {
        assertEquals("https://reader.example", canonicalServer("Reader.Example/"))
        assertEquals("http://192.168.1.2:17840", canonicalServer("http://192.168.1.2:17840"))
        assertEquals("http://8.8.8.8:8000", canonicalServer("http://8.8.8.8:8000"))
        for (bad in listOf("http://reader.example:80", "https://user@host", "https://host/path",
            "http://192.168.1.1:0", "http://01.2.3.4:80", "http://999.1.2.3:81", "https://host?token=x")) {
            assertTrue(bad, runCatching { canonicalServer(bad) }.isFailure)
        }
        val a = Server("https://reader.example", "a")
        assertNotEquals(a.owner("u"), a.copy(instance = "b").owner("u"))
        assertNotEquals(a.owner("u"), a.copy(origin = "https://other.example").owner("u"))
    }

    @Test fun cookiesNeverCrossPortsSchemesOrHosts() {
        val origin = "http://192.168.0.2:17840".toHttpUrl()
        val jar = AccountCookies(emptyList(), origin)
        val cookie = Cookie.Builder().name("session").value("abc").httpOnly().hostOnlyDomain(origin.host).build()
        jar.saveFromResponse(origin, listOf(cookie))
        assertEquals(listOf(cookie), jar.loadForRequest(origin))
        assertTrue(jar.loadForRequest(origin.newBuilder().port(81).build()).isEmpty())
        assertTrue(jar.loadForRequest(origin.newBuilder().host("192.168.0.3").build()).isEmpty())
        val tls = origin.newBuilder().scheme("https").build()
        assertTrue(jar.loadForRequest(tls).isEmpty())
        val secure = AccountCookies(emptyList(), tls)
        secure.saveFromResponse(tls, listOf(cookie))
        assertTrue(secure.snapshot().isEmpty())
    }
}
