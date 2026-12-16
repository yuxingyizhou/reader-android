package top.yuxingyizhou.reader

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import androidx.activity.compose.setContent
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(AndroidJUnit4::class)
class RssReadingTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)

    @Test
    fun usesNativeListReadingFavoritesOriginalLinkAndOpml() {
        val server = RssFixture()
        val document = File(instrumentation.targetContext.cacheDir, "android-rss-fixture.opml")
        document.writeText("""<opml version="2.0"><body><outline text="技术"><outline text="测试来源" xmlUrl="https://fixture.example.invalid/feed"/></outline></body></opml>""")
        val openDocument = IntentFilter(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            addDataType("*/*")
        }
        val openWeb = IntentFilter(Intent.ACTION_VIEW).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            addDataScheme("https")
        }
        val picker = Instrumentation.ActivityMonitor(openDocument,
            Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(Uri.fromFile(document))), true)
        val browser = Instrumentation.ActivityMonitor(openWeb, null, true)
        instrumentation.addMonitor(picker)
        instrumentation.addMonitor(browser)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                activity.onActivity { host ->
                    host.setContent {
                        val scope = rememberCoroutineScope()
                        val controller = remember { RssController(server.api, scope) { throw AssertionError(it) } }
                        val state by controller.state.collectAsStateWithLifecycle()
                        val scroll = rememberLazyListState()
                        MaterialTheme {
                            val selected = state.selected
                            if (selected == null) RssList(controller, state, scroll)
                            else key(selected.key) { RssReading(selected, state, controller) {} }
                        }
                    }
                }
                assertTrue(device.wait(Until.hasObject(By.text("较新的一篇")), 30_000))
                val newer = device.findObject(By.text("较新的一篇"))
                val older = device.findObject(By.text("较早的一篇"))
                assertNotNull(older)
                assertTrue(newer.visibleBounds.top < older.visibleBounds.top)
                newer.click()
                assertTrue(device.wait(Until.hasObject(By.text("用来验证的原生正文。")), 20_000))
                tap("收藏")
                tap("收藏操作失败。断网")
                assertTrue(device.wait(Until.hasObject(By.text("已收藏")), 20_000))
                assertTrue(server.marked.get())
                tap("原文")
                instrumentation.waitForIdleSync()
                assertEquals(1, browser.hits)
                tap("排版")
                tap("夜间")
                tap("完成")
                device.pressBack()
                tap("未读")
                assertTrue(device.wait(Until.hasObject(By.text("较早的一篇")), 20_000))
                assertTrue(device.wait(Until.gone(By.text("较新的一篇")), 5_000))
                assertTrue(device.hasObject(By.text("较早的一篇")))
                tap("收藏")
                tap("较新的一篇")
                tap("已收藏")
                assertTrue(device.wait(Until.hasObject(By.text("收藏")), 20_000))
                device.pressBack()
                val add = device.wait(Until.findObject(By.desc("添加订阅")), 20_000)
                assertNotNull(add)
                add.click()
                tap("导入 OPML")
                instrumentation.waitForIdleSync()
                assertEquals(1, picker.hits)
                assertTrue(device.wait(Until.hasObject(By.text("可导入 1 个 · 跳过 0 个 · 无效 0 个")), 20_000))
                tap("确认导入")
                assertTrue(device.wait(Until.gone(By.text("确认导入")), 20_000))
                assertTrue(server.imported.get())
            }
        } finally {
            instrumentation.removeMonitor(picker)
            instrumentation.removeMonitor(browser)
            document.delete()
        }
    }

    @Test
    fun articleRenderingKeepsTextAndSafeLinks() {
        val article = RssArticle("article", "测试", "https://fixture.example.invalid/news", null, "摘要",
            RssBody(true, """<h2>标题</h2><p>正文<a href="/original">查看</a></p><script>BAD</script>
                <p><a href="javascript:invalid">无效链接</a></p><img src="/cover.png">""", false), null)
        val blocks = articleBlocks(article)
        assertTrue(blocks.filterIsInstance<ArticleBlock.Paragraph>().first().heading)
        val spans = blocks.filterIsInstance<ArticleBlock.Paragraph>().flatMap { it.spans }
        assertFalse(spans.any { it.text.contains("BAD") })
        assertEquals("https://fixture.example.invalid/original", spans.single { it.text == "查看" }.url)
        assertEquals(null, spans.single { it.text == "无效链接" }.url)
        assertEquals("https://fixture.example.invalid/cover.png", blocks.filterIsInstance<ArticleBlock.Picture>().single().url)
    }

    @Test fun translationIsPageScopedAndRetryable() {
        val server=RssFixture()
        val calls=java.util.concurrent.atomic.AtomicInteger()
        val manager=fakeTranslator(TranslationConfig(Translator.GOOGLE,key="test")) { _,_ ->
            if(calls.incrementAndGet()==1) 429 to "{}"
            else 200 to googleResult(listOf("Translated title","Translated paragraph"))
        }
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            activity.onActivity { host ->
                host.setContent {
                    val scope=rememberCoroutineScope()
                    val controller=remember { RssController(server.api,scope) { throw AssertionError(it) } }
                    val state by controller.state.collectAsStateWithLifecycle()
                    val scroll=rememberLazyListState()
                    MaterialTheme {
                        val selected=state.selected
                        if(selected==null) RssList(controller,state,scroll)
                        else key(selected.key) { RssReading(selected,state,controller,manager) {} }
                    }
                }
            }
            fun visible(text: String) = assertTrue(text,device.wait(Until.hasObject(By.text(text)),20_000))
            tap("较新的一篇")
            visible("用来验证的原生正文。")
            tap("翻译")
            visible("请求频率或服务额度受限，请稍后重试")
            visible("用来验证的原生正文。")
            tap("翻译")
            visible("Translated title")
            visible("Translated paragraph")
            visible("用来验证的原生正文。")
            device.pressBack()
            visible("较早的一篇")
            tap("较新的一篇")
            visible("用来验证的原生正文。")
            assertFalse(device.hasObject(By.text("Translated title")))
            assertEquals(2,calls.get())
            tap("翻译")
            visible("Translated paragraph")
            assertEquals(3,calls.get())
        }
    }

    private fun tap(text: String) {
        val element = device.wait(Until.findObject(By.text(text)), 20_000)
        assertNotNull("Missing UI text: $text", element)
        element.click()
    }
}

