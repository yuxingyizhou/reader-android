package top.yuxingyizhou.reader

import androidx.activity.compose.setContent
import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.Cookie
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class OfflineReadingTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)

    @Test
    fun reopensTheSameChapterOfflineAndIsolatesAccounts() = runBlocking(Dispatchers.IO) {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        assertEquals("Instrumentation requires airplane mode", null, connectivity.activeNetwork)
        val store = ReaderStore(context)
        val fixtureId = UUID.randomUUID()
        val alice = Account("offline-alice-$fixtureId", "alice@example.invalid", System.currentTimeMillis() + 600_000)
        val bob = alice.copy(id = "offline-bob-$fixtureId", email = "bob@example.invalid")
        val cookie = Cookie.Builder().name("__Secure-better-auth.session_token").value("offline-fixture")
            .hostOnlyDomain("reader.invalid").secure().httpOnly().path("/").build()
        val site = Server(ORIGIN, fixtureId.toString())
        val settings = context.getSharedPreferences("reader-site", 0)
        settings.edit().putString("origin", site.origin).putString("instance", site.instance).commit()
        val source = File(context.cacheDir, "reader-offline-fixture.epub")
        val second = File(context.cacheDir, "reader-offline-second.epub")
        fixture(source)
        try {
            store.vault.save(alice, listOf(cookie), site)
            assertEquals(alice, store.vault.read(site)?.first)
            val book = store.import(alice, Uri.fromFile(source), "offline-fixture.epub")
            assertEquals("Reader 离线验收", book.title)
            assertEquals("Reader 测试", book.author)
            assertTrue(store.valid(book))
            store.path(book).writeText("broken")
            assertFalse(store.valid(book))
            store.import(alice, Uri.fromFile(source), "offline-fixture.epub")
            assertTrue(store.valid(book))
            assertEquals(book.id, store.import(alice, Uri.fromFile(source), "offline-fixture.epub").id)
            assertTrue(store.shelf.files(bob.id).first().isEmpty())
            assertNotEquals(store.path(book), store.path(book.copy(owner = bob.id)))

            ActivityScenario.launch(MainActivity::class.java).use {
                tap("打开书架")
                tap("Reader 离线验收")
                tap("编辑本机资料")
                device.wait(Until.findObject(By.clazz("android.widget.EditText")), 5000).setText("本机离线验收")
                tap("保存")
                await { store.shelf.file(alice.id, book.id)?.title == "本机离线验收" }
                tap("阅读")
                fun verifyPage(atStart: Boolean) {
                    android.os.SystemClock.sleep(850)
                    val result = java.util.concurrent.CompletableFuture<Boolean>()
                    it.onActivity { host ->
                        val web = checkNotNull(findBookWebView(host.window.decorView))
                        web.evaluateJavascript("Math.abs(scrollX - Math.round(scrollX / innerWidth) * innerWidth) < 2 && (Math.abs(scrollX) < 2) === " + atStart) { aligned ->
                            result.complete(aligned == "true")
                        }
                    }
                    assertTrue("Anchor jump should align with the full page", result.get(5, java.util.concurrent.TimeUnit.SECONDS))
                }
                if (InstrumentationRegistry.getArguments().getString("readerVisual")=="1") {
                    assertTrue(device.wait(Until.hasObject(By.text("查看脚注")), 6000))
                    val down=android.os.SystemClock.uptimeMillis()
                    fun touch(action: Int,x: Float,y: Float) {
                        val event=android.view.MotionEvent.obtain(down,android.os.SystemClock.uptimeMillis(),action,
                            device.displayWidth*x,device.displayHeight*y,0)
                        instrumentation.sendPointerSync(event)
                        event.recycle()
                    }
                    touch(0,.96f,.75f)
                    touch(2,.84f,.73f)
                    touch(2,.32f,.64f)
                    image("reader-corner.png")
                    touch(2,.92f,.75f)
                    touch(1,.92f,.75f)
                    verifyPage(true)
                }
                tap("查看脚注")
                assertTrue(device.wait(Until.hasObject(By.text("返回正文")), 6000))
                verifyPage(false)
                tap("返回正文")
                verifyPage(true)
                assertTrue(device.wait(Until.hasObject(By.text("查看脚注")), 6000))
                tap("目录")
                tap("第二章")
                await { location(store, alice) == "two.xhtml" }
                it.recreate()
                assertTrue(device.wait(Until.hasObject(By.text("目录")), 15_000))
                await { location(store, alice) == "two.xhtml" }
                tap("排版")
                tap("暖白")
                device.findObjects(By.text("+")).first().click()
                assertTrue(device.hasObject(By.text("仿真翻页")))
                tap("完成")
                tap("收起")
                assertTrue(device.wait(Until.gone(By.text("目录")), 10_000))
                image("reader-immersive.png")
                device.click(device.displayWidth / 2, device.displayHeight / 2)
                assertTrue(device.wait(Until.hasObject(By.text("目录")), 10_000))
                assertFalse(device.hasObject(By.text("仅本机")))
                val middle = device.displayHeight / 2
                device.swipe(device.displayWidth * 4 / 5, middle, device.displayWidth * 7 / 10, middle, 20)
                android.os.SystemClock.sleep(900)
                assertEquals("two.xhtml", location(store, alice))
                device.swipe(device.displayWidth * 4 / 5, middle, device.displayWidth / 5, middle, 10)
                await { location(store, alice) == "three.xhtml" }
            }
            fixture(second, "Reader 书架样书")
            store.import(alice, Uri.fromFile(second), "second-fixture.epub")
            ActivityScenario.launch(MainActivity::class.java).use {
                assertTrue(device.wait(Until.hasObject(By.text("继续阅读")), 15_000))
                assertFalse(device.hasObject(By.text("Reader 书架样书")))
                image("reader-home.png")
                tap("继续阅读")
                assertTrue(device.wait(Until.hasObject(By.text("目录")), 15_000))
                tap("上一页")
                await { location(store, alice) == "two.xhtml" }
                device.pressBack()
                tap("书架")
                tap("离线下载")
                assertTrue(device.wait(Until.hasObject(By.text("本机图书")), 15_000))
                assertTrue(device.hasObject(By.text("Reader 书架样书")))
                assertTrue(device.hasObject(By.text("RSS 收藏")))
                image("reader-shelf.png")
                tap("搜索")
                val search = device.wait(Until.findObject(By.clazz("android.widget.EditText")), 15_000)
                assertNotNull(search)
                search.setText("离线验收")
                assertTrue(device.wait(Until.hasObject(By.text("本机离线验收")), 10_000))
                assertFalse(device.hasObject(By.text("Reader 书架样书")))
                device.pressBack()
                tap("首页")
                val tabs = listOf("首页", "书架", "专栏", "订阅", "搜索")
                // Home also contains a 书架 shortcut. Measure only the bottom navigation row.
                assertTrue(device.wait(Until.hasObject(By.desc("阅读设置")), 15_000))
                device.waitForIdle()
                val rowY = device.findObjects(By.text("首页")).maxOf { it.visibleBounds.centerY() }
                val positions = tabs.map { label ->
                    device.findObjects(By.text(label)).single { it.visibleBounds.contains(it.visibleBounds.centerX(), rowY) }
                        .visibleBounds.centerX()
                }
                assertEquals(positions.sorted().distinct(), positions)
                val settings = device.wait(Until.findObject(By.desc("阅读设置")), 15_000)
                assertNotNull(settings)
                settings.click()
                assertTrue(device.wait(Until.hasObject(By.text("退出登录")), 15_000))
                // Local sync and cache controls can push reading preferences below the fold.
                val panel = androidx.test.uiautomator.UiScrollable(androidx.test.uiautomator.UiSelector().scrollable(true))
                if (!device.hasObject(By.text("图书排版"))) panel.scrollTextIntoView("图书排版")
                assertTrue(device.wait(Until.hasObject(By.text("图书排版")), 15_000))
                image("reader-settings.png")
                panel.scrollToBeginning(10)
                device.waitForIdle()
                assertTrue(device.wait(Until.hasObject(By.text("设置")), 5000))
                tap("退出登录")
                await { store.vault.read(site) == null }
                assertTrue(device.wait(Until.hasObject(By.text("登录 Reader 书架")), 15_000))
                assertFalse(device.hasObject(By.text("本机离线验收")))
            }
            assertEquals(null, store.vault.read(site))
            store.vault.save(bob, listOf(cookie), site)
            ActivityScenario.launch(MainActivity::class.java).use {
                assertTrue(device.wait(Until.hasObject(By.text("从书架开始阅读")), 15_000))
                assertFalse(device.hasObject(By.text("本机离线验收")))
            }
        } finally {
            settings.edit().clear().commit()
            store.vault.clear()
            source.delete()
            second.delete()
        }
    }

    @Test
    fun unfinishedCarouselUsesLatestPositionFromEachBook() {
        fun book(id: String, position: Double?, updatedAt: Long) =
            HomeBook(DisplayBook(ShelfBook("owner", id, id, id, "", null, null, null, ""), emptyList()),
                null, position, updatedAt, 0)
        val books = listOf(book("unstarted", null, 8), book("finished", 1.0, 7),
            book("local", 0.4, 5), book("cloud", null, 0), book("completed-on-web", 0.4, 4))
        val cloud = listOf(RemoteReadingProgress("cloud", "hash", "upload", 0.7, 6),
            RemoteReadingProgress("completed-on-web", "hash", null, 1.0, 9),
            RemoteReadingProgress("local", "hash", "upload", 0.2, 3))
        val featured = inProgressBooks(books, cloud, "owner")
        assertEquals(listOf("cloud", "local"), featured.map { it.display.key })
        assertEquals(listOf(0.7, 0.4), featured.map { it.progress })
    }

    @Test
    fun cloudCarouselWorksBeforeShelfLoads() = runBlocking(Dispatchers.IO) {
        val remote = RemoteReadingProgress("book", "hash", "upload", 0.4, 8,
            "云端图书", "作者", null, "/api/cover/book")
        val older = RemoteReadingProgress("older", "hash", "other", 0.7, 4, "上次阅读")
        val finished = remote.copy(bookId = "finished", progress = 1.0, updatedAt = 10)
        val history = listOf(remote, older, finished)
        val before = inProgressBooks(emptyList(), history, "owner")
        assertEquals(listOf("book", "older"), before.map { it.key })
        assertEquals("云端图书", before.first().display.title)
        assertEquals("/api/cover/book", before.first().display.remote?.privateCoverUrl)
        assertEquals(remote, before.first().cloud)

        val shelf = remote.homeShelf("owner").copy(entryId = "entry", title = "书架图书")
        val stored = HomeBook(DisplayBook(shelf, emptyList()), null, null, null, 1)
        val after = inProgressBooks(listOf(stored), history, "owner")
        assertEquals(before.map { it.key }, after.map { it.key })
        assertEquals("书架图书", after.first().display.title)
        assertEquals("entry", after.first().display.key)

        val store = ReaderStore(context)
        val accountId = UUID.randomUUID().toString()
        store.shelf.saveOnline(OnlineBook(accountId, "upload", "hash", "book", "book.epub", 100))
        store.shelf.savePosition(ReadingPosition(accountId, "upload", "hash", "{}", 0.6, 9))
        val device = store.shelf.onlineHistory(accountId).first()
        val resumed = inProgressBooks(emptyList(), history, accountId, device).first()
        assertEquals(0.6, resumed.progress)
        assertEquals("upload", resumed.reading?.remote?.id)
    }

    private fun image(name: String) {
        if (InstrumentationRegistry.getArguments().getString("readerVisual") == "1") {
            instrumentation.waitForIdleSync()
            android.os.SystemClock.sleep(350)
            device.takeScreenshot(File(context.cacheDir, name))
        }
    }

    @Test
    fun rejectsIncompleteTransfersAndDoesNotForwardCookies() {
        val file = File(context.cacheDir, "partial-download.epub")
        try {
            val error = runCatching { copyEpub("short".byteInputStream(), file, 12) }.exceptionOrNull()
            assertTrue(error is IOException)
            val jar = AccountCookies(emptyList())
            val uri = okhttp3.HttpUrl.Builder().scheme("https").host("reader.invalid").build()
            val cookie = Cookie.Builder().name("session").value("fixture").hostOnlyDomain(uri.host)
                .secure().httpOnly().build()
            jar.saveFromResponse(uri, listOf(cookie))
            assertEquals(listOf(cookie), jar.loadForRequest(uri))
            assertTrue(jar.loadForRequest(uri.newBuilder().host("example.invalid").build()).isEmpty())
            assertTrue(jar.loadForRequest(uri.newBuilder().port(8443).build()).isEmpty())
            assertTrue(jar.loadForRequest(uri.newBuilder().scheme("http").build()).isEmpty())
        } finally {
            file.delete()
        }
    }

    @Test
    fun followsReaderSessionAndShelfContracts() = runBlocking(Dispatchers.IO) {
        val seen = mutableListOf<Int>()
        val accountId = "contract-${UUID.randomUUID()}"
        val epub = File.createTempFile("contract-", ".epub", context.cacheDir).let { file ->
            try {
                fixture(file)
                file.readBytes()
            } finally {
                file.delete()
            }
        }
        val sha = MessageDigest.getInstance("SHA-256").digest(epub).joinToString("") { "%02x".format(it) }
        val api = ReaderApi(transport = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("OK").code(200)
                val body = when (request.url.encodedPath) {
                    "/api/auth/sign-in/email" -> {
                        assertEquals(ORIGIN, request.header("Origin"))
                        val json = JSONObject(Buffer().apply { request.body!!.writeTo(this) }.readUtf8())
                        assertEquals("fixture@example.invalid", json.getString("email"))
                        assertEquals("fixture-password", json.getString("password"))
                        "{}"
                    }
                    "/api/session" -> """{"user":{"id":"$accountId","email":"fixture@example.invalid","isAnonymous":false},"expiresAt":"2099-01-01T00:00:00.000Z"}"""
                    "/api/rpc" -> {
                        assertEquals(ORIGIN, request.header("Origin"))
                        val json = JSONObject(Buffer().apply { request.body!!.writeTo(this) }.readUtf8())
                        assertEquals("my_personal_shelf", json.getString("method"))
                        val args = json.getJSONObject("args")
                        val page = args.getInt("p_page")
                        seen += page
                        assertEquals("all", args.getString("p_status"))
                        """{"data":{"items":[{"id":"entry-$page","bookId":"book-$page","title":"验收第${page}册","author":"测试","addedAt":"2026-12-11"}],"pages":2}}"""
                    }
                    "/api/reader/recent" -> {
                        """{"items":[{"scope":{"bookId":"book-1","hash":"$sha"},"title":"书名","author":"作者","position":{"progress":0.4},"updatedAt":42,"uploadId":"upload-1","cover":{"coverUrl":"https://example.invalid/cover.jpg","localCoverUrl":"/api/cover/book-1"}}],"nextCursor":null}"""
                    }
                    "/api/reader/uploads" -> {
                        assertEquals("book-1", request.url.queryParameter("bookId"))
                        """{"items":[{"id":"upload-1","bookId":"book-1","filename":"sample.epub","sha256":"$sha","bytes":${epub.size},"mine":true}],"pages":1}"""
                    }
                    "/api/reader/uploads/upload-1/content" -> {
                        return@addInterceptor response.body(epub.toResponseBody("application/epub+zip".toMediaType())).build()
                    }
                    else -> error("Unexpected request: ${request.url.encodedPath}")
                }
                response.body(body.toResponseBody("application/json".toMediaType())).build()
            })
        api.signIn("fixture@example.invalid", "fixture-password")
        val account = checkNotNull(api.session())
        val recent = api.recentReading().single()
        assertEquals("书名", recent.title)
        assertEquals("作者", recent.author)
        assertEquals("https://example.invalid/cover.jpg", recent.coverUrl)
        assertEquals("/api/cover/book-1", recent.privateCoverUrl)
        assertEquals("upload-1", api.readingVersion(recent)?.id)
        assertEquals(null, api.readingVersion(recent.copy(hash = "different")))
        val store = ReaderStore(context)
        store.refresh(account, api)
        assertEquals(listOf(1, 2), seen)
        val shelf = store.shelf.shelf(account.id).first()
        assertEquals(setOf("entry-1", "entry-2"), shelf.map { it.entryId }.toSet())
        val remoteBook = shelf.first { it.entryId == "entry-1" }
        val version = api.versions("book-1", 1).items.single()
        val online = ReadingSelection(remoteBook, version)
        val temporary = store.withOnlineBook(api, online, {}) { file ->
            val publication = store.epub.open(file)
            try {
                assertEquals("Reader 离线验收", publication.metadata.title)
                assertTrue(file.readBytes().contentEquals(epub))
                assertEquals(null, store.shelf.file(account.id, version.id))
                file
            } finally {
                publication.close()
            }
        }
        assertFalse(temporary.exists())
        val rejected = runCatching {
            store.download(account, api, remoteBook, version.copy(hash = "0".repeat(64))) {}
        }.exceptionOrNull()
        assertTrue(rejected is IOException)
        val downloaded = store.download(account, api, remoteBook, version) {}
        assertEquals(sha, downloaded.hash)
        assertEquals("entry-1", downloaded.entryId)
        assertTrue(store.path(downloaded).readBytes().contentEquals(epub))
    }

    @Test
    fun opensCloudChapterWithinFiveSeconds() {
        val source = File.createTempFile("reader-speed-", ".epub", context.cacheDir)
        val bytes = try { fixture(source, extraBytes = 3 * 1024 * 1024); source.readBytes() } finally { source.delete() }
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val requests = java.util.concurrent.atomic.AtomicInteger()
        val api = ReaderApi(transport = OkHttpClient.Builder().addInterceptor { chain ->
            val content = chain.request().url.encodedPath.endsWith("/content")
            if (content) {
                requests.incrementAndGet()
                Thread.sleep(1200)
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("OK")
                .code(if (content) 200 else 503).body(bytes.toResponseBody()).build()
        })
        val owner = "speed-" + UUID.randomUUID()
        val user = SignedIn(Account(owner, "test@example.invalid", System.currentTimeMillis()+60000), api)
        val target = ReadingSelection(ShelfBook(owner,"entry","book","测试","作者",null,null,null,""),
            RemoteFile("sample","sample.epub",bytes.size.toLong(),sha))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var model: ReaderViewModel
            scenario.onActivity { model = androidx.lifecycle.ViewModelProvider(it)[ReaderViewModel::class.java] }
            runBlocking { model.restoring.first { !it } }
            scenario.onActivity { host ->
                @Suppress("UNCHECKED_CAST")
                val session = ReaderViewModel::class.java.getDeclaredField("active").apply { isAccessible=true }
                    .get(model) as kotlinx.coroutines.flow.MutableStateFlow<SignedIn?>
                host.setContent {
                    val open = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
                    if (open.value) EpubReader(host,model,user,target) {}
                    else androidx.compose.material3.Button(onClick={open.value=true}) {
                        androidx.compose.material3.Text("打开测试 EPUB")
                    }
                }
                session.value = user
                if (InstrumentationRegistry.getArguments().getString("cold") != "1") model.prepareOnline(target)
            }
            val button = device.wait(Until.findObject(By.text("打开测试 EPUB")), 5000)
            val start = android.os.SystemClock.elapsedRealtime()
            val startedBeforeTap = requests.get()
            button.click()
            val visible = device.wait(Until.hasObject(By.text("查看脚注")), 6000)
            val elapsed = android.os.SystemClock.elapsedRealtime() - start
            android.util.Log.i("ReaderTiming","EPUB preload=$startedBeforeTap bytes=${bytes.size} clickToTextMs=$elapsed visible=$visible")
            assertTrue("Chapter not visible within 5s ($elapsed ms)", visible && elapsed <= 5000)
            assertEquals(1, requests.get())
        }
    }

    private fun tap(text: String) {
        val element = device.wait(Until.findObject(By.text(text)), 20_000)
        assertNotNull("Missing UI text: $text", element)
        element?.click()
    }

    private suspend fun location(store: ReaderStore, account: Account): String? =
        store.shelf.files(account.id).first().firstOrNull()?.locator?.let { JSONObject(it).getString("href") }

    private suspend fun await(condition: suspend () -> Boolean) {
        for (attempt in 1..100) {
            if (condition()) return
            kotlinx.coroutines.delay(200)
        }
        throw AssertionError("Expected reading position was not saved")
    }
}

