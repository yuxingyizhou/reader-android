package top.yuxingyizhou.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.OsConstants
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.Call
import java.io.Closeable
import java.io.EOFException
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

private class PdfRange(private val api: SeriesApi, private val asset: SeriesAsset) : ProxyFileDescriptorCallback() {
    private val blocks = LinkedHashMap<Long, ByteArray>(9, .75f, true)
    @Volatile private var active: Call? = null
    @Volatile private var closed = false
    @Volatile var failure: Exception? = null
        private set

    override fun onGetSize(): Long = asset.bytes

    override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
        var written = 0
        try {
            while (written < size && offset + written < asset.bytes) {
                val cursor = offset + written
                val start = cursor / BLOCK * BLOCK
                val bytes = blocks[start] ?: readBlock(start).also {
                    blocks[start] = it
                    if (blocks.size > 8) blocks.remove(blocks.entries.first().key)
                }
                val local = (cursor - start).toInt()
                val count = min(size - written, bytes.size - local)
                bytes.copyInto(data, written, local, local + count)
                written += count
            }
        } catch (error: Exception) {
            failure = error
            throw ErrnoException("read", OsConstants.EIO, error)
        }
        return written
    }

    private fun readBlock(start: Long): ByteArray {
        val end = min(start + BLOCK, asset.bytes) - 1
        val call = api.range(asset, start, end)
        active = call
        try {
            if (closed) call.cancel()
            return api.rangedResponse(call, asset, start, end).use { response ->
                checkNotNull(response.body).bytes().also {
                    if (it.size.toLong() != end - start + 1) throw EOFException("PDF 区间不完整")
                }
            }
        } finally {
            active = null
        }
    }

    fun cancel() { closed = true; active?.cancel() }
    override fun onRelease() { cancel(); blocks.clear() }

    companion object { private const val BLOCK = 256L * 1024 }
}

private data class PdfView(val zoom: Float = 1f, val offset: Offset = Offset.Zero)
private data class PdfFrame(val bitmap: Bitmap, val page: Int, val size: IntSize, val view: PdfView)

