package top.yuxingyizhou.reader

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import androidx.activity.compose.setContent
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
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
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

@RunWith(AndroidJUnit4::class)
class SeriesReadingTest {
    private val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

    @Test
    fun scrollsAndResumesAOnePagePoster() {
        val server = SeriesFixture(longPage = true)
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            activity.onActivity { host ->
                host.setContent {
                    val scope = rememberCoroutineScope()
                    val controller = remember { SeriesController(host.applicationContext, UUID.randomUUID().toString(),
                        server.api, scope) {} }
                    val audio = remember { SeriesAudio(host.applicationContext, controller, scope) }
                    val state by controller.state.collectAsStateWithLifecycle()
                    val playback by audio.state.collectAsStateWithLifecycle()
                    val scroll = rememberLazyListState()
                    LaunchedEffect(Unit) { controller.start() }
                    DisposableEffect(Unit) { onDispose { audio.close() } }
                    MaterialTheme {
                        val chapter = state.lesson
                        if (chapter == null) SeriesBrowse(state, playback, controller, audio, scroll,
                            "", {}, controller::directory)
                        else SeriesLesson(chapter, state, playback, controller, audio)
                    }
                }
            }
            tap(By.text("测试专栏"))
            tap(By.text("PDF 与音频"))
            waitFor(By.desc("讲义第 1 页"))
            repeat(3) {
                device.swipe(device.displayWidth / 2, device.displayHeight * 3 / 4,
                    device.displayWidth / 2, device.displayHeight / 3, 28)
            }
            tap(By.desc("返回"))
            val deadline = android.os.SystemClock.elapsedRealtime() + 5_000
            while (server.pageOffset() <= .05 && android.os.SystemClock.elapsedRealtime() < deadline) {
                android.os.SystemClock.sleep(100)
            }
            val saved = server.pageOffset()
            assertTrue("Expected a nonzero fraction of the page, got $saved", saved in .05..0.85)
            tap(By.text("PDF 与音频"))
            waitFor(By.desc("讲义第 1 页"))
            val location = device.wait(Until.findObject(By.textStartsWith("本页 ")), 8_000)
            assertNotNull(location)
            val percent = location.text.removePrefix("本页 ").removeSuffix("%").toInt()
            assertEquals(saved, percent / 100.0, 0.03)
        }
    }

    @Test
    fun keepsOnePlaybackSessionAcrossScreenOffAndContinuesToNextAudio() {
        val server = SeriesFixture(firstDuration = 6)
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            activity.onActivity { host ->
                host.setContent {
                    val scope = rememberCoroutineScope()
                    val controller = remember { SeriesController(host.applicationContext, UUID.randomUUID().toString(),
                        server.api, scope) {} }
                    val audio = remember { SeriesAudio(host.applicationContext, controller, scope) }
                    val state by controller.state.collectAsStateWithLifecycle()
                    val playback by audio.state.collectAsStateWithLifecycle()
                    val scroll = rememberLazyListState()
                    LaunchedEffect(Unit) { controller.start() }
                    DisposableEffect(Unit) { onDispose { audio.close() } }
                    MaterialTheme { SeriesBrowse(state, playback, controller, audio, scroll, "", {}, controller::directory) }
                }
            }
            tap(By.text("测试专栏"))
            tap(By.desc("播放 PDF 与音频"))
            waitFor(By.desc("暂停音频"))
            try {
                device.sleep()
                val deadline = android.os.SystemClock.elapsedRealtime() + 18_000
                while (!server.ranges.any { it.startsWith("next:") } && android.os.SystemClock.elapsedRealtime() < deadline) {
                    android.os.SystemClock.sleep(150)
                }
                assertTrue("The next audio must be fetched while the screen is off", server.ranges.any { it.startsWith("next:") })
                assertTrue(server.position(server.first, "audio") >= 5.0)
            } finally {
                device.wakeUp()
                device.pressMenu()
            }
        }
    }

    @Test
    fun searchesReadsAndResumesWithSeparateProgress() {
        val server = SeriesFixture()
        val owner = UUID.randomUUID().toString()
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            activity.onActivity { host ->
                host.setContent {
                    val scope = rememberCoroutineScope()
                    val controller = remember { SeriesController(host.applicationContext, owner, server.api, scope) {} }
                    val audio = remember { SeriesAudio(host.applicationContext, controller, scope) }
                    val state by controller.state.collectAsStateWithLifecycle()
                    val playback by audio.state.collectAsStateWithLifecycle()
                    val scroll = rememberLazyListState()
                    var query by remember { mutableStateOf("") }
                    LaunchedEffect(Unit) { controller.start() }
                    DisposableEffect(Unit) { onDispose { audio.close() } }
                    MaterialTheme {
                        val lesson = state.lesson
                        if (lesson == null) SeriesBrowse(state, playback, controller, audio, scroll, query,
                            { query = it }, controller::directory)
                        else key(lesson.id) { SeriesLesson(lesson, state, playback, controller, audio) }
                    }
                }
            }
            tap(By.text("测试专栏"))
            val field = device.wait(Until.findObject(By.clazz("android.widget.EditText")), 15_000)
            requireNotNull(field).text = "012"
            assertTrue(device.wait(Until.gone(By.text("仅音频章节")), 10_000))
            tap(By.text("PDF 与音频"))
            waitFor(By.desc("讲义第 1 页"))
            assertFalse(server.ranges.any { it.startsWith("audio") })
            tap(By.desc("播放音频"))
            waitFor(By.desc("暂停音频"))
            tap(By.text("下一页"))
            waitFor(By.desc("讲义第 2 页"))
            tap(By.text("+"))
            waitFor(By.desc("讲义第 2 页"))
            assertTrue(device.hasObject(By.desc("暂停音频")))
            tap(By.desc("暂停音频"))
            tap(By.text("标记读完"))
            waitFor(By.desc("讲义已读完"))
            tap(By.desc("返回"))
            waitFor(By.text("012"))
            assertFalse(device.hasObject(By.text("仅音频章节")))
            tap(By.desc("返回"))
            waitFor(By.textContains("PDF 第 2 页"))
            tap(By.text("继续读听"))
            waitFor(By.desc("讲义第 2 页"))
            tap(By.desc("返回"))
            val newQuery = device.wait(Until.findObject(By.clazz("android.widget.EditText")), 15_000)
            requireNotNull(newQuery).text = "013"
            tap(By.text("仅音频章节"))
            waitFor(By.desc("播放音频"))
            assertTrue(server.ranges.any { it.startsWith("pdf:bytes=0-") })
            assertTrue(server.ranges.any { it.startsWith("audio:bytes=") })
            assertEquals(2.0, server.position(server.first, "pdf"), 0.0)
            assertTrue(server.position(server.first, "audio") >= 2.0)
            assertEquals(0.0, server.position(server.second, "audio"), 0.0)
        }
    }

    private fun waitFor(selector: BySelector) {
        assertTrue("Missing $selector", device.wait(Until.hasObject(selector), 20_000))
    }

    private fun tap(selector: BySelector) {
        val element = device.wait(Until.findObject(selector), 20_000)
        assertNotNull("Missing $selector", element)
        element.click()
    }
}