internal fun fixture(file: File, bookTitle: String = "Reader 离线验收", extraBytes: Int = 0) {
    ZipOutputStream(file.outputStream()).use { zip ->
        fun add(path: String, text: String, stored: Boolean = false) {
            val bytes = text.encodeToByteArray()
            val entry = ZipEntry(path)
            if (stored) {
                entry.method = ZipEntry.STORED
                entry.size = bytes.size.toLong()
                entry.crc = CRC32().also { it.update(bytes) }.value
            }
            zip.putNextEntry(entry)
            zip.write(bytes)
            zip.closeEntry()
        }
        add("mimetype", "application/epub+zip", true)
        if (extraBytes > 0) add("META-INF/padding.txt", "x".repeat(extraBytes), true)
        add("META-INF/container.xml", """
          <?xml version="1.0" encoding="utf-8"?>
          <container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0">
            <rootfiles><rootfile full-path="book.opf" media-type="application/oebps-package+xml"/></rootfiles>
          </container>
        """.trimIndent())
        add("book.opf", """
          <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="book">
            <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
              <dc:identifier id="book">urn:reader:test:offline</dc:identifier>
              <dc:title>$bookTitle</dc:title><dc:creator>Reader 测试</dc:creator><dc:language>zh-CN</dc:language>
              <meta property="dcterms:modified">2026-12-11T00:00:00Z</meta>
            </metadata>
            <manifest>
              <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
              <item id="first" href="one.xhtml" media-type="application/xhtml+xml"/>
              <item id="second" href="two.xhtml" media-type="application/xhtml+xml"/>
              <item id="third" href="three.xhtml" media-type="application/xhtml+xml"/>
            </manifest><spine><itemref idref="first"/><itemref idref="second"/><itemref idref="third"/></spine>
          </package>
        """.trimIndent())
        add("nav.xhtml", """
          <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" lang="zh-CN">
            <head><title>目录</title></head><body><nav epub:type="toc"><ol>
              <li><a href="one.xhtml">第一章</a></li><li><a href="two.xhtml">第二章</a></li>
              <li><a href="three.xhtml">第三章</a></li>
            </ol></nav></body>
          </html>
        """.trimIndent())
        for ((path, title) in listOf("one" to "第一章", "two" to "第二章", "three" to "第三章")) {
            val notes = if (path == "one") """<p><a id="ref" href="#note">查看脚注</a></p>
                ${"<p>这是一段将注释放到下一页的正文，用于验证分页定位。</p>".repeat(24)}<p><a id="note" href="#ref">返回正文</a></p>""" else ""
            add("$path.xhtml",
                """<html xmlns="http://www.w3.org/1999/xhtml" lang="zh-CN"><head><title>$title</title></head>
                    <body><h1>$title</h1><p>一册用来检查断网后仍然可以打开的中文样书。</p>$notes</body></html>""")
        }
    }
}