private class SeriesPdfDocument(private val renderer: PdfRenderer, private val thread: HandlerThread,
                                private val callback: PdfRange) : Closeable {
    val pageCount = renderer.pageCount

    @Synchronized
    fun render(page: Int, size: IntSize, view: PdfView): PdfFrame {
        try {
            return renderer.openPage(page - 1).use { source ->
                val density = min(1f, sqrt(3_000_000f / (size.width.toFloat() * size.height)))
                val viewportWidth = max(1, (size.width * density).toInt())
                val viewportHeight = max(1, (size.height * density).toInt())
                val width = viewportWidth.toFloat()
                val height = viewportHeight.toFloat()
                val fit = min(width / source.width, height / source.height) * .97f * view.zoom
                val matrix = Matrix().apply {
                    setScale(fit, fit)
                    postTranslate((width - source.width * fit) / 2 + view.offset.x * density,
                        (height - source.height * fit) / 2 + view.offset.y * density)
                }
                val bitmap = Bitmap.createBitmap(viewportWidth, viewportHeight, Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(AndroidColor.WHITE)
                try {
                    source.render(bitmap, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                } catch (error: Exception) {
                    bitmap.recycle()
                    throw error
                }
                PdfFrame(bitmap, page, size, view)
            }
        } catch (error: Exception) {
            throw callback.failure ?: error
        }
    }

    fun cancel() = callback.cancel()

    @Synchronized
    override fun close() {
        try { renderer.close() } finally { thread.quitSafely() }
    }

    companion object {
        fun open(context: Context, api: SeriesApi, asset: SeriesAsset): SeriesPdfDocument {
            val callback = PdfRange(api, asset)
            val thread = HandlerThread("reader-series-pdf").apply { start() }
            var descriptor: ParcelFileDescriptor? = null
            try {
                descriptor = context.getSystemService(StorageManager::class.java).openProxyFileDescriptor(
                    ParcelFileDescriptor.MODE_READ_ONLY, callback, Handler(thread.looper))
                return SeriesPdfDocument(PdfRenderer(descriptor), thread, callback)
            } catch (error: Exception) {
                descriptor?.close()
                callback.cancel()
                thread.quitSafely()
                throw callback.failure ?: error
            }
        }
    }
}

@Composable
internal fun SeriesPdf(chapter: SeriesChapter, asset: SeriesAsset, progress: SeriesProgress, controller: SeriesController,
                       modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var document by remember(asset.key) { mutableStateOf<SeriesPdfDocument?>(null) }
    var page by remember(asset.key) { mutableIntStateOf(max(1, progress.position.toInt())) }
    var error by remember(asset.key) { mutableStateOf<String?>(null) }
    var retry by remember(asset.key) { mutableIntStateOf(0) }
    var frame by remember(asset.key) { mutableStateOf<PdfFrame?>(null) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    var view by remember(asset.key) { mutableStateOf(PdfView()) }

    LaunchedEffect(asset.key, retry) {
        error = null
        frame = null
        var opened: SeriesPdfDocument? = null
        try {
            withContext(Dispatchers.IO) { opened = SeriesPdfDocument.open(context, controller.api, asset) }
            val ready = checkNotNull(opened)
            page = page.coerceIn(1, ready.pageCount)
            document = ready
            awaitCancellation()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = controller.mediaError(failure, "讲义暂时无法打开")
        } finally {
            document = null
            opened?.cancel()
            withContext(Dispatchers.IO + NonCancellable) { opened?.close() }
        }
    }

    LaunchedEffect(document, page, size, view) {
        val source = document ?: return@LaunchedEffect
        if (size.width <= 0 || size.height <= 0) return@LaunchedEffect
        if (frame?.page == page) delay(160)
        try {
            frame = withContext(Dispatchers.IO) { source.render(page, size, view) }
            if (controller.value(asset).position != page.toDouble()) {
                controller.save(asset, page.toDouble(), controller.value(asset).complete)
            }
            error = null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = controller.mediaError(failure, "此页暂时无法显示")
        }
    }

    fun changePage(delta: Int) {
        val total = document?.pageCount ?: return
        val next = (page + delta).coerceIn(1, total)
        if (next == page) return
        controller.remember(chapter, SeriesKind.PDF)
        page = next
        view = PdfView()
    }

    fun transform(scale: Float, pan: Offset) {
        val zoom = (view.zoom * scale).coerceIn(1f, 4f)
        val edgeX = size.width * (zoom - 1) / 2
        val edgeY = size.height * (zoom - 1) / 2
        val next = view.offset * (zoom / view.zoom) + pan
        view = PdfView(zoom, Offset(next.x.coerceIn(-edgeX, edgeX), next.y.coerceIn(-edgeY, edgeY)))
    }

    Column(modifier) {
        Box(Modifier.weight(1f).fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(6.dp).clipToBounds().onSizeChanged { size = it }
            .pointerInput(asset.key) { detectTransformGestures { _, pan, zoom, _ -> transform(zoom, pan) } },
            contentAlignment = Alignment.Center) {
            val image = frame
            when {
                error != null -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(checkNotNull(error))
                    TextButton({ retry++ }) { Text("重新加载讲义") }
                }
                image == null || image.page != page || image.size != size -> CircularProgressIndicator()
                else -> {
                    val bitmap = remember(image) { image.bitmap.asImageBitmap() }
                    Image(bitmap, "讲义第 $page 页", Modifier.fillMaxSize().graphicsLayer {
                        val ratio = view.zoom / image.view.zoom
                        scaleX = ratio
                        scaleY = ratio
                        translationX = view.offset.x - image.view.offset.x * ratio
                        translationY = view.offset.y - image.view.offset.y * ratio
                        clip = true
                    }, contentScale = ContentScale.FillBounds)
                }
            }
        }
        val total = document?.pageCount
        if (total != null) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton({ changePage(-1) }, enabled = page > 1) { Text("上一页") }
                Text("$page / $total", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                TextButton({ transform(.8f, Offset.Zero) }, enabled = view.zoom > 1f) { Text("−") }
                TextButton({ transform(1.25f, Offset.Zero) }, enabled = view.zoom < 4f) { Text("+") }
                TextButton({ changePage(1) }, enabled = page < total) { Text("下一页") }
            }
        }
    }
}
