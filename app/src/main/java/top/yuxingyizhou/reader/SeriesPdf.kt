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
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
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
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

private class PdfRange(private val api: SeriesApi, private val asset: SeriesAsset) : ProxyFileDescriptorCallback() {
    private val blocks = LinkedHashMap<Long, ByteArray>(9, .75f, true)
    @Volatile private var openingDeadline: Long? = System.nanoTime() + TimeUnit.SECONDS.toNanos(25)
    @Volatile private var active: Call? = null
    @Volatile private var closed = false
    @Volatile var failure: Exception? = null
        private set

    override fun onGetSize(): Long = asset.bytes

    override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
        var written = 0
        try {
            failure?.let { throw it }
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
        val rangeDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
        val call = api.range(asset, start, end).apply {
            timeout().deadlineNanoTime(minOf(rangeDeadline, openingDeadline ?: rangeDeadline))
        }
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

    fun opened() { openingDeadline = null }
    fun cancel() { closed = true; active?.cancel() }
    override fun onRelease() { cancel(); blocks.clear() }

    companion object { private const val BLOCK = 256L * 1024 }
}

internal data class PdfPageSize(val width: Int, val height: Int)
internal data class PdfCrop(val left: Float, val right: Float)
internal data class PdfTile(
    val page: Int, val top: Int, val height: Int, val pageHeight: Int,
    val scale: Float, val width: Int, val cropLeft: Float
)
private data class PdfAnchor(val page: Int, val offset: Double)
private const val TILE_HEIGHT = 640

internal fun pdfTiles(pages: List<PdfPageSize>, viewport: Int, zoom: Float, crops: Map<Int, PdfCrop>): List<PdfTile> =
    buildList {
        for ((index, size) in pages.withIndex()) {
            val page = index + 1
            val crop = crops[page]
            val fullWidth = (crop?.let { it.right - it.left } ?: size.width.toFloat()).coerceAtLeast(1f)
            val scale = viewport * zoom / fullWidth
            val pageHeight = (size.height * scale).toInt().coerceIn(1, 1_000_000)
            val width = (viewport * zoom).toInt()
            for (offset in 0 until pageHeight step TILE_HEIGHT) {
                add(PdfTile(page, offset, min(TILE_HEIGHT, pageHeight - offset), pageHeight, scale, width, crop?.left ?: 0f))
            }
        }
    }

internal class SeriesPdfDocument private constructor(private val renderer: PdfRenderer, private val thread: HandlerThread? = null,
                                private val callback: PdfRange? = null) : Closeable {
    @Synchronized
    fun pageSizes(): List<PdfPageSize> {
        try {
            val sizes = (0 until renderer.pageCount).map { index ->
                renderer.openPage(index).use { PdfPageSize(it.width, it.height) }
            }
            callback?.failure?.let { throw it }
            callback?.opened()
            return sizes
        } catch (error: Exception) {
            throw callback?.failure ?: error
        }
    }

    @Synchronized
    fun render(tile: PdfTile, viewport: Int, horizontal: Int): Bitmap {
        try {
            return renderer.openPage(tile.page - 1).use { source ->
                // Each backing bitmap is bounded by the viewport and one tile, even for a poster PDF.
                val density = min(1f, 1440f / viewport)
                val bitmap = Bitmap.createBitmap(max(1, (viewport * density).toInt()),
                    max(1, (tile.height * density).toInt()), Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(AndroidColor.WHITE)
                val matrix = Matrix().apply {
                    setScale(tile.scale * density, tile.scale * density)
                    postTranslate(-(tile.cropLeft * tile.scale + horizontal) * density, -tile.top * density)
                }
                try {
                    source.render(bitmap, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    callback?.failure?.let { throw it }
                } catch (error: Exception) {
                    bitmap.recycle()
                    throw error
                }
                bitmap
            }
        } catch (error: Exception) {
            throw callback?.failure ?: error
        }
    }

    @Synchronized
    fun crop(page: Int): PdfCrop = renderer.openPage(page - 1).use { source ->
        val scale = min(200f / source.width, 1000f / source.height)
        val width = (source.width * scale).toInt().coerceAtLeast(1)
        val height = (source.height * scale).toInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(AndroidColor.WHITE)
            val transform = Matrix().apply { setScale(scale, scale) }
            source.render(bitmap, null, transform, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            val pixels = IntArray(width * height)
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
            var left = width
            var right = -1
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val color = pixels[y * width + x]
                    if (AndroidColor.red(color) < 218 || AndroidColor.green(color) < 218 || AndroidColor.blue(color) < 218) {
                        left = min(left, x)
                        right = max(right, x)
                    }
                }
            }
            if (right - left < width / 4) PdfCrop(0f, source.width.toFloat())
            else PdfCrop(((left - 3) / scale).coerceAtLeast(0f), ((right + 4) / scale).coerceAtMost(source.width.toFloat()))
        } finally {
            bitmap.recycle()
        }
    }

    fun cancel() { callback?.cancel() }

    @Synchronized
    override fun close() {
        try { renderer.close() } finally { thread?.quitSafely() }
    }

    companion object {
        fun open(context: Context, api: SeriesApi, asset: SeriesAsset): SeriesPdfDocument {
            api.direct.file(asset)?.let { local ->
                val fd = ParcelFileDescriptor.open(local, ParcelFileDescriptor.MODE_READ_ONLY)
                try { return SeriesPdfDocument(PdfRenderer(fd)) } catch (error: Exception) {
                    fd.close()
                    throw error
                }
            }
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
                       modifier: Modifier = Modifier, toolsVisible: Boolean, toggleTools: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val onTap by rememberUpdatedState(toggleTools)
    val list = rememberLazyListState()
    val pageOffset = progress.pageOffset ?: 0.0
    var anchor by remember(asset.key) { mutableStateOf(PdfAnchor(max(1, progress.position.toInt()), pageOffset)) }
    var document by remember(asset.key) { mutableStateOf<SeriesPdfDocument?>(null) }
    var pages by remember(asset.key) { mutableStateOf<List<PdfPageSize>>(emptyList()) }
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    var zoom by remember(asset.key) { mutableFloatStateOf(controller.api.preferences.getFloat("zoom", 1f).coerceIn(1f, 3f)) }
    var horizontal by remember(asset.key) { mutableIntStateOf(0) }
    var crops by remember(asset.key) { mutableStateOf<Map<Int, PdfCrop>>(emptyMap()) }
    var error by remember(asset.key) { mutableStateOf<String?>(null) }
    var widthError by remember(asset.key) { mutableStateOf<String?>(null) }
    var retry by remember(asset.key) { mutableIntStateOf(0) }

    val tiles = remember(pages, viewport.width, zoom, crops) {
        if (viewport.width == 0) emptyList() else pdfTiles(pages, viewport.width, zoom, crops)
    }
    var activeTiles by remember { mutableStateOf<List<PdfTile>?>(null) }

    fun currentAnchor(): PdfAnchor {
        val active = activeTiles ?: return anchor
        val tile = active.getOrNull(list.firstVisibleItemIndex) ?: return anchor
        return PdfAnchor(tile.page, ((tile.top + list.firstVisibleItemScrollOffset) / tile.pageHeight.toDouble()).coerceIn(0.0, 1.0))
    }

    fun save(location: PdfAnchor) {
        val old = controller.value(asset)
        val normalized = (location.offset * 1000).roundToInt() / 1000.0
        if (old.position != location.page.toDouble() || old.pageOffset != normalized) {
            controller.remember(chapter, SeriesKind.PDF)
            controller.save(asset, location.page.toDouble(), old.complete, pageOffset = normalized)
        }
    }

    LaunchedEffect(asset.key, retry) {
        error = null
        var opened: SeriesPdfDocument? = null
        try {
            val sizes = withContext(Dispatchers.IO) {
                SeriesPdfDocument.open(context, controller.api, asset).let {
                    opened = it
                    it.pageSizes()
                }
            }
            require(sizes.isNotEmpty())
            document = checkNotNull(opened)
            pages = sizes
            if (sizes.size == 1 && controller.api.preferences.getBoolean("crop", false)) {
                try {
                    val crop = withContext(Dispatchers.IO) { checkNotNull(opened).crop(1) }
                    anchor = currentAnchor()
                    crops = mapOf(1 to crop)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { widthError = controller.mediaError(e, "无法计算正文宽度") }
            }
            awaitCancellation()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = controller.mediaError(failure, if (failure is InterruptedIOException) "讲义加载超时，请重试"
                else "讲义暂时无法打开")
        } finally {
            if (document === opened) document = null
            opened?.cancel()
            withContext(Dispatchers.IO + NonCancellable) { opened?.close() }
        }
    }

    LaunchedEffect(tiles) {
        activeTiles = null
        if (tiles.isEmpty()) return@LaunchedEffect
        val page = anchor.page.coerceIn(1, pages.size)
        val first = tiles.indexOfFirst { it.page == page }
        val offset = (tiles[first].pageHeight * anchor.offset).toInt().coerceIn(0, tiles[first].pageHeight - 1)
        val index = first + offset / TILE_HEIGHT
        list.scrollToItem(index, offset % TILE_HEIGHT)
        activeTiles = tiles
    }

    LaunchedEffect(activeTiles) {
        if (activeTiles == null) return@LaunchedEffect
        snapshotFlow { currentAnchor() to list.isScrollInProgress }.collectLatest { (location, scrolling) ->
            anchor = location
            if (!scrolling) {
                delay(350)
                save(location)
            }
        }
    }
    val onClose by rememberUpdatedState {
        val reset = controller.consumePdfReset(asset)
        if (!reset && activeTiles != null) save(currentAnchor())
    }
    DisposableEffect(asset.key) { onDispose { onClose() } }

    fun changePage(delta: Int) {
        val next = (anchor.page + delta).coerceIn(1, pages.size)
        val index = tiles.indexOfFirst { it.page == next }
        if (index >= 0) scope.launch { list.scrollToItem(index) }
    }

    fun setZoom(value: Float) {
        anchor = currentAnchor()
        zoom = value.coerceIn(1f, 3f)
        horizontal = ((viewport.width * (zoom - 1)) / 2).toInt()
    }

    Column(modifier) {
        val source = document
        Box(Modifier.weight(1f).fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 5.dp).clipToBounds().onSizeChanged { viewport = it }
            .semantics {
                if (activeTiles != null) {
                    contentDescription = "讲义第 ${anchor.page} 页"
                    onClick(if (toolsVisible) "隐藏工具栏" else "显示工具栏") { onTap(); true }
                }
            }
            .pointerInput(asset.key) { detectTapGestures(onTap = { if (activeTiles != null) onTap() }) }
            .pointerInput(asset.key) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    var factor = 1f
                    var shift = 0f
                    var multitouch = false
                    do {
                        val event = awaitPointerEvent()
                        if (event.changes.count { it.pressed } >= 2) {
                            multitouch = true
                            factor *= event.calculateZoom()
                            shift += event.calculatePan().x
                            event.changes.forEach { it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                    if (multitouch) {
                        if (factor !in .96f..1.04f) setZoom(zoom * factor)
                        horizontal = (horizontal - shift).toInt().coerceIn(0,
                            (viewport.width * (zoom - 1)).coerceAtLeast(0f).toInt())
                    }
                }
            }, contentAlignment = Alignment.Center) {
            when {
                error != null -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(checkNotNull(error))
                    TextButton({ retry++ }) { Text("重新加载讲义") }
                }
                source == null || tiles.isEmpty() -> Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    CircularProgressIndicator()
                    Text("正在加载讲义", style = MaterialTheme.typography.bodySmall)
                }
                else -> LazyColumn(state = list, modifier = Modifier.fillMaxSize()) {
                    items(tiles.size) { index ->
                        val tile = tiles[index]
                        var tileError by remember(tile, source, horizontal) { mutableStateOf<String?>(null) }
                        var attempt by remember(tile) { mutableIntStateOf(0) }
                        val bitmap by produceState<Bitmap?>(null, tile, source, viewport.width, horizontal, attempt) {
                            value = null
                            try {
                                value = withContext(Dispatchers.IO) {
                                    source.render(tile, viewport.width, horizontal.coerceIn(0, max(0, tile.width - viewport.width)))
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                tileError = controller.mediaError(failure, if (failure is InterruptedIOException) "讲义加载超时，请重试"
                                    else "此页暂时无法显示")
                            }
                        }
                        Box(Modifier.fillMaxWidth().height(with(density) { tile.height.toDp() })
                            .background(androidx.compose.ui.graphics.Color.White)) {
                            tileError?.let {
                                TextButton({ tileError = null; attempt++ }, Modifier.align(Alignment.Center)) { Text("$it · 重试此段") }
                            }
                            bitmap?.let {
                                Image(remember(it) { it.asImageBitmap() }, null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
                            }
                        }
                    }
                    val finalSpace = (viewport.height - tiles.last().pageHeight).coerceAtLeast(0)
                    if (finalSpace > 0) item { Spacer(Modifier.height(with(density) { finalSpace.toDp() })) }
                }
            }
        }
        if (toolsVisible && pages.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (pages.size > 1) TextButton({ changePage(-1) }, enabled = anchor.page > 1) { Text("上一页") }
                val current = pages[anchor.page.coerceIn(1, pages.size) - 1]
                val location = if (current.height.toFloat() / current.width > 2.5f)
                    "本页 ${(anchor.offset * 100).roundToInt()}%" else "${anchor.page} / ${pages.size}"
                Text(location, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                TextButton({ setZoom(zoom / 1.25f) }, enabled = zoom > 1f, contentPadding = PaddingValues(6.dp)) { Text("−") }
                TextButton({ setZoom(zoom * 1.25f) }, enabled = zoom < 3f, contentPadding = PaddingValues(6.dp)) { Text("+") }
                if (pages.size > 1) TextButton({ changePage(1) }, enabled = anchor.page < pages.size) { Text("下一页") }
                widthError?.let { TextButton({ widthError = null }) { Text(it) } }
                if (source != null && pages.size == 1) PdfWidthButton(crops.containsKey(anchor.page)) {
                    widthError = null
                    val page = anchor.page
                    anchor = currentAnchor()
                    if (crops.containsKey(page)) crops = crops - page
                    else scope.launch {
                        try {
                            val bounds = withContext(Dispatchers.IO) { source.crop(page) }
                            anchor = currentAnchor()
                            crops = crops + (page to bounds)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            widthError = controller.mediaError(failure, "无法计算讲义内容宽度，请再点一次")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PdfWidthButton(contentWidth: Boolean, onClick: () -> Unit) {
    IconButton(onClick) {
        val color = if (contentWidth) MaterialTheme.colorScheme.primary else LocalContentColor.current
        val label = if (contentWidth) "适应整页宽度" else "适应内容宽度"
        Canvas(Modifier.size(23.dp).semantics { contentDescription = label }) {
            val u = size.width / 24
            val stroke = u * 1.65f
            drawLine(color, Offset(3*u, 5*u), Offset(3*u, 19*u), stroke)
            drawLine(color, Offset(21*u, 5*u), Offset(21*u, 19*u), stroke)
            drawLine(color, Offset(7*u, 12*u), Offset(17*u, 12*u), stroke)
            drawLine(color, Offset(7*u, 12*u), Offset(10*u, 9*u), stroke)
            drawLine(color, Offset(7*u, 12*u), Offset(10*u, 15*u), stroke)
            drawLine(color, Offset(17*u, 12*u), Offset(14*u, 9*u), stroke)
            drawLine(color, Offset(17*u, 12*u), Offset(14*u, 15*u), stroke)
        }
    }
}
