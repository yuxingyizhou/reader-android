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
import okhttp3.HttpUrl.Companion.toHttpUrl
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
import java.io.File
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

@RunWith(AndroidJUnit4::class)
class SeriesReadingTest {
    private val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

    @Test
    fun directClientKeepsCredentialOnTheOriginalHostAndDownloadsACompleteVersion() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val source = SeriesSource("https://list.example.test/dav/part.pdf".toHttpUrl(), "\"v1\"")
        val bytes = byteArrayOf(1, 2, 3, 4, 5)
        var host = "storage.example.test"
        var objectVersion = "\"cdn-v1\""
        var redirect = true
        var requests = 0
        val direct = SeriesDirect(context, UUID.randomUUID().toString(), OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests++
            if (request.url.host == host) {
                assertNull(request.header("Authorization"))
                assertNull(request.header("If-Match"))
                assertNull(request.header("Cookie"))
                assertEquals("bytes=0-2", request.header("Range"))
                return@addInterceptor Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("Partial")
                    .code(206).header("Content-Range", "bytes 0-2/5").header("ETag", objectVersion)
                    .body(bytes.copyOfRange(0, 3).toResponseBody()).build()
            }
            assertEquals(source.url, request.url)
            assertNull(request.header("Cookie"))
            assertEquals("Basic dGVzdDpwdw==", request.header("Authorization"))
            assertEquals("\"v1\"", request.header("If-Match"))
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("Fixture")
            if (redirect) {
                assertEquals("bytes=0-2", request.header("Range"))
                response.code(302).header("Location", "https://$host/file").body("".toResponseBody()).build()
            } else {
                assertNull(request.header("Range"))
                response.code(200).header("ETag", "\"v1\"").body(bytes.toResponseBody()).build()
            }
        })
        direct.saveCredential(source, "test", "pw")
        val redirected = runCatching { direct.check(direct.call(source, "bytes=0-2").execute(), source) }.exceptionOrNull()
        assertEquals("SERIES_DIRECT_REDIRECT", (redirected as? ApiFailure)?.code)
        assertEquals(1, requests)
        val approved = source.copy(redirectOrigins = setOf("https://storage.example.test"))
        direct.check(direct.call(approved, "bytes=0-2").execute(), approved).use {
            assertEquals(206, it.code)
            assertArrayEquals(bytes.copyOfRange(0, 3), checkNotNull(it.body).bytes())
        }
        assertEquals(3, requests)
        val local = source.copy(localDav=true)
        host="untrusted-cmecloud.cn"
        direct.call(local,"bytes=0-2").execute().use { assertEquals(302,it.code) }
        host="files.eos.cmecloud.cn"
        direct.check(direct.call(local,"bytes=0-2").execute(),local).use { assertEquals(206,it.code) }
        objectVersion="\"cdn-v2\""
        val changed=runCatching { direct.check(direct.call(local,"bytes=0-2").execute(),local) }.exceptionOrNull()
        assertEquals("SERIES_FILE_CHANGED",(changed as? ApiFailure)?.code)
        redirect = false
        val asset = SeriesAsset("a".repeat(32), SeriesKind.PDF, bytes.size.toLong(), true, SeriesProgress(0.0, false, 0), source)
        direct.download(asset)
        val downloaded = checkNotNull(direct.file(asset))
        try {
            assertArrayEquals(bytes, downloaded.readBytes())
            assertNull(direct.file(asset.copy(direct = source.copy(stamp = "\"v2\""))))
        } finally {
            downloaded.delete()
        }
    }

    @Test
    fun staleOfflinePositionSurvivesTheSameAccountReopening() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val server = SeriesFixture()
        val owner = UUID.randomUUID().toString()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            suspend fun open(): SeriesController {
                val controller = SeriesController(context, owner, server.api, scope) {}
                withContext(Dispatchers.Main) { controller.directory(server.series) }
                withTimeout(5000) { controller.state.first { it.detail != null } }
                return controller
            }
            val first = open()
            val pdf = checkNotNull(first.state.value.detail?.chapters?.first()?.pdf)
            server.updatePdfFromWeb(0.71)
            withContext(Dispatchers.Main) { first.save(pdf, 1.0, false, pageOffset = 0.29) }
            withTimeout(5000) { first.state.first { it.syncError != null } }
            val reopened = SeriesController(context, owner, server.api, scope) {}
            withContext(Dispatchers.Main) { reopened.retrySync() }
            withTimeout(5000) { reopened.state.first { it.conflicts[pdf.key]?.cloud != null } }
            assertEquals(null, reopened.state.value.detail)
            assertEquals(0.29, checkNotNull(reopened.value(pdf).pageOffset), 0.001)
            assertEquals(0.71, server.pageOffset(), 0.001)
            val conflict = checkNotNull(reopened.state.value.conflicts[pdf.key])
            assertEquals(0.71, checkNotNull(conflict.cloud?.pageOffset), 0.001)
            withContext(Dispatchers.Main) { reopened.resolveConflict(pdf, keepLocal = true) }
            withTimeout(5000) { reopened.state.first { it.progress[pdf.key]?.revision == 2L } }
            assertEquals(0.29, server.pageOffset(), 0.001)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun explicitlyProvisionedOpenListDoesNotFallBackToReaderProxy() {
        val server = SeriesFixture(direct = true)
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
            waitFor(By.text("设置 OpenList 只读账号"))
            assertFalse(server.ranges.any { it.startsWith("pdf:") })
        }
    }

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
            try {
                device.setOrientationLeft()
                android.os.SystemClock.sleep(800)
                val rotated = device.wait(Until.findObject(By.textStartsWith("本页 ")), 8_000)
                assertNotNull(rotated)
                assertEquals(saved, rotated.text.removePrefix("本页 ").removeSuffix("%").toInt() / 100.0, 0.04)
            } finally {
                device.setOrientationNatural()
                device.unfreezeRotation()
            }
        }
    }

    @Test
    fun keepsOnePlaybackSessionAcrossScreenOffAndContinuesToNextAudio() {
        val server = SeriesFixture(firstDuration = 6, nextDuration = 6)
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
            assertReaderMediaSession(present = true)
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
            assertTrue("The mini player must close when the entire queue ends",
                device.wait(Until.gone(By.desc("打开音频时间轴")), 14_000))
            assertReaderMediaSession(present = false)
            assertTrue(server.position(server.second, "audio") >= 5.0)
            tap(By.desc("播放 PDF 与音频"))
            tap(By.desc("停止播放"))
            assertTrue(device.wait(Until.gone(By.desc("打开音频时间轴")), 5_000))
            assertReaderMediaSession(present = false)
            tap(By.desc("播放 PDF 与音频"))
            waitFor(By.desc("暂停音频"))
            waitFor(By.desc("音频进度").enabled(true))
            assertReaderMediaSession(present = true)
            activity.onActivity { it.finishAndRemoveTask() }
            assertReaderMediaSession(present = false)
        }
    }

    @Test
    fun retriesSlowHandoutAndKeepsProgressChoicesOffThePage() {
        val server = SeriesFixture(longPage = true)
        val owner = UUID.randomUUID().toString()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        server.updatePdfFromWeb(0.0)
        server.updateAudioFromWeb()
        server.timeoutPdf = true
        context.getSharedPreferences("series-progress", 0).edit()
            .putString("$owner:pending:${server.first}:pdf",
                """{"position":1,"pageOffset":0.11,"complete":false,"revision":0,"fileVersion":0}""")
            .putString("$owner:pending:${server.first}:audio",
                """{"position":9,"complete":false,"revision":0,"fileVersion":0}""")
            .apply()
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            activity.onActivity { host ->
                host.setContent {
                    val scope = rememberCoroutineScope()
                    val controller = remember { SeriesController(context, owner, server.api, scope) {} }
                    val audio = remember { SeriesAudio(context, controller, scope) }
                    val state by controller.state.collectAsStateWithLifecycle()
                    val playback by audio.state.collectAsStateWithLifecycle()
                    LaunchedEffect(Unit) { controller.directory(server.series, server.first) }
                    DisposableEffect(Unit) { onDispose { audio.close() } }
                    MaterialTheme {
                        state.lesson?.let { SeriesLesson(it, state, playback, controller, audio) }
                    }
                }
            }
            waitFor(By.text("讲义加载超时，请重试"))
            assertTrue("PDF range must have a deadline", server.pdfHasDeadline)
            assertFalse(device.hasObject(By.text("使用本机位置")))
            tap(By.text("核对进度（2）"))
            waitFor(By.text("讲义进度"))
            waitFor(By.text("音频进度"))
            device.pressBack()
            server.timeoutPdf = false
            tap(By.text("重新加载讲义"))
            waitFor(By.desc("讲义第 1 页"))
        }
    }

    @Test
    fun searchesReadsAndResumesWithSeparateProgress() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val actual = if (InstrumentationRegistry.getArguments().getString("readerActualAudio") == "1")
            File(instrumentation.targetContext.filesDir, "qa-series.mp3").readBytes() else null
        val server = SeriesFixture(actualAudio = actual)
        lateinit var audioCommands: SeriesAudio
        val owner = UUID.randomUUID().toString()
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            activity.onActivity { host ->
                host.setContent {
                    val scope = rememberCoroutineScope()
                    val controller = remember { SeriesController(host.applicationContext, owner, server.api, scope) {} }
                    val audio = remember { SeriesAudio(host.applicationContext, controller, scope) }
                    SideEffect { audioCommands = audio }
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
            tap(By.desc("讲义第 1 页"))
            assertTrue(device.wait(Until.gone(By.text("下一页")), 10_000))
            assertFalse(device.hasObject(By.desc("暂停音频")))
            tap(By.desc("讲义第 1 页"))
            waitFor(By.desc("暂停音频"))
            tap(By.text("下一页"))
            waitFor(By.desc("讲义第 2 页"))
            tap(By.text("+"))
            waitFor(By.desc("讲义第 2 页"))
            assertTrue(device.hasObject(By.desc("暂停音频")))
            tap(By.desc("暂停音频"))
            if (actual == null) {
                seekToFraction(0.70, server)
                seekToFraction(0.30, server)
            } else {
                for (seconds in listOf(420L, 150L)) {
                    activity.onActivity { audioCommands.seek(seconds * 1000L) }
                    waitForPosition(seconds.toDouble(), server)
                    val audioStart = 10L + (6..9).fold(0L) { size, index ->
                        (size shl 7) or (actual[index].toLong() and 0x7f)
                    }
                    val expectedByte = audioStart + seconds * 4_000
                    awaitAudioRange(server, expectedByte)
                }
            }
            tap(By.text("标记读完"))
            waitFor(By.desc("讲义已读完"))
            tap(By.desc("返回"))
            waitFor(By.text("012"))
            tap(By.desc("打开音频时间轴"))
            waitFor(By.desc("音频时间轴"))
            if (actual != null) waitFor(By.text("13:46"))
            assertTrue(device.findObject(By.desc("音频时间轴")).isEnabled)
            device.pressBack()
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

    private fun assertReaderMediaSession(present: Boolean) {
        val packageName = InstrumentationRegistry.getInstrumentation().targetContext.packageName
        val deadline = android.os.SystemClock.elapsedRealtime() + 5_000
        do {
            val session = device.executeShellCommand("dumpsys media_session").lineSequence()
                .any { it.trim() == "package=$packageName" }
            if (session == present) return
            android.os.SystemClock.sleep(150)
        } while (android.os.SystemClock.elapsedRealtime() < deadline)
        fail("Expected Reader system media session presence: $present")
    }

    private fun waitFor(selector: BySelector) {
        assertTrue("Missing $selector", device.wait(Until.hasObject(selector), 20_000))
    }

    private fun seekToFraction(fraction: Double, server: SeriesFixture) {
        val slider = device.wait(Until.findObject(By.desc("音频进度")), 15_000)
        requireNotNull(slider)
        val bounds = slider.visibleBounds
        val x = bounds.left + (bounds.width() * fraction).toInt()
        device.click(x, bounds.centerY())
        waitForPosition(60 * fraction, server)
    }

    private fun waitForPosition(desired: Double, server: SeriesFixture) {
        val deadline = android.os.SystemClock.elapsedRealtime() + 7_000
        while (kotlin.math.abs(server.position(server.first, "audio") - desired) > 2 &&
            android.os.SystemClock.elapsedRealtime() < deadline) android.os.SystemClock.sleep(100)
        assertEquals(desired, server.position(server.first, "audio"), 2.0)
    }

    private fun awaitAudioRange(server: SeriesFixture, expectedByte: Long) {
        fun requested() = server.ranges.any { range ->
            range.startsWith("audio:bytes=") && range.substringAfter('=').substringBefore('-').toLongOrNull()?.let {
                kotlin.math.abs(it - expectedByte) < 8_000
            } == true
        }
        val deadline = android.os.SystemClock.elapsedRealtime() + 8_000
        while (!requested() && android.os.SystemClock.elapsedRealtime() < deadline) android.os.SystemClock.sleep(100)
        assertTrue("The decoder should fetch the media bytes near the requested seek point", requested())
    }

    private fun tap(selector: BySelector) {
        val element = device.wait(Until.findObject(selector), 20_000)
        assertNotNull("Missing $selector", element)
        element.click()
    }
}

private class SeriesFixture(firstDuration: Int = 60, nextDuration: Int = 60, private val longPage: Boolean = false,
                            private val direct: Boolean = false, private val actualAudio: ByteArray? = null) {
    val first = "b".repeat(32)
    val second = "c".repeat(32)
    val series = "a".repeat(32)
    private val pdf = samplePdf()
    private val audio = actualAudio ?: sampleAudio(firstDuration)
    private val nextAudio = sampleAudio(nextDuration)
    @Volatile var timeoutPdf = false
    @Volatile var pdfHasDeadline = false
    private val progress = ConcurrentHashMap<String, JSONObject>()
    val ranges = ConcurrentLinkedQueue<String>()

    fun position(id: String, kind: String) = progress["$id/$kind"]?.getDouble("position") ?: 0.0
    fun pageOffset() = progress["$first/pdf"]?.optDouble("pageOffset", 0.0) ?: 0.0
    fun updatePdfFromWeb(offset: Double) {
        progress["$first/pdf"] = JSONObject().put("position", 1).put("pageOffset", offset)
            .put("complete", false).put("revision", 1)
    }
    fun updateAudioFromWeb() {
        progress["$first/audio"] = JSONObject().put("position", 2).put("complete", false).put("revision", 1)
    }

    val api = ReaderApi(transport = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val path = request.url.encodedPath
        val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
        if (path.contains("/media/")) {
            val kind = path.substringAfterLast('/')
            if (kind == "pdf" && timeoutPdf) {
                pdfHasDeadline = chain.call().timeout().hasDeadline()
                throw SocketTimeoutException()
            }
            val isNext = path.contains(second)
            val content = if (kind == "pdf") pdf else if (isNext) nextAudio else audio
            val range = checkNotNull(request.header("Range"))
            val limits = range.removePrefix("bytes=").split('-').map(String::toInt)
            val start = limits[0]
            val end = limits[1]
            ranges.add(if (isNext) "next:$range" else "$kind:$range")
            val mime = if (kind == "pdf") "application/pdf" else if (!isNext && actualAudio != null) "audio/mpeg" else "audio/wav"
            return@addInterceptor response.code(206).message("Partial Content")
                .header("Content-Range", "bytes $start-$end/${content.size}")
                .body(content.copyOfRange(start, end + 1)
                    .toResponseBody(mime.toMediaType())).build()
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
                if (previous.getLong("revision") != revision) return@addInterceptor response.code(409)
                    .body("""{"error":{"code":"REVISION_CONFLICT"}}""".toResponseBody("application/json".toMediaType())).build()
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
        .put("available", true).put("progress", current(id, kind)).apply {
            if (direct) put("direct", JSONObject().put("url", "https://list.example.test/dav/lesson/$id/$kind")
                .put("stamp", "\"v1\""))
        }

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