private class SeriesFixture(firstDuration: Int = 60, private val longPage: Boolean = false) {
    val first = "b".repeat(32)
    val second = "c".repeat(32)
    private val series = "a".repeat(32)
    private val pdf = samplePdf()
    private val audio = sampleAudio(firstDuration)
    private val nextAudio = sampleAudio(60)
    private val progress = ConcurrentHashMap<String, JSONObject>()
    val ranges = ConcurrentLinkedQueue<String>()

    fun position(id: String, kind: String) = progress["$id/$kind"]?.getDouble("position") ?: 0.0
    fun pageOffset() = progress["$first/pdf"]?.optDouble("pageOffset", 0.0) ?: 0.0

    val api = ReaderApi(transport = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val path = request.url.encodedPath
        val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
        if (path.contains("/media/")) {
            val kind = path.substringAfterLast('/')
            val isNext = path.contains(second)
            val content = if (kind == "pdf") pdf else if (isNext) nextAudio else audio
            val range = checkNotNull(request.header("Range"))
            val limits = range.removePrefix("bytes=").split('-').map(String::toInt)
            val start = limits[0]
            val end = limits[1]
            ranges.add(if (isNext) "next:$range" else "$kind:$range")
            return@addInterceptor response.code(206).message("Partial Content")
                .header("Content-Range", "bytes $start-$end/${content.size}")
                .body(content.copyOfRange(start, end + 1)
                    .toResponseBody((if (kind == "pdf") "application/pdf" else "audio/wav").toMediaType())).build()
        }
        val json = when (path) {
            "/api/series" -> JSONObject().put("items", JSONArray().put(JSONObject()
                .put("id", series).put("title", "测试专栏").put("author", "测试作者")
                .put("chapters", 2).put("completed", 0)))
            "/api/series/$series" -> JSONObject().put("id", series).put("title", "测试专栏")
                .put("author", "测试作者").put("chapters", JSONArray()
                    .put(chapter(first, 12, "PDF 与音频")).put(chapter(second, 13, "仅音频章节")))
            else -> {
                check(request.method == "PUT" && path.endsWith("/progress"))
                assertEquals(ORIGIN, request.header("Origin"))
                val input = JSONObject(Buffer().apply { checkNotNull(request.body).writeTo(this) }.readUtf8())
                val id = path.substringBeforeLast('/').substringAfterLast('/')
                val kind = input.getString("kind")
                val previous = current(id, kind)
                val revision = input.getLong("revision")
                assertEquals(previous.getLong("revision"), revision)
                JSONObject().put("position", input.getDouble("position")).put("complete", input.getBoolean("complete"))
                    .put("pageOffset", input.opt("pageOffset"))
                    .put("revision", revision + 1).also { progress["$id/$kind"] = it }
            }
        }
        response.body(json.toString().toResponseBody("application/json".toMediaType())).build()
    })

    private fun chapter(id: String, number: Int, title: String) = JSONObject()
        .put("id", id).put("title", title).put("number", number)
        .put("pdf", if (id == first) asset(id, "pdf", pdf.size) else JSONObject.NULL)
        .put("audio", asset(id, "audio", if (id == first) audio.size else nextAudio.size))

    private fun asset(id: String, kind: String, length: Int) = JSONObject()
        .put("kind", kind).put("url", "/api/series/chapters/$id/media/$kind").put("bytes", length)
        .put("available", true).put("progress", current(id, kind))

    private fun current(id: String, kind: String): JSONObject = progress["$id/$kind"] ?:
        JSONObject().put("position", if (id == first && kind == "audio") 2 else 0)
            .put("complete", false).put("revision", 0)

    private fun samplePdf(): ByteArray {
        val document = PdfDocument()
        return try {
            for (index in 1..if (longPage) 1 else 3) {
                val page = document.startPage(PdfDocument.PageInfo.Builder(440, if (longPage) 6200 else 620, index).create())
                draw(page.canvas, index)
                document.finishPage(page)
            }
            ByteArrayOutputStream().use { document.writeTo(it); it.toByteArray() }
        } finally {
            document.close()
        }
    }

    private fun draw(canvas: Canvas, index: Int) {
        canvas.drawColor(Color.WHITE)
        canvas.drawText("Reader PDF fixture: page $index", 30f, 64f, Paint().apply {
            color = Color.BLACK
            textSize = 24f
        })
        if (longPage) {
            val text = Paint().apply { color = Color.BLACK; textSize = 19f }
            repeat(100) { canvas.drawText("Reading position fixture, line ${it+1}", 30f, 100f + it * 58, text) }
        }
    }

    private fun sampleAudio(seconds: Int): ByteArray {
        val rate = 8000
        val length = rate * 2 * seconds
        return ByteBuffer.allocate(44 + length).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + length); put("WAVEfmt ".toByteArray()); putInt(16)
            putShort(1); putShort(1); putInt(rate); putInt(rate * 2); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(length)
        }.array()
    }
}