private class RssFixture {
    private val failFirstStar = AtomicBoolean(true)
    private val starred = AtomicBoolean(false)
    val marked = AtomicBoolean(false)
    val imported = AtomicBoolean(false)
    val api = ReaderApi(transport = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val input = request.body?.let { body -> JSONObject(Buffer().apply { body.writeTo(this) }.readUtf8()) }
        if (request.method != "GET") assertEquals(ORIGIN, request.header("Origin"))
        val response = when (val path = request.url.encodedPath.substringAfter("/api/library/")) {
            "content" -> {
                assertEquals("newsletter", request.url.queryParameter("kind"))
                val p = request.url.queryParameter("page")!!.toInt()
                val sources = if (p == 1) 1..24 else 25..42
                JSONObject().put("pages", 2).put("items", JSONArray(sources.map {
                    JSONObject().put("id", id(it)).put("title", "订阅源 $it").put("category", "技术与计算机")
                        .put("status", "following").put("sourceUrl", "https://fixture.example.invalid/feed/$it")
                }))
            }
            "rss" -> {
                val url = checkNotNull(input).getString("url")
                assertTrue(input.getBoolean("summaries"))
                val number = url.substringAfterLast('/').toInt()
                val articles = if (number == 1 || number == 42) listOf(article(number, false)) else emptyList()
                JSONObject().put("title", "订阅源 $number").put("url", url).put("items", JSONArray(articles))
            }
            "rss/saved" -> JSONObject().put("more", false).put("items",
                if (starred.get()) JSONArray().put(item(42)) else JSONArray())
            "rss/opml/preview" -> {
                checkOpml(input)
                JSONObject().put("valid", 1).put("skipped", 0).put("invalid", 0).put("groups", 1)
                    .put("sample", JSONArray().put(JSONObject().put("title", "测试来源").put("category", "技术")))
            }
            "rss/opml" -> {
                checkOpml(input)
                imported.set(true)
                JSONObject().put("added", 1).put("skipped", 0).put("invalid", 0)
            }
            else -> {
                val number = path.substringAfterLast('-').toInt()
                when (request.method) {
                    "GET" -> {
                        assertEquals("a-$number", request.url.queryParameter("article"))
                        item(number)
                    }
                    "POST" -> {
                        assertTrue(checkNotNull(input).getJSONArray("ids").length() <= 50)
                        JSONObject().put("items", if (number == 42 && marked.get()) JSONArray().put(mark(number)) else JSONArray())
                    }
                    "PATCH" -> {
                        val mutation = checkNotNull(input)
                        assertEquals("a-$number", mutation.getJSONObject("article").getString("id"))
                        if (mutation.optBoolean("opened")) marked.set(true)
                        if (mutation.has("starred") && failFirstStar.getAndSet(false)) throw java.io.IOException("断网")
                        if (mutation.has("starred")) starred.set(mutation.getBoolean("starred"))
                        mark(number)
                    }
                    else -> error("Unexpected request: $path")
                }
            }
        }
        Response.Builder().request(request).message("OK").protocol(Protocol.HTTP_1_1).code(200)
            .body(response.toString().toResponseBody("application/json".toMediaType())).build()
    })

    private fun checkOpml(value: JSONObject?) {
        val input = checkNotNull(value)
        assertTrue(input.getBoolean("keepGroups"))
        assertTrue(input.getString("opml").contains("xmlUrl="))
    }

    private fun id(number: Int) = "00000000-0000-4000-8000-" + number.toString().padStart(12, '0')
    private fun article(number: Int, full: Boolean) = JSONObject().put("id", "a-$number")
        .put("title", if (number == 42) "较新的一篇" else "较早的一篇")
        .put("url", "https://fixture.example.invalid/article/$number")
        .put("publishedAt", if (number == 42) "2026-12-11T04:00:00.000Z" else "2026-12-10T04:00:00.000Z")
        .put("summary", "订阅源摘要")
        .apply {
            if (full) put("content", JSONObject().put("format", "html").put("value", "<p>用来验证的原生正文。</p>"))
        }

    private fun mark(number: Int) = JSONObject().put("id", "a-$number").put("starred", number == 42 && starred.get())
        .put("readAt", if (number == 42 && marked.get()) 1_000L else JSONObject.NULL)

    private fun item(number: Int) = JSONObject().put("sourceId", id(number)).put("sourceTitle", "订阅源 $number")
        .put("article", article(number, true)).put("mark", mark(number))
}
